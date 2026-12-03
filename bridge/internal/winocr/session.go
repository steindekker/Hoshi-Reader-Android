package winocr

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/hex"
	"errors"
	"fmt"
	"image"
	"image/jpeg"
	"log/slog"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/steindekker/hoshi-reader/bridge/internal/lens"
	"github.com/steindekker/hoshi-reader/bridge/internal/screenshot"
	"github.com/steindekker/hoshi-reader/bridge/internal/session"
	"github.com/steindekker/hoshi-reader/bridge/internal/status"
)

// SessionID is the protocol v2 session ID for OCR captures.
const SessionID = "ocr"

// Recognizer extracts ordered cue texts from an image (satisfied by *lens.Client).
type Recognizer interface {
	RecognizeTexts(ctx context.Context, img image.Image, opts lens.ExtractOptions) ([]string, error)
}

// CaptureFunc grabs the screen for the given monitor setting.
type CaptureFunc func(monitor int) (CapturedFrame, error)

// CachedCapture holds one compressed full-resolution frame shared across all
// cues produced from the same OCR trigger.
type CachedCapture struct {
	ID         int64
	JPEG       []byte
	CapturedAt time.Time
}

// CaptureCache maps cue IDs to a bounded FIFO ring of compressed captures.
type CaptureCache struct {
	mu           sync.Mutex
	maxCaptures  int
	nextID       int64
	order        []int64
	captures     map[int64]*CachedCapture
	cueToCapture map[int64]int64
}

// NewCaptureCache creates a cache retaining up to maxCaptures frames.
func NewCaptureCache(maxCaptures int) *CaptureCache {
	if maxCaptures < 1 {
		maxCaptures = 1
	}
	return &CaptureCache{
		maxCaptures:  maxCaptures,
		captures:     map[int64]*CachedCapture{},
		cueToCapture: map[int64]int64{},
	}
}

// Put encodes img once at high quality and associates it with every cue ID.
func (c *CaptureCache) Put(img image.Image, cueIDs []int64, capturedAt time.Time) error {
	if len(cueIDs) == 0 {
		return nil
	}
	data, err := screenshot.EncodeJPEG(img, 0, screenshot.CachedQuality)
	if err != nil {
		return err
	}

	c.mu.Lock()
	defer c.mu.Unlock()
	c.nextID++
	capID := c.nextID
	c.captures[capID] = &CachedCapture{
		ID:         capID,
		JPEG:       data,
		CapturedAt: capturedAt,
	}
	c.order = append(c.order, capID)
	for _, cid := range cueIDs {
		c.cueToCapture[cid] = capID
	}

	for len(c.order) > c.maxCaptures {
		evict := c.order[0]
		c.order = c.order[1:]
		delete(c.captures, evict)
		for cid, mapped := range c.cueToCapture {
			if mapped == evict {
				delete(c.cueToCapture, cid)
			}
		}
	}
	return nil
}

// GetForCue returns the cached capture associated with cueID, if still retained.
func (c *CaptureCache) GetForCue(cueID int64) (*CachedCapture, bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	capID, ok := c.cueToCapture[cueID]
	if !ok {
		return nil, false
	}
	capObj, ok := c.captures[capID]
	return capObj, ok
}

// Len returns the number of captures currently held in the cache.
func (c *CaptureCache) Len() int {
	c.mu.Lock()
	defer c.mu.Unlock()
	return len(c.captures)
}

// SessionOptions wires the OCR session to the bridge registry and backends.
type SessionOptions struct {
	Config     Config
	Registry   *session.Registry
	Status     *status.Handle
	Recognizer Recognizer
	Capture    CaptureFunc
	Log        *slog.Logger
}

// Session coordinates screen capture, Google Lens OCR, cue publishing, and
// per-cue screenshot serving on a hoshi-bridge v2 Registry.
type Session struct {
	cfg      Config
	reg      *session.Registry
	status   *status.Handle
	ocr      Recognizer
	capture  CaptureFunc
	cache    *CaptureCache
	log      *slog.Logger
	trackID  string

	ocrMu    sync.Mutex // non-blocking TryLock to drop overlapping triggers
	stateMu  sync.Mutex
	nextCue  int64
	lastText string
	title    string
}

