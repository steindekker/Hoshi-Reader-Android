//go:build !windows

package winocr

// Beep is a no-op outside Windows.
func Beep() {}
