//go:build windows

package winocr

import (
	"fmt"
	"image"
	"strings"
	"sync"
	"syscall"
	"time"
	"unicode/utf16"
	"unsafe"
)

const (
	smXVirtualScreen  = 76
	smYVirtualScreen  = 77
	smCXVirtualScreen = 78
	smCYVirtualScreen = 79

	srcCopy    = 0x00CC0020
	captureBlt = 0x40000000
	dibRGBCols = 0
	biRGB      = 0
)

var (
	gdi32DLL   = syscall.NewLazyDLL("gdi32.dll")
	shcoreDLL  = syscall.NewLazyDLL("shcore.dll")

	procSetProcessDpiAwarenessContext = user32DLL.NewProc("SetProcessDpiAwarenessContext")
	procSetProcessDPIAware            = user32DLL.NewProc("SetProcessDPIAware")
	procSetProcessDpiAwareness        = shcoreDLL.NewProc("SetProcessDpiAwareness")
	procGetForegroundWindow           = user32DLL.NewProc("GetForegroundWindow")
	procGetWindowTextLengthW          = user32DLL.NewProc("GetWindowTextLengthW")
	procGetWindowTextW                = user32DLL.NewProc("GetWindowTextW")
	procGetWindowRect                 = user32DLL.NewProc("GetWindowRect")
	procEnumDisplayMonitors           = user32DLL.NewProc("EnumDisplayMonitors")
	procGetSystemMetrics              = user32DLL.NewProc("GetSystemMetrics")
	procGetDC                         = user32DLL.NewProc("GetDC")
	procReleaseDC                     = user32DLL.NewProc("ReleaseDC")

	procCreateCompatibleDC     = gdi32DLL.NewProc("CreateCompatibleDC")
	procDeleteDC               = gdi32DLL.NewProc("DeleteDC")
	procCreateCompatibleBitmap = gdi32DLL.NewProc("CreateCompatibleBitmap")
	procSelectObject           = gdi32DLL.NewProc("SelectObject")
	procDeleteObject           = gdi32DLL.NewProc("DeleteObject")
	procBitBlt                 = gdi32DLL.NewProc("BitBlt")
	procGetDIBits              = gdi32DLL.NewProc("GetDIBits")
)

var dpiOnce sync.Once

// EnableDPIAwareness opts the process into per-monitor DPI awareness v2 so
// screen captures use native physical pixels on scaled displays.
func EnableDPIAwareness() {
	dpiOnce.Do(func() {
		// DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2 = (HANDLE)-4
		if procSetProcessDpiAwarenessContext.Find() == nil {
			r, _, _ := procSetProcessDpiAwarenessContext.Call(^uintptr(3))
			if r != 0 {
				return
			}
		}
		if procSetProcessDpiAwareness.Find() == nil {
			r, _, _ := procSetProcessDpiAwareness.Call(2)
			if r == 0 {
				return
			}
		}
		if procSetProcessDPIAware.Find() == nil {
			procSetProcessDPIAware.Call()
		}
	})
}

type winRect struct {
	Left   int32
	Top    int32
	Right  int32
	Bottom int32
}

type bitmapInfoHeader struct {
	Size          uint32
	Width         int32
	Height        int32
	Planes        uint16
	BitCount      uint16
	Compression   uint32
	SizeImage     uint32
	XPelsPerMeter int32
	YPelsPerMeter int32
	ClrUsed       uint32
	ClrImportant  uint32
}

func foregroundWindowInfo() (string, *Rect) {
	hwnd, _, _ := procGetForegroundWindow.Call()
	if hwnd == 0 {
		return "", nil
	}

	var title string
	n, _, _ := procGetWindowTextLengthW.Call(hwnd)
	if int32(n) > 0 {
		buf := make([]uint16, int(n)+1)
		got, _, _ := procGetWindowTextW.Call(hwnd, uintptr(unsafe.Pointer(&buf[0])), uintptr(len(buf)))
		if int32(got) > 0 {
			title = strings.TrimSpace(string(utf16.Decode(buf[:got])))
		}
	}

	var r winRect
	var bounds *Rect
	if ok, _, _ := procGetWindowRect.Call(hwnd, uintptr(unsafe.Pointer(&r))); ok != 0 {
		bounds = &Rect{
			Left:   int(r.Left),
			Top:    int(r.Top),
			Right:  int(r.Right),
			Bottom: int(r.Bottom),
		}
	}
	return title, bounds
}

