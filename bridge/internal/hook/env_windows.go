//go:build windows

package hook

import "errors"

// ServerDir is only used for Wine/Proton prefixes on Linux.
func (OSFS) ServerDir(string) (string, error) {
	return "", errors.ErrUnsupported
}
