//go:build !windows

package hook

import (
	"fmt"
	"os"
	"syscall"
)

// ServerDir mirrors Wine's server_dir: the prefix's device and inode in hex.
func (OSFS) ServerDir(prefix string) (string, error) {
	var st syscall.Stat_t
	if err := syscall.Stat(prefix, &st); err != nil {
		return "", err
	}
	return fmt.Sprintf("/tmp/.wine-%d/server-%x-%x", os.Getuid(), uint64(st.Dev), st.Ino), nil
}