func enumerateMonitors() []Rect {
	vx, _, _ := procGetSystemMetrics.Call(smXVirtualScreen)
	vy, _, _ := procGetSystemMetrics.Call(smYVirtualScreen)
	vw, _, _ := procGetSystemMetrics.Call(smCXVirtualScreen)
	vh, _, _ := procGetSystemMetrics.Call(smCYVirtualScreen)
	virtual := Rect{
		Left:   int(int32(vx)),
		Top:    int(int32(vy)),
		Right:  int(int32(vx)) + int(int32(vw)),
		Bottom: int(int32(vy)) + int(int32(vh)),
	}

	monitors := []Rect{virtual}
	cb := syscall.NewCallback(func(_ uintptr, _ uintptr, lprc *winRect, _ uintptr) uintptr {
		if lprc != nil {
			monitors = append(monitors, Rect{
				Left:   int(lprc.Left),
				Top:    int(lprc.Top),
				Right:  int(lprc.Right),
				Bottom: int(lprc.Bottom),
			})
		}
		return 1
	})
	procEnumDisplayMonitors.Call(0, 0, cb, 0)
	return monitors
}

// CaptureScreen captures the selected monitor on Windows using GDI BitBlt and
// returns an opaque RGBA image along with the active foreground window title.
func CaptureScreen(monitor int) (CapturedFrame, error) {
	EnableDPIAwareness()
	title, winBounds := foregroundWindowInfo()
	ts := time.Now()

	monitors := enumerateMonitors()
	target, idx, err := SelectMonitor(monitors, monitor, winBounds)
	if err != nil {
		return CapturedFrame{}, err
	}
	w, h := target.Width(), target.Height()
	if w <= 0 || h <= 0 {
		return CapturedFrame{}, fmt.Errorf("invalid monitor bounds: %+v", target)
	}

	hdcScreen, _, callErr := procGetDC.Call(0)
	if hdcScreen == 0 {
		return CapturedFrame{}, fmt.Errorf("GetDC failed: %w", callErr)
	}
	defer procReleaseDC.Call(0, hdcScreen)

	hdcMem, _, callErr := procCreateCompatibleDC.Call(hdcScreen)
	if hdcMem == 0 {
		return CapturedFrame{}, fmt.Errorf("CreateCompatibleDC failed: %w", callErr)
	}
	defer procDeleteDC.Call(hdcMem)

	hBitmap, _, callErr := procCreateCompatibleBitmap.Call(hdcScreen, uintptr(w), uintptr(h))
	if hBitmap == 0 {
		return CapturedFrame{}, fmt.Errorf("CreateCompatibleBitmap failed: %w", callErr)
	}
	defer procDeleteObject.Call(hBitmap)

	oldObj, _, _ := procSelectObject.Call(hdcMem, hBitmap)
	defer procSelectObject.Call(hdcMem, oldObj)

	ok, _, callErr := procBitBlt.Call(
		hdcMem, 0, 0, uintptr(w), uintptr(h),
		hdcScreen, uintptr(target.Left), uintptr(target.Top),
		srcCopy|captureBlt,
	)
	if ok == 0 {
		return CapturedFrame{}, fmt.Errorf("BitBlt failed: %w", callErr)
	}

	hdr := bitmapInfoHeader{
		Size:        uint32(unsafe.Sizeof(bitmapInfoHeader{})),
		Width:       int32(w),
		Height:      -int32(h), // negative height = top-down DIB
		Planes:      1,
		BitCount:    32,
		Compression: biRGB,
	}

	pix := make([]byte, w*h*4)
	lines, _, callErr := procGetDIBits.Call(
		hdcMem,
		hBitmap,
		0,
		uintptr(h),
		uintptr(unsafe.Pointer(&pix[0])),
		uintptr(unsafe.Pointer(&hdr)),
		dibRGBCols,
	)
	if lines == 0 {
		return CapturedFrame{}, fmt.Errorf("GetDIBits failed: %w", callErr)
	}

	// Convert BGRA -> opaque RGBA in place.
	for i := 0; i < len(pix); i += 4 {
		pix[i], pix[i+2] = pix[i+2], pix[i]
		pix[i+3] = 0xFF
	}

	img := &image.RGBA{
		Pix:    pix,
		Stride: w * 4,
		Rect:   image.Rect(0, 0, w, h),
	}
	return CapturedFrame{
		Image:        img,
		WindowTitle:  title,
		CapturedAt:   ts,
		MonitorIndex: idx,
	}, nil
}
