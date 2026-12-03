package winocr

import (
	"errors"
	"fmt"
	"image"
	"time"
)

// Rect is a screen-space rectangle in physical pixels.
type Rect struct {
	Left   int
	Top    int
	Right  int
	Bottom int
}

// Width returns the rectangle's pixel width.
func (r Rect) Width() int { return r.Right - r.Left }

// Height returns the rectangle's pixel height.
func (r Rect) Height() int { return r.Bottom - r.Top }

// CapturedFrame holds one captured screen image plus window metadata.
type CapturedFrame struct {
	Image        image.Image
	WindowTitle  string
	CapturedAt   time.Time
	MonitorIndex int
}

// SelectMonitor picks the target monitor rectangle from monitors, where
// monitors[0] is the combined virtual desktop and monitors[1..N] are individual
// displays.
//
// setting == -1 selects all monitors (monitors[0]).
// setting >= 1 selects that specific monitor (1-based).
// setting == 0 selects the monitor containing the center of winRect (falling
// back to monitors[1]).
func SelectMonitor(monitors []Rect, setting int, winRect *Rect) (Rect, int, error) {
	if len(monitors) == 0 {
		return Rect{}, 0, errors.New("no displays detected")
	}
	if setting == -1 || len(monitors) == 1 {
		return monitors[0], 0, nil
	}
	if setting >= 1 {
		if setting < len(monitors) {
			return monitors[setting], setting, nil
		}
		return Rect{}, 0, fmt.Errorf("monitor %d out of range (available: 1..%d)", setting, len(monitors)-1)
	}
	if winRect != nil {
		cx := (winRect.Left + winRect.Right) / 2
		cy := (winRect.Top + winRect.Bottom) / 2
		for i := 1; i < len(monitors); i++ {
			m := monitors[i]
			if cx >= m.Left && cx < m.Right && cy >= m.Top && cy < m.Bottom {
				return m, i, nil
			}
		}
	}
	return monitors[1], 1, nil
}
