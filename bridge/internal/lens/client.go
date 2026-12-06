package lens

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/binary"
	"fmt"
	"image"
	"image/color"
	"image/jpeg"
	"io"
	"math"
	"net/http"
	"os"
	"sort"
	"strings"
	"time"

	"golang.org/x/image/draw"
)

const (
	// DefaultEndpoint is Chromium's Lens Overlay crupload endpoint.
	DefaultEndpoint = "https://lensfrontend-pa.googleapis.com/v1/crupload"
	// DefaultAPIKey is the public Chromium Lens API key (same as chimahon and chrome-lens-py).
	DefaultAPIKey = "AIzaSyDr2UxVnv_U85AbhhY8XSHSIavUW0DC-sY"
	// DefaultUserAgent matches Chrome on Windows.
	DefaultUserAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

	DefaultLanguage     = "ja"
	DefaultRegion       = "US"
	DefaultTimeZone     = "America/New_York"
	DefaultMaxDimension = 1920
	DefaultJPEGQuality  = 85
	DefaultTimeout      = 30 * time.Second
	DefaultMaxRetries   = 2
)

// Options configures a Google Lens Client.
type Options struct {
	Endpoint     string
	APIKey       string
	UserAgent    string
	Language     string
	Region       string
	TimeZone     string
	MaxDimension int
	JPEGQuality  int
	Timeout      time.Duration
	MaxRetries   int
	HTTPClient   *http.Client
}

// Client sends images to Google Lens and decodes OCR paragraphs.
type Client struct {
	endpoint     string
	apiKey       string
	userAgent    string
	language     string
	region       string
	timeZone     string
	maxDimension int
	jpegQuality  int
	maxRetries   int
	httpClient   *http.Client
}

// New creates a Google Lens OCR client with sensible defaults.
func New(opts Options) *Client {
	endpoint := strings.TrimSpace(opts.Endpoint)
	if endpoint == "" {
		if env := strings.TrimSpace(os.Getenv("LENS_ENDPOINT")); env != "" {
			endpoint = strings.Split(env, ",")[0]
		} else {
			endpoint = DefaultEndpoint
		}
	}
	apiKey := opts.APIKey
	if apiKey == "" {
		apiKey = DefaultAPIKey
	}
	ua := opts.UserAgent
	if ua == "" {
		ua = DefaultUserAgent
	}
	lang := opts.Language
	if lang == "" {
		lang = DefaultLanguage
	}
	region := opts.Region
	if region == "" {
		region = DefaultRegion
	}
	tz := opts.TimeZone
	if tz == "" {
		tz = DefaultTimeZone
	}
	maxDim := opts.MaxDimension
	if maxDim == 0 {
		maxDim = DefaultMaxDimension
	}
	q := opts.JPEGQuality
	if q <= 0 || q > 100 {
		q = DefaultJPEGQuality
	}
	maxRetries := opts.MaxRetries
	if maxRetries < 0 {
		maxRetries = 0
	}
	if opts.MaxRetries == 0 {
		maxRetries = DefaultMaxRetries
	}
	hc := opts.HTTPClient
	if hc == nil {
		timeout := opts.Timeout
		if timeout <= 0 {
			timeout = DefaultTimeout
		}
		hc = &http.Client{Timeout: timeout}
	}
	return &Client{
		endpoint:     endpoint,
		apiKey:       apiKey,
		userAgent:    ua,
		language:     lang,
		region:       region,
		timeZone:     tz,
		maxDimension: maxDim,
		jpegQuality:  q,
		maxRetries:   maxRetries,
		httpClient:   hc,
	}
}

// ExtractOptions controls how OCR paragraphs are filtered and ordered.
type ExtractOptions struct {
	JapaneseOnly bool
	JoinBlocks   bool
}

