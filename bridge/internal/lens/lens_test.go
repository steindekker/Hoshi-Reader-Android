package lens

import (
	"context"
	"encoding/binary"
	"image"
	"image/color"
	"io"
	"math"
	"net/http"
	"net/http/httptest"
	"reflect"
	"sync/atomic"
	"testing"
)

func appendFloatField(b []byte, fieldNum uint32, v float32) []byte {
	b = appendTag(b, fieldNum, wireFixed32)
	return binary.LittleEndian.AppendUint32(b, math.Float32bits(v))
}

func buildTestResponse(lang string, paragraphs []Paragraph) []byte {
	var layout []byte
	for _, p := range paragraphs {
		var pb []byte
		for _, l := range p.Lines {
			var lb []byte
			for _, w := range l.Words {
				var wb []byte
				wb = appendStringField(wb, 2, w.PlainText)
				wb = appendStringField(wb, 3, w.TextSeparator)
				lb = appendBytesField(lb, 1, wb)
			}
			pb = appendBytesField(pb, 2, lb)
		}
		if p.Box != nil {
			var box []byte
			box = appendFloatField(box, 1, p.Box.CenterX)
			box = appendFloatField(box, 2, p.Box.CenterY)
			box = appendFloatField(box, 3, p.Box.Width)
			box = appendFloatField(box, 4, p.Box.Height)
			box = appendFloatField(box, 5, p.Box.RotationZ)
			var geom []byte
			geom = appendBytesField(geom, 1, box)
			pb = appendBytesField(pb, 3, geom)
		}
		// Include an unknown field to ensure forward-compatibility.
		pb = appendVarintField(pb, 99, 12345)
		layout = appendBytesField(layout, 1, pb)
	}
	var text []byte
	text = appendBytesField(text, 1, layout)
	text = appendStringField(text, 2, lang)

	var objResp []byte
	objResp = appendBytesField(objResp, 3, text)
	objResp = appendBytesField(objResp, 77, []byte("ignored-extra"))

	var serverResp []byte
	serverResp = appendBytesField(serverResp, 2, objResp)
	return serverResp
}

func TestDecodeResponseAndExtractTexts(t *testing.T) {
	raw := buildTestResponse("ja", []Paragraph{
		{
			Lines: []Line{{Words: []Word{{PlainText: "今日の"}, {PlainText: "天気は"}, {PlainText: "晴れです。"}}}},
			Box:   &BoundingBox{CenterX: 0.5, CenterY: 0.85, Width: 0.6, Height: 0.1},
		},
		{
			Lines: []Line{{Words: []Word{{PlainText: "FPS", TextSeparator: " "}, {PlainText: "60"}}}},
			Box:   &BoundingBox{CenterX: 0.9, CenterY: 0.05, Width: 0.1, Height: 0.03},
		},
		{
			Lines: []Line{
				{Words: []Word{{PlainText: "第1章"}}},
				{Words: []Word{{PlainText: "始まり"}}},
			},
			Box: &BoundingBox{CenterX: 0.5, CenterY: 0.15, Width: 0.2, Height: 0.08},
		},
	})

	resp, err := decodeResponse(raw)
	if err != nil {
		t.Fatalf("decodeResponse: %v", err)
	}
	if resp.ContentLanguage != "ja" {
		t.Fatalf("ContentLanguage = %q, want ja", resp.ContentLanguage)
	}
	if len(resp.Paragraphs) != 3 {
		t.Fatalf("len(Paragraphs) = %d, want 3", len(resp.Paragraphs))
	}

	got := ExtractTexts(resp, ExtractOptions{JapaneseOnly: true})
	want := []string{"第1章\n始まり", "今日の天気は晴れです。"}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("ExtractTexts(JapaneseOnly) = %#v, want %#v", got, want)
	}

	gotAll := ExtractTexts(resp, ExtractOptions{JapaneseOnly: false})
	wantAll := []string{"FPS 60", "第1章\n始まり", "今日の天気は晴れです。"}
	if !reflect.DeepEqual(gotAll, wantAll) {
		t.Fatalf("ExtractTexts(all) = %#v, want %#v", gotAll, wantAll)
	}

	gotJoined := ExtractTexts(resp, ExtractOptions{JapaneseOnly: true, JoinBlocks: true})
	wantJoined := []string{"第1章\n始まり\n今日の天気は晴れです。"}
	if !reflect.DeepEqual(gotJoined, wantJoined) {
		t.Fatalf("ExtractTexts(JoinBlocks) = %#v, want %#v", gotJoined, wantJoined)
	}
}