// NewSession creates and registers the "ocr" session on opts.Registry.
func NewSession(opts SessionOptions) *Session {
	if opts.Log == nil {
		opts.Log = slog.Default()
	}
	if opts.Capture == nil {
		opts.Capture = CaptureScreen
	}
	s := &Session{
		cfg:     opts.Config,
		reg:     opts.Registry,
		status:  opts.Status,
		ocr:     opts.Recognizer,
		capture: opts.Capture,
		cache:   NewCaptureCache(opts.Config.ScreenshotCacheSize),
		log:     opts.Log,
		trackID: randomTrackID(),
		nextCue: 1,
	}
	s.reg.Upsert(session.Info{
		ID:           SessionID,
		Kind:         session.KindVN,
		Title:        "",
		Source:       "ocr",
		Capabilities: []string{session.CapScreenshot},
		TrackID:      s.trackID,
	}, s, opts.Config.MaxCues)
	return s
}

func randomTrackID() string {
	var b [4]byte
	if _, err := rand.Read(b[:]); err != nil {
		return "ocr00001"
	}
	return hex.EncodeToString(b[:])
}

// Trigger captures the active screen, runs Google Lens OCR, and appends any
// new cues to the session. Overlapping triggers are ignored.
func (s *Session) Trigger(ctx context.Context) ([]string, error) {
	if !s.ocrMu.TryLock() {
		s.log.Info("OCR already in progress; ignoring overlapping trigger")
		return nil, nil
	}
	defer s.ocrMu.Unlock()

	started := time.Now()
	frame, err := s.capture(s.cfg.Monitor)
	if err != nil {
		s.log.Error("screen capture failed", "err", err)
		if s.status != nil {
			s.status.Set(false, fmt.Errorf("capture failed: %w", err))
		}
		return nil, err
	}

	if title := strings.TrimSpace(frame.WindowTitle); title != "" {
		s.setTitle(title)
	}

	b := frame.Image.Bounds()
	s.log.Info("captured screen; running Google Lens OCR",
		"monitor", frame.MonitorIndex,
		"size", fmt.Sprintf("%dx%d", b.Dx(), b.Dy()),
		"window", frame.WindowTitle,
	)

	texts, err := s.ocr.RecognizeTexts(ctx, frame.Image, lens.ExtractOptions{
		JapaneseOnly: s.cfg.JapaneseOnly,
		JoinBlocks:   s.cfg.JoinBlocks,
	})
	if err != nil {
		s.log.Error("Google Lens OCR failed", "err", err)
		if s.status != nil {
			s.status.Set(false, err)
		}
		return nil, err
	}
	if s.status != nil {
		s.status.Set(true, nil)
	}

	elapsed := time.Since(started).Round(time.Millisecond)
	if len(texts) == 0 {
		s.log.Info("OCR finished with no matching text", "elapsed", elapsed)
		return nil, nil
	}

	added := s.appendTexts(texts, frame.CapturedAt.UnixMilli())
	if len(added) > 0 {
		ids := make([]int64, len(added))
		for i, c := range added {
			ids[i] = c.ID
		}
		if err := s.cache.Put(frame.Image, ids, frame.CapturedAt); err != nil {
			s.log.Warn("failed to cache screenshot", "err", err)
		}
	}
	if s.cfg.Beep {
		Beep()
	}

	if len(added) > 0 {
		s.log.Info("OCR pushed cues", "elapsed", elapsed, "count", len(added), "preview", previewCues(added))
	} else {
		s.log.Info("OCR finished; duplicate text skipped", "elapsed", elapsed)
	}
	return texts, nil
}