// Recognize sends img to Google Lens and returns the raw decoded Response.
func (c *Client) Recognize(ctx context.Context, img image.Image) (Response, error) {
	imgBytes, w, h, err := prepareImage(img, c.maxDimension, c.jpegQuality)
	if err != nil {
		return Response{}, err
	}

	payload := encodeRequest(objectsRequest{
		UUID:            randomUint63(),
		SequenceID:      1,
		ImageSequenceID: 1,
		TimeUsec:        uint64(time.Now().UnixMicro()),
		Language:        c.language,
		Region:          c.region,
		TimeZone:        c.timeZone,
		ImageBytes:      imgBytes,
		Width:           int32(w),
		Height:          int32(h),
	})

	respBytes, err := c.postWithRetry(ctx, payload)
	if err != nil {
		return Response{}, err
	}
	return decodeResponse(respBytes)
}

// ExtractedLineGeometry is a normalized (0..1) bounding box for one OCR line.
type ExtractedLineGeometry struct {
	XMin     float32
	YMin     float32
	XMax     float32
	YMax     float32
	Rotation float32 // degrees
}

// ExtractedBlock is one ordered, filtered OCR paragraph with normalized geometry.
type ExtractedBlock struct {
	XMin           float32
	YMin           float32
	XMax           float32
	YMax           float32
	Lines          []string
	Vertical       bool
	LineGeometries []ExtractedLineGeometry
}

// Text returns the lines joined with newlines.
func (b ExtractedBlock) Text() string {
	return strings.Join(b.Lines, "\n")
}

// RecognizeTexts runs Recognize and filters/orders the paragraphs into cue texts.
func (c *Client) RecognizeTexts(ctx context.Context, img image.Image, opts ExtractOptions) ([]string, error) {
	resp, err := c.Recognize(ctx, img)
	if err != nil {
		return nil, err
	}
	return ExtractTexts(resp, opts), nil
}

// RecognizeBlocks runs Recognize and returns ordered, filtered OCR blocks with normalized geometry.
func (c *Client) RecognizeBlocks(ctx context.Context, img image.Image, opts ExtractOptions) ([]ExtractedBlock, error) {
	resp, err := c.Recognize(ctx, img)
	if err != nil {
		return nil, err
	}
	b := img.Bounds()
	return ExtractBlocks(resp, b.Dx(), b.Dy(), opts), nil
}

func (c *Client) postWithRetry(ctx context.Context, payload []byte) ([]byte, error) {
	var lastErr error
	for attempt := 0; attempt <= c.maxRetries; attempt++ {
		if attempt > 0 {
			delay := time.Duration(attempt) * time.Second
			select {
			case <-ctx.Done():
				return nil, ctx.Err()
			case <-time.After(delay):
			}
		}

		req, err := http.NewRequestWithContext(ctx, http.MethodPost, c.endpoint, bytes.NewReader(payload))
		if err != nil {
			return nil, err
		}
		req.Header.Set("Content-Type", "application/x-protobuf")
		req.Header.Set("X-Goog-Api-Key", c.apiKey)
		req.Header.Set("User-Agent", c.userAgent)
		req.Header.Set("Accept", "*/*")

		resp, err := c.httpClient.Do(req)
		if err != nil {
			lastErr = fmt.Errorf("lens request failed: %w", err)
			if ctx.Err() != nil {
				return nil, ctx.Err()
			}
			continue
		}

		body, readErr := io.ReadAll(resp.Body)
		resp.Body.Close()
		if readErr != nil {
			lastErr = fmt.Errorf("lens read body: %w", readErr)
			continue
		}

		if resp.StatusCode >= 200 && resp.StatusCode < 300 {
			return body, nil
		}

		snippet := strings.TrimSpace(string(body))
		if len(snippet) > 200 {
			snippet = snippet[:200] + "..."
		}
		lastErr = fmt.Errorf("lens HTTP %d: %s", resp.StatusCode, snippet)
		if !isRetryableStatus(resp.StatusCode) {
			return nil, lastErr
		}
	}
	return nil, lastErr
}

func isRetryableStatus(code int) bool {
	switch code {
	case http.StatusTooManyRequests,
		http.StatusInternalServerError,
		http.StatusBadGateway,
		http.StatusServiceUnavailable,
		http.StatusGatewayTimeout:
		return true
	default:
		return false
	}
}

func randomUint63() uint64 {
	var b [8]byte
	if _, err := rand.Read(b[:]); err != nil {
		return uint64(time.Now().UnixNano()) & ((1 << 63) - 1)
	}
	return binary.LittleEndian.Uint64(b[:]) & ((1 << 63) - 1)
}

