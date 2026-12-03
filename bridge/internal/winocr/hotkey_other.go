//go:build !windows

package winocr

import (
	"context"
	"errors"
)

// StartHotkey is only supported on Windows.
func StartHotkey(_ context.Context, spec string, _ func()) (func(), error) {
	if _, _, err := ParseHotkey(spec); err != nil {
		return nil, err
	}
	return nil, errors.New("global hotkey requires Windows")
}
