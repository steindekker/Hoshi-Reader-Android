package winocr

import (
	"bytes"
	"context"
	"image"
	"image/color"
	"image/jpeg"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/steindekker/hoshi-reader/bridge/internal/hub"
	"github.com/steindekker/hoshi-reader/bridge/internal/lens"
	"github.com/steindekker/hoshi-reader/bridge/internal/session"
	"github.com/steindekker/hoshi-reader/bridge/internal/status"
)

func TestParseHotkey(t *testing.T) {
	cases := []struct {
		spec     string
		wantMods uint32
		wantVK   uint32
		wantErr  bool
	}{
		{"end", 0, 0x23, false},
		{"ctrl+f9", ModControl, 0x78, false},
		{"Ctrl+Alt+O", ModControl | ModAlt, 'O', false},
		{"shift+win+numpad0", ModShift | ModWin, 0x60, false},
		{"", 0, 0, true},
		{"ctrl+alt", 0, 0, true},
		{"a+b", 0, 0, true},
		{"ctrl+unknownkey", 0, 0, true},
	}
	for _, tc := range cases {
		mods, vk, err := ParseHotkey(tc.spec)
		if tc.wantErr {
			if err == nil {
				t.Errorf("ParseHotkey(%q): expected error, got (%#x, %#x)", tc.spec, mods, vk)
			}
			continue
		}
		if err != nil {
			t.Errorf("ParseHotkey(%q): unexpected error: %v", tc.spec, err)
			continue
		}
		if mods != tc.wantMods || vk != tc.wantVK {
			t.Errorf("ParseHotkey(%q) = (%#x, %#x), want (%#x, %#x)", tc.spec, mods, vk, tc.wantMods, tc.wantVK)
		}
	}
}

func TestSelectMonitor(t *testing.T) {
	monitors := []Rect{
		{Left: 0, Top: 0, Right: 3840, Bottom: 1080},    // all
		{Left: 0, Top: 0, Right: 1920, Bottom: 1080},    // mon 1
		{Left: 1920, Top: 0, Right: 3840, Bottom: 1080}, // mon 2
	}

	r, idx, err := SelectMonitor(monitors, -1, nil)
	if err != nil || idx != 0 || r.Width() != 3840 {
		t.Fatalf("all monitors: got (%+v, %d, %v)", r, idx, err)
	}

	winOnSecond := &Rect{Left: 2100, Top: 100, Right: 3000, Bottom: 700}
	r, idx, err = SelectMonitor(monitors, 0, winOnSecond)
	if err != nil || idx != 2 || r.Left != 1920 {
		t.Fatalf("active monitor: got (%+v, %d, %v)", r, idx, err)
	}

	if _, _, err := SelectMonitor(monitors, 3, nil); err == nil {
		t.Fatal("expected out-of-range monitor error")
	}
}

func TestLoadConfig(t *testing.T) {
	dir := t.TempDir()
	cfgPath := filepath.Join(dir, "config.json")
	if err := os.WriteFile(cfgPath, []byte(`{"port": 7288, "hotkey": "ctrl+f9", "japanese_only": false}`), 0o644); err != nil {
		t.Fatal(err)
	}
	t.Setenv("HOSHI_OCR_TOKEN", "secret-tok")

	cfg, err := LoadConfig(cfgPath)
	if err != nil {
		t.Fatalf("LoadConfig: %v", err)
	}
	if cfg.Port != 7288 || cfg.Hotkey != "ctrl+f9" || cfg.JapaneseOnly || cfg.Token != "secret-tok" {
		t.Fatalf("unexpected config: %+v", cfg)
	}
}

type fakeOCR struct {
	blocks []lens.ExtractedBlock
	err    error
}

func (f *fakeOCR) RecognizeBlocks(_ context.Context, _ image.Image, _ lens.ExtractOptions) ([]lens.ExtractedBlock, error) {
	return f.blocks, f.err
}

func makeTestImage(w, h int, c color.RGBA) image.Image {
	img := image.NewRGBA(image.Rect(0, 0, w, h))
	for y := 0; y < h; y++ {
		for x := 0; x < w; x++ {
			img.SetRGBA(x, y, c)
		}
	}
	return img
}