func (s *Session) setTitle(title string) {
	s.stateMu.Lock()
	changed := s.title != title
	s.title = title
	s.stateMu.Unlock()
	if changed {
		s.reg.Update(SessionID, func(info *session.Info) {
			info.Title = title
		})
	}
}

func (s *Session) appendTexts(texts []string, atMs int64) []session.Cue {
	s.stateMu.Lock()
	var added []session.Cue
	for _, raw := range texts {
		t := strings.TrimSpace(raw)
		if t == "" {
			continue
		}
		if s.cfg.Dedupe && t == s.lastText {
			continue
		}
		cue := session.Cue{
			ID:   s.nextCue,
			Text: t,
			At:   atMs,
		}
		s.nextCue++
		s.lastText = t
		added = append(added, cue)
	}
	s.stateMu.Unlock()

	if len(added) > 0 {
		s.reg.AppendCues(SessionID, added...)
	}
	return added
}

func previewCues(cues []session.Cue) string {
	parts := make([]string, len(cues))
	for i, c := range cues {
		parts[i] = strings.ReplaceAll(c.Text, "\n", " ")
	}
	joined := strings.Join(parts, " | ")
	runes := []rune(joined)
	if len(runes) > 100 {
		return string(runes[:97]) + "..."
	}
	return joined
}

// Control implements session.Handler (OCR sessions have no playback control).
func (s *Session) Control(context.Context, string, *int64) error { return session.ErrUnsupported }

// Audio implements session.Handler.
func (s *Session) Audio(context.Context, session.RangeRequest) (session.Media, error) {
	return session.Media{}, session.ErrUnsupported
}

// Clip implements session.Handler.
func (s *Session) Clip(context.Context, session.RangeRequest) (session.Media, error) {
	return session.Media{}, session.ErrUnsupported
}

// ErrNoScreenshot wraps capture/encode errors.
var ErrNoScreenshot = errors.New("screenshot failed")

// Screenshot serves POST /v2/sessions/ocr/screenshot from the per-capture
// cache when available, falling back to a live screen capture.
func (s *Session) Screenshot(_ context.Context, req session.ScreenshotRequest) (session.Media, error) {
	maxWidth := req.MaxWidth
	if s.cfg.ScreenshotWidth != nil {
		maxWidth = *s.cfg.ScreenshotWidth
	}
	quality := req.Quality
	if quality <= 0 {
		quality = 85
	}

	if req.CueID != nil {
		if cached, ok := s.cache.GetForCue(*req.CueID); ok {
			img, err := jpeg.Decode(bytes.NewReader(cached.JPEG))
			if err == nil {
				data, err := screenshot.EncodeJPEG(img, maxWidth, quality)
				if err == nil {
					s.log.Info("served cached screenshot",
						"cue", *req.CueID,
						"maxWidth", maxWidth,
						"quality", quality,
						"kb", len(data)/1024,
					)
					return session.Media{
						Data:        data,
						ContentType: "image/jpeg",
						Header: map[string]string{
							"X-Screenshot-Cue-Id":      strconv.FormatInt(*req.CueID, 10),
							"X-Screenshot-Captured-At": strconv.FormatInt(cached.CapturedAt.UnixMilli(), 10),
						},
					}, nil
				}
			}
		}
	}

	frame, err := s.capture(s.cfg.Monitor)
	if err != nil {
		return session.Media{}, fmt.Errorf("%w: %v", ErrNoScreenshot, err)
	}
	data, err := screenshot.EncodeJPEG(frame.Image, maxWidth, quality)
	if err != nil {
		return session.Media{}, fmt.Errorf("%w: encode: %v", ErrNoScreenshot, err)
	}
	s.log.Info("served live fallback screenshot",
		"maxWidth", maxWidth,
		"quality", quality,
		"kb", len(data)/1024,
	)
	return session.Media{
		Data:        data,
		ContentType: "image/jpeg",
		Header: map[string]string{
			"X-Screenshot-Captured-At": strconv.FormatInt(frame.CapturedAt.UnixMilli(), 10),
		},
	}, nil
}
