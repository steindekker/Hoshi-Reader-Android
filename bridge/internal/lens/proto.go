// Package lens implements a zero-dependency Google Lens OCR client speaking
// Chromium's Lens Overlay protobuf API (v1/crupload).
package lens

import (
	"encoding/binary"
	"errors"
	"fmt"
	"math"
)

const (
	wireVarint  = 0
	wireFixed64 = 1
	wireBytes   = 2
	wireFixed32 = 5
)

const (
	platformWeb             = 3
	surfaceChromium         = 4
	renderingEnvLensOverlay = 14
	filterTypeAutoFilter    = 7
)

type objectsRequest struct {
	UUID            uint64
	SequenceID      int32
	ImageSequenceID int32
	TimeUsec        uint64
	Language        string
	Region          string
	TimeZone        string
	ImageBytes      []byte
	Width           int32
	Height          int32
}

// BoundingBox is a normalized (0..1) center-rotated box returned by Lens.
type BoundingBox struct {
	CenterX   float32
	CenterY   float32
	Width     float32
	Height    float32
	RotationZ float32
}

// Word is one recognized word/token inside a line.
type Word struct {
	PlainText     string
	TextSeparator string
	Box           *BoundingBox
}

// Line is one line of text inside a paragraph.
type Line struct {
	Words []Word
	Box   *BoundingBox
}

// Text returns the concatenated words and separators trimmed of surrounding space.
func (l Line) Text() string {
	if len(l.Words) == 0 {
		return ""
	}
	var n int
	for _, w := range l.Words {
		n += len(w.PlainText) + len(w.TextSeparator)
	}
	buf := make([]byte, 0, n)
	for _, w := range l.Words {
		buf = append(buf, w.PlainText...)
		buf = append(buf, w.TextSeparator...)
	}
	return string(buf)
}

// Paragraph is one OCR text block.
type Paragraph struct {
	Lines []Line
	Box   *BoundingBox
}

// Response is the decoded OCR subset of LensOverlayServerResponse.
type Response struct {
	ContentLanguage string
	Paragraphs      []Paragraph
}

// --- Protobuf wire encoder ---

func appendTag(b []byte, fieldNum uint32, wireType uint32) []byte {
	return binary.AppendUvarint(b, uint64(fieldNum<<3|wireType))
}

func appendVarintField(b []byte, fieldNum uint32, v uint64) []byte {
	if v == 0 {
		return b
	}
	b = appendTag(b, fieldNum, wireVarint)
	return binary.AppendUvarint(b, v)
}

func appendStringField(b []byte, fieldNum uint32, s string) []byte {
	if s == "" {
		return b
	}
	b = appendTag(b, fieldNum, wireBytes)
	b = binary.AppendUvarint(b, uint64(len(s)))
	return append(b, s...)
}

func appendBytesField(b []byte, fieldNum uint32, data []byte) []byte {
	if len(data) == 0 {
		return b
	}
	b = appendTag(b, fieldNum, wireBytes)
	b = binary.AppendUvarint(b, uint64(len(data)))
	return append(b, data...)
}