func TestSessionTriggerAndScreenshots(t *testing.T) {
	h := hub.New()
	reg := session.NewRegistry(h)
	tracker := status.NewTracker()
	handle := tracker.Register("lens-ocr", "ocr", "Google Lens (end)", true)

	ocr := &fakeOCR{
		blocks: []lens.ExtractedBlock{
			{
				XMin: 0.1, YMin: 0.1, XMax: 0.4, YMax: 0.15,
				Lines: []string{"上部のテキスト"},
				LineGeometries: []lens.ExtractedLineGeometry{
					{XMin: 0.1, YMin: 0.1, XMax: 0.4, YMax: 0.15},
				},
			},
			{
				XMin: 0.1, YMin: 0.75, XMax: 0.9, YMax: 0.9,
				Lines: []string{"会話ウィンドウのセリフ"},
				LineGeometries: []lens.ExtractedLineGeometry{
					{XMin: 0.1, YMin: 0.75, XMax: 0.9, YMax: 0.9},
				},
			},
		},
	}
	capturedAt := time.UnixMilli(1700000000123)
	captureCalls := 0
	captureFn := func(_ int) (CapturedFrame, error) {
		captureCalls++
		return CapturedFrame{
			Image:        makeTestImage(1920, 1080, color.RGBA{R: 20, G: 40, B: 80, A: 255}),
			WindowTitle:  "My Visual Novel",
			CapturedAt:   capturedAt,
			MonitorIndex: 1,
		}, nil
	}

	cfg := DefaultConfig()
	cfg.ScreenshotCacheSize = 2
	sess := NewSession(SessionOptions{
		Config:     cfg,
		Registry:   reg,
		Status:     handle,
		Recognizer: ocr,
		Capture:    captureFn,
	})

	texts, err := sess.Trigger(context.Background())
	if err != nil {
		t.Fatalf("Trigger: %v", err)
	}
	if len(texts) != 2 {
		t.Fatalf("len(texts) = %d, want 2", len(texts))
	}

	snaps := reg.Snapshot()
	if len(snaps) != 1 || snaps[0].ID != SessionID {
		t.Fatalf("unexpected snapshots: %+v", snaps)
	}
	if snaps[0].Title != "My Visual Novel" {
		t.Fatalf("title = %q, want My Visual Novel", snaps[0].Title)
	}
	if len(snaps[0].Cues) != 1 {
		t.Fatalf("cues = %+v, want 1 capture cue", snaps[0].Cues)
	}
	if len(snaps[0].Cues[0].OcrBlocks) != 2 {
		t.Fatalf("ocrBlocks = %+v, want 2", snaps[0].Cues[0].OcrBlocks)
	}
	if snaps[0].Cues[0].Text != "会話ウィンドウのセリフ · 上部のテキスト" {
		t.Fatalf("cue text = %q", snaps[0].Cues[0].Text)
	}

	// Capture cue serves its cached screenshot without a new capture call.
	cueID := snaps[0].Cues[0].ID
	media, err := sess.Screenshot(context.Background(), session.ScreenshotRequest{
		CueID:    &cueID,
		MaxWidth: 640,
		Quality:  80,
	})
	if err != nil {
		t.Fatalf("Screenshot(cached): %v", err)
	}
	if captureCalls != 1 {
		t.Fatalf("captureCalls = %d, want 1 (cached)", captureCalls)
	}
	if media.Header["X-Screenshot-Cue-Id"] != "1" {
		t.Fatalf("X-Screenshot-Cue-Id = %q, want 1", media.Header["X-Screenshot-Cue-Id"])
	}
	decoded, err := jpeg.Decode(bytes.NewReader(media.Data))
	if err != nil {
		t.Fatalf("decode returned jpeg: %v", err)
	}
	if decoded.Bounds().Dx() != 640 {
		t.Fatalf("decoded width = %d, want 640", decoded.Bounds().Dx())
	}

	// Uncached cue ID falls back to live capture.
	missingID := int64(999)
	_, err = sess.Screenshot(context.Background(), session.ScreenshotRequest{
		CueID:    &missingID,
		MaxWidth: 640,
		Quality:  80,
	})
	if err != nil {
		t.Fatalf("Screenshot(fallback): %v", err)
	}
	if captureCalls != 2 {
		t.Fatalf("captureCalls = %d, want 2 (fallback)", captureCalls)
	}
}