func prepareImage(img image.Image, maxDimension, quality int) ([]byte, int, int, error) {
	b := img.Bounds()
	w, h := b.Dx(), b.Dy()
	if w <= 0 || h <= 0 {
		return nil, 0, 0, fmt.Errorf("lens: empty image (%dx%d)", w, h)
	}

	dw, dh := w, h
	if maxDimension > 0 {
		longest := max(w, h)
		if longest > maxDimension {
			scale := float64(maxDimension) / float64(longest)
			dw = max(int(math.Round(float64(w)*scale)), 1)
			dh = max(int(math.Round(float64(h)*scale)), 1)
		}
	}

	dst := image.NewRGBA(image.Rect(0, 0, dw, dh))
	draw.Draw(dst, dst.Bounds(), image.NewUniform(color.Black), image.Point{}, draw.Src)
	if dw == w && dh == h {
		draw.Draw(dst, dst.Bounds(), img, b.Min, draw.Over)
	} else {
		draw.CatmullRom.Scale(dst, dst.Bounds(), img, b, draw.Over, nil)
	}

	var buf bytes.Buffer
	if err := jpeg.Encode(&buf, dst, &jpeg.Options{Quality: quality}); err != nil {
		return nil, 0, 0, fmt.Errorf("lens: encode jpeg: %w", err)
	}
	return buf.Bytes(), dw, dh, nil
}

// ContainsJapanese reports whether s contains at least one Japanese character
// (Hiragana, Katakana full/half-width, CJK Kanji, or iteration marks).
func ContainsJapanese(s string) bool {
	for _, r := range s {
		if isJapaneseRune(r) {
			return true
		}
	}
	return false
}

func isJapaneseRune(r rune) bool {
	return (r >= 0x3040 && r <= 0x309F) || // Hiragana
		(r >= 0x30A0 && r <= 0x30FF) || // Katakana
		(r >= 0x31F0 && r <= 0x31FF) || // Katakana Phonetic Extensions
		(r >= 0x3400 && r <= 0x4DBF) || // CJK Extension A
		(r >= 0x4E00 && r <= 0x9FFF) || // CJK Unified Ideographs
		(r >= 0xFF66 && r <= 0xFF9F) || // Half-width Katakana
		r == '々' || r == '〆' || r == 'ヵ' || r == 'ヶ'
}

// ExtractTexts converts a Lens Response into ordered, filtered cue texts.
//
// Paragraphs are ordered top-to-bottom, left-to-right so that bottom-of-screen
// game/VN dialogue is appended last and auto-focused in Hoshi Reader.
func ExtractTexts(resp Response, opts ExtractOptions) []string {
	if len(resp.Paragraphs) == 0 {
		return nil
	}

	ordered := append([]Paragraph(nil), resp.Paragraphs...)
	sort.SliceStable(ordered, func(i, j int) bool {
		yi, xi := sortKey(ordered[i].Box)
		yj, xj := sortKey(ordered[j].Box)
		if yi != yj {
			return yi < yj
		}
		return xi < xj
	})

	texts := make([]string, 0, len(ordered))
	for _, p := range ordered {
		var lines []string
		for _, l := range p.Lines {
			t := strings.TrimSpace(l.Text())
			if t != "" {
				lines = append(lines, t)
			}
		}
		if len(lines) == 0 {
			continue
		}
		block := strings.Join(lines, "\n")
		if opts.JapaneseOnly && !ContainsJapanese(block) {
			continue
		}
		texts = append(texts, block)
	}

	if opts.JoinBlocks && len(texts) > 1 {
		return []string{strings.Join(texts, "\n")}
	}
	return texts
}