func encodeRequest(r objectsRequest) []byte {
	// LensOverlayRequestId
	var reqID []byte
	reqID = appendVarintField(reqID, 1, r.UUID)
	reqID = appendVarintField(reqID, 2, uint64(r.SequenceID))
	reqID = appendVarintField(reqID, 3, uint64(r.ImageSequenceID))
	reqID = appendVarintField(reqID, 7, r.TimeUsec)

	// LocaleContext
	var locale []byte
	locale = appendStringField(locale, 1, r.Language)
	locale = appendStringField(locale, 2, r.Region)
	locale = appendStringField(locale, 3, r.TimeZone)

	// AppliedFilters { filter: [{ filter_type: AUTO_FILTER }] }
	var appliedFilter []byte
	appliedFilter = appendVarintField(appliedFilter, 1, filterTypeAutoFilter)
	var clientFilters []byte
	clientFilters = appendBytesField(clientFilters, 1, appliedFilter)

	// RenderingContext { rendering_environment: RENDERING_ENV_LENS_OVERLAY }
	var renderingCtx []byte
	renderingCtx = appendVarintField(renderingCtx, 2, renderingEnvLensOverlay)

	// LensOverlayClientContext
	var clientCtx []byte
	clientCtx = appendVarintField(clientCtx, 1, platformWeb)
	clientCtx = appendVarintField(clientCtx, 2, surfaceChromium)
	clientCtx = appendBytesField(clientCtx, 4, locale)
	clientCtx = appendBytesField(clientCtx, 17, clientFilters)
	clientCtx = appendBytesField(clientCtx, 20, renderingCtx)

	// LensOverlayRequestContext
	var reqCtx []byte
	reqCtx = appendBytesField(reqCtx, 3, reqID)
	reqCtx = appendBytesField(reqCtx, 4, clientCtx)

	// ImagePayload & ImageMetadata -> ImageData
	var payload []byte
	payload = appendBytesField(payload, 1, r.ImageBytes)
	var meta []byte
	meta = appendVarintField(meta, 1, uint64(r.Width))
	meta = appendVarintField(meta, 2, uint64(r.Height))
	var imageData []byte
	imageData = appendBytesField(imageData, 1, payload)
	imageData = appendBytesField(imageData, 3, meta)

	// LensOverlayObjectsRequest
	var objectsReq []byte
	objectsReq = appendBytesField(objectsReq, 1, reqCtx)
	objectsReq = appendBytesField(objectsReq, 3, imageData)

	// LensOverlayServerRequest
	var serverReq []byte
	serverReq = appendBytesField(serverReq, 1, objectsReq)
	return serverReq
}

// --- Protobuf wire decoder ---

var errTruncated = errors.New("lens protobuf: truncated message")

func consumeField(b []byte) (fieldNum uint32, wireType uint32, val []byte, varint uint64, fixed32 uint32, rest []byte, err error) {
	tag, n := binary.Uvarint(b)
	if n <= 0 {
		return 0, 0, nil, 0, 0, nil, errTruncated
	}
	b = b[n:]
	fieldNum = uint32(tag >> 3)
	wireType = uint32(tag & 0x7)
	if fieldNum == 0 {
		return 0, 0, nil, 0, 0, nil, errors.New("lens protobuf: invalid field number 0")
	}

	switch wireType {
	case wireVarint:
		v, m := binary.Uvarint(b)
		if m <= 0 {
			return 0, 0, nil, 0, 0, nil, errTruncated
		}
		return fieldNum, wireType, nil, v, 0, b[m:], nil
	case wireFixed64:
		if len(b) < 8 {
			return 0, 0, nil, 0, 0, nil, errTruncated
		}
		return fieldNum, wireType, b[:8], 0, 0, b[8:], nil
	case wireBytes:
		l, m := binary.Uvarint(b)
		if m <= 0 || l > uint64(len(b)-m) {
			return 0, 0, nil, 0, 0, nil, errTruncated
		}
		b = b[m:]
		return fieldNum, wireType, b[:l], 0, 0, b[l:], nil
	case wireFixed32:
		if len(b) < 4 {
			return 0, 0, nil, 0, 0, nil, errTruncated
		}
		v := binary.LittleEndian.Uint32(b[:4])
		return fieldNum, wireType, b[:4], 0, v, b[4:], nil
	default:
		return 0, 0, nil, 0, 0, nil, fmt.Errorf("lens protobuf: unsupported wire type %d", wireType)
	}
}

func decodeResponse(b []byte) (Response, error) {
	var resp Response
	for len(b) > 0 {
		num, wt, val, _, _, rest, err := consumeField(b)
		if err != nil {
			return Response{}, err
		}
		b = rest
		if num == 2 && wt == wireBytes {
			if err := decodeObjectsResponse(val, &resp); err != nil {
				return Response{}, err
			}
		}
	}
	return resp, nil
}