func TestContainsJapanese(t *testing.T) {
	cases := []struct {
		in   string
		want bool
	}{
		{"こんにちは", true},
		{"カタカナ", true},
		{"漢字", true},
		{"ｶﾀｶﾅ", true},
		{"人々", true},
		{"FPS 144", false},
		{"Settings", false},
		{"12:34:56", false},
	}
	for _, tc := range cases {
		if got := ContainsJapanese(tc.in); got != tc.want {
			t.Errorf("ContainsJapanese(%q) = %v, want %v", tc.in, got, tc.want)
		}
	}
}

func TestClientRecognizeAndRetry(t *testing.T) {
	var attempts atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Content-Type") != "application/x-protobuf" {
			t.Errorf("Content-Type = %q", r.Header.Get("Content-Type"))
		}
		if r.Header.Get("X-Goog-Api-Key") != "test-key" {
			t.Errorf("X-Goog-Api-Key = %q", r.Header.Get("X-Goog-Api-Key"))
		}
		body, _ := io.ReadAll(r.Body)
		if len(body) == 0 {
			t.Errorf("empty request body")
		}
		if attempts.Add(1) == 1 {
			w.WriteHeader(http.StatusServiceUnavailable)
			_, _ = w.Write([]byte("temporary"))
			return
		}
		resp := buildTestResponse("ja", []Paragraph{
			{
				Lines: []Line{{Words: []Word{{PlainText: "テスト成功"}}}},
				Box:   &BoundingBox{CenterX: 0.5, CenterY: 0.5},
			},
		})
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write(resp)
	}))
	defer srv.Close()

	img := image.NewRGBA(image.Rect(0, 0, 2560, 1440))
	for y := 0; y < 10; y++ {
		for x := 0; x < 10; x++ {
			img.Set(x, y, color.RGBA{R: 255, G: 255, B: 255, A: 255})
		}
	}

	c := New(Options{
		Endpoint:     srv.URL,
		APIKey:       "test-key",
		MaxDimension: 1280,
		MaxRetries:   2,
	})
	texts, err := c.RecognizeTexts(context.Background(), img, ExtractOptions{JapaneseOnly: true})
	if err != nil {
		t.Fatalf("RecognizeTexts: %v", err)
	}
	if !reflect.DeepEqual(texts, []string{"テスト成功"}) {
		t.Fatalf("texts = %#v, want [テスト成功]", texts)
	}
	if attempts.Load() != 2 {
		t.Fatalf("attempts = %d, want 2", attempts.Load())
	}
}

func TestExtractBlocks(t *testing.T) {
	resp := Response{
		ContentLanguage: "ja",
		Paragraphs: []Paragraph{
			{
				Box: &BoundingBox{CenterX: 0.5, CenterY: 0.8, Width: 0.6, Height: 0.1},
				Lines: []Line{
					{
						Box:   &BoundingBox{CenterX: 0.5, CenterY: 0.8, Width: 0.6, Height: 0.08},
						Words: []Word{{PlainText: "横書きのセリフ"}},
					},
				},
			},
			{
				Box: &BoundingBox{CenterX: 0.9, CenterY: 0.5, Width: 0.04, Height: 0.4},
				Lines: []Line{
					{
						Box:   &BoundingBox{CenterX: 0.9, CenterY: 0.5, Width: 0.04, Height: 0.4},
						Words: []Word{{PlainText: "縦書き"}},
					},
				},
			},
			{
				Box: &BoundingBox{CenterX: 0.1, CenterY: 0.1, Width: 0.1, Height: 0.05},
				Lines: []Line{
					{Words: []Word{{PlainText: "HP 100"}}},
				},
			},
		},
	}

	blocks := ExtractBlocks(resp, 1920, 1080, ExtractOptions{JapaneseOnly: true})
	if len(blocks) != 2 {
		t.Fatalf("len(blocks) = %d, want 2", len(blocks))
	}
	// Ordered top-to-bottom: vertical block (y=0.5) before horizontal block (y=0.8).
	if !blocks[0].Vertical || blocks[0].Text() != "縦書き" {
		t.Fatalf("blocks[0] = %+v, want vertical 縦書き", blocks[0])
	}
	if blocks[1].Vertical || blocks[1].Text() != "横書きのセリフ" {
		t.Fatalf("blocks[1] = %+v, want horizontal 横書きのセリフ", blocks[1])
	}
	if len(blocks[1].LineGeometries) != 1 || blocks[1].XMin < 0.19 || blocks[1].XMax > 0.81 {
		t.Fatalf("unexpected geometry: %+v", blocks[1])
	}
}
