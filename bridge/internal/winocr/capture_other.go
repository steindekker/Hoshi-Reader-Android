//go:build !windows

package winocr

import "errors"

// EnableDPIAwareness is a no-op outside Windows.
func EnableDPIAwareness() {}

// CaptureScreen is only implemented on Windows.
func CaptureScreen(int) (CapturedFrame, error) {
	return CapturedFrame{}, errors.New("screen capture requires Windows")
}
