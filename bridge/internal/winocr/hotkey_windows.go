//go:build windows

package winocr

import (
	"context"
	"fmt"
	"runtime"
	"syscall"
	"unsafe"
)

const (
	wmHotkey = 0x0312
	wmQuit   = 0x0012
)

var (
	user32DLL             = syscall.NewLazyDLL("user32.dll")
	kernel32DLL           = syscall.NewLazyDLL("kernel32.dll")
	procRegisterHotKey    = user32DLL.NewProc("RegisterHotKey")
	procUnregisterHotKey  = user32DLL.NewProc("UnregisterHotKey")
	procGetMessageW       = user32DLL.NewProc("GetMessageW")
	procPostThreadMsgW    = user32DLL.NewProc("PostThreadMessageW")
	procGetCurrentThread  = kernel32DLL.NewProc("GetCurrentThreadId")
)

type winMsg struct {
	HWND    uintptr
	Message uint32
	WParam  uintptr
	LParam  uintptr
	Time    uint32
	Pt      struct{ X, Y int32 }
}

// StartHotkey registers a native Win32 global hotkey on a dedicated OS thread
// and invokes onPress whenever the hotkey fires. Cancel ctx or call the
// returned stop function to unregister and stop the message loop.
func StartHotkey(ctx context.Context, spec string, onPress func()) (func(), error) {
	mods, vk, err := ParseHotkey(spec)
	if err != nil {
		return nil, err
	}

	type initResult struct {
		tid uint32
		err error
	}
	ready := make(chan initResult, 1)
	done := make(chan struct{})

	go func() {
		defer close(done)
		runtime.LockOSThread()
		defer runtime.UnlockOSThread()

		tidRaw, _, _ := procGetCurrentThread.Call()
		tid := uint32(tidRaw)

		const hotkeyID = 1
		ok, _, callErr := procRegisterHotKey.Call(0, hotkeyID, uintptr(mods|ModNoRepeat), uintptr(vk))
		if ok == 0 {
			ready <- initResult{err: fmt.Errorf(
				"could not register global hotkey %q (%w); another app may already be using it — try --hotkey ctrl+f9",
				spec, callErr,
			)}
			return
		}
		defer procUnregisterHotKey.Call(0, hotkeyID)
		ready <- initResult{tid: tid}

		var msg winMsg
		for {
			r, _, _ := procGetMessageW.Call(uintptr(unsafe.Pointer(&msg)), 0, 0, 0)
			if int32(r) <= 0 {
				return
			}
			if msg.Message == wmHotkey && msg.WParam == hotkeyID && onPress != nil {
				onPress()
			}
		}
	}()

	res := <-ready
	if res.err != nil {
		return nil, res.err
	}

	stop := func() {
		procPostThreadMsgW.Call(uintptr(res.tid), wmQuit, 0, 0)
		<-done
	}
	go func() {
		select {
		case <-ctx.Done():
			procPostThreadMsgW.Call(uintptr(res.tid), wmQuit, 0, 0)
		case <-done:
		}
	}()
	return stop, nil
}