// ExtractBlocks converts a Lens Response into ordered, filtered OCR blocks with normalized geometry.
// imgWidth and imgHeight are used to classify vertical vs horizontal text accurately on non-square images.
func ExtractBlocks(resp Response, imgWidth, imgHeight int, opts ExtractOptions) []ExtractedBlock {
	if len(resp.Paragraphs) == 0 {
		return nil
	}
	if imgWidth <= 0 {
		imgWidth = 1
	}
	if imgHeight <= 0 {
		imgHeight = 1
	}

	ordered := append([]Paragraph(nil), resp.Paragraphs...)
	sort.SliceStable(ordered, func(i, j int) bool {
		yi, xi := sortKey(ordered[i].Box)
		yj, xj := sortKey(ordered[j].Box)
		if yi != yj {
			return yi < yj
		}
		return xi < xj
	})

	blocks := make([]ExtractedBlock, 0, len(ordered))
	for _, p := range ordered {
		var lines []string
		var lineGeos []ExtractedLineGeometry
		allLinesHaveBox := true
		verticalVotes := 0

		for _, l := range p.Lines {
			t := strings.TrimSpace(l.Text())
			if t == "" {
				continue
			}
			lines = append(lines, t)
			box := l.Box
			if box == nil {
				allLinesHaveBox = false
				box = p.Box
			}
			if box != nil {
				geo := boxToGeometry(*box)
				lineGeos = append(lineGeos, geo)
				if isBoxVertical(*box, imgWidth, imgHeight) {
					verticalVotes++
				}
			}
		}
		if len(lines) == 0 {
			continue
		}
		joined := strings.Join(lines, "\n")
		if opts.JapaneseOnly && !ContainsJapanese(joined) {
			continue
		}

		var blockGeo ExtractedLineGeometry
		switch {
		case p.Box != nil:
			blockGeo = boxToGeometry(*p.Box)
		case len(lineGeos) > 0:
			blockGeo = unionGeometries(lineGeos)
		default:
			continue
		}
		if blockGeo.XMax <= blockGeo.XMin || blockGeo.YMax <= blockGeo.YMin {
			continue
		}

		vertical := verticalVotes*2 > len(lines)
		if len(lineGeos) == 0 && p.Box != nil {
			vertical = isBoxVertical(*p.Box, imgWidth, imgHeight)
		}

		var geos []ExtractedLineGeometry
		if allLinesHaveBox && len(lineGeos) == len(lines) {
			geos = lineGeos
		}
		blocks = append(blocks, ExtractedBlock{
			XMin:           blockGeo.XMin,
			YMin:           blockGeo.YMin,
			XMax:           blockGeo.XMax,
			YMax:           blockGeo.YMax,
			Lines:          lines,
			Vertical:       vertical,
			LineGeometries: geos,
		})
	}
	return blocks
}

func boxToGeometry(box BoundingBox) ExtractedLineGeometry {
	hw := box.Width / 2
	hh := box.Height / 2
	return ExtractedLineGeometry{
		XMin:     clamp01(box.CenterX - hw),
		YMin:     clamp01(box.CenterY - hh),
		XMax:     clamp01(box.CenterX + hw),
		YMax:     clamp01(box.CenterY + hh),
		Rotation: float32(float64(box.RotationZ) * 180 / math.Pi),
	}
}

func isBoxVertical(box BoundingBox, imgWidth, imgHeight int) bool {
	rot := math.Abs(float64(box.RotationZ))
	if rot > 0.1 {
		return math.Abs(rot-math.Pi/2) < 0.5
	}
	return float64(box.Width)*float64(imgWidth) <= float64(box.Height)*float64(imgHeight)
}

func unionGeometries(geos []ExtractedLineGeometry) ExtractedLineGeometry {
	out := geos[0]
	for _, g := range geos[1:] {
		if g.XMin < out.XMin {
			out.XMin = g.XMin
		}
		if g.YMin < out.YMin {
			out.YMin = g.YMin
		}
		if g.XMax > out.XMax {
			out.XMax = g.XMax
		}
		if g.YMax > out.YMax {
			out.YMax = g.YMax
		}
	}
	out.Rotation = 0
	return out
}

func clamp01(v float32) float32 {
	if v < 0 {
		return 0
	}
	if v > 1 {
		return 1
	}
	return v
}

func sortKey(box *BoundingBox) (int, float32) {
	if box == nil {
		return 0, 0
	}
	// Bucket Y to 0.01 precision (matching Python win-ocr's round(cy, 2))
	// so side-by-side blocks on the same row sort left-to-right.
	return int(math.Round(float64(box.CenterY) * 100)), box.CenterX
}
