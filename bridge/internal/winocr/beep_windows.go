//go:build windows

package winocr

var procMessageBeep = user32DLL.NewProc("MessageBeep")

// Beep plays a subtle Windows chime when enabled.
func Beep() {
	procMessageBeep.Call(0)
}