func decodeObjectsResponse(b []byte, resp *Response) error {
	for len(b) > 0 {
		num, wt, val, _, _, rest, err := consumeField(b)
		if err != nil {
			return err
		}
		b = rest
		if num == 3 && wt == wireBytes {
			if err := decodeText(val, resp); err != nil {
				return err
			}
		}
	}
	return nil
}

func decodeText(b []byte, resp *Response) error {
	for len(b) > 0 {
		num, wt, val, _, _, rest, err := consumeField(b)
		if err != nil {
			return err
		}
		b = rest
		switch {
		case num == 1 && wt == wireBytes:
			if err := decodeTextLayout(val, resp); err != nil {
				return err
			}
		case num == 2 && wt == wireBytes:
			resp.ContentLanguage = string(val)
		}
	}
	return nil
}

func decodeTextLayout(b []byte, resp *Response) error {
	for len(b) > 0 {
		num, wt, val, _, _, rest, err := consumeField(b)
		if err != nil {
			return err
		}
		b = rest
		if num == 1 && wt == wireBytes {
			p, err := decodeParagraph(val)
			if err != nil {
				return err
			}
			resp.Paragraphs = append(resp.Paragraphs, p)
		}
	}
	return nil
}

func decodeParagraph(b []byte) (Paragraph, error) {
	var p Paragraph
	for len(b) > 0 {
		num, wt, val, _, _, rest, err := consumeField(b)
		if err != nil {
			return Paragraph{}, err
		}
		b = rest
		switch {
		case num == 2 && wt == wireBytes:
			line, err := decodeLine(val)
			if err != nil {
				return Paragraph{}, err
			}
			p.Lines = append(p.Lines, line)
		case num == 3 && wt == wireBytes:
			box, err := decodeGeometry(val)
			if err != nil {
				return Paragraph{}, err
			}
			p.Box = box
		}
	}
	return p, nil
}

func decodeLine(b []byte) (Line, error) {
	var l Line
	for len(b) > 0 {
		num, wt, val, _, _, rest, err := consumeField(b)
		if err != nil {
			return Line{}, err
		}
		b = rest
		switch {
		case num == 1 && wt == wireBytes:
			w, err := decodeWord(val)
			if err != nil {
				return Line{}, err
			}
			l.Words = append(l.Words, w)
		case num == 2 && wt == wireBytes:
			box, err := decodeGeometry(val)
			if err != nil {
				return Line{}, err
			}
			l.Box = box
		}
	}
	return l, nil
}

func decodeWord(b []byte) (Word, error) {
	var w Word
	for len(b) > 0 {
		num, wt, val, _, _, rest, err := consumeField(b)
		if err != nil {
			return Word{}, err
		}
		b = rest
		switch {
		case num == 2 && wt == wireBytes:
			w.PlainText = string(val)
		case num == 3 && wt == wireBytes:
			w.TextSeparator = string(val)
		case num == 4 && wt == wireBytes:
			box, err := decodeGeometry(val)
			if err != nil {
				return Word{}, err
			}
			w.Box = box
		}
	}
	return w, nil
}

func decodeGeometry(b []byte) (*BoundingBox, error) {
	var box *BoundingBox
	for len(b) > 0 {
		num, wt, val, _, _, rest, err := consumeField(b)
		if err != nil {
			return nil, err
		}
		b = rest
		if num == 1 && wt == wireBytes {
			decoded, err := decodeBoundingBox(val)
			if err != nil {
				return nil, err
			}
			box = &decoded
		}
	}
	return box, nil
}

func decodeBoundingBox(b []byte) (BoundingBox, error) {
	var box BoundingBox
	for len(b) > 0 {
		num, wt, _, _, f32, rest, err := consumeField(b)
		if err != nil {
			return BoundingBox{}, err
		}
		b = rest
		if wt != wireFixed32 {
			continue
		}
		v := math.Float32frombits(f32)
		switch num {
		case 1:
			box.CenterX = v
		case 2:
			box.CenterY = v
		case 3:
			box.Width = v
		case 4:
			box.Height = v
		case 5:
			box.RotationZ = v
		}
	}
	return box, nil
}
