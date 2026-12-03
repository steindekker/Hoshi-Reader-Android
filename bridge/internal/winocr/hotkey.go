package winocr

import (
	"fmt"
	"strings"
)

// Win32 modifier flags for RegisterHotKey.
const (
	ModAlt      uint32 = 0x0001
	ModControl  uint32 = 0x0002
	ModShift    uint32 = 0x0004
	ModWin      uint32 = 0x0008
	ModNoRepeat uint32 = 0x4000
)

var modifiers = map[string]uint32{
	"alt":     ModAlt,
	"ctrl":    ModControl,
	"control": ModControl,
	"shift":   ModShift,
	"win":     ModWin,
	"super":   ModWin,
	"meta":    ModWin,
}

var namedKeys = func() map[string]uint32 {
	m := map[string]uint32{
		"backspace":   0x08,
		"tab":         0x09,
		"enter":       0x0D,
		"return":      0x0D,
		"pause":       0x13,
		"capslock":    0x14,
		"esc":         0x1B,
		"escape":      0x1B,
		"space":       0x20,
		"pageup":      0x21,
		"pgup":        0x21,
		"pagedown":    0x22,
		"pgdn":        0x22,
		"end":         0x23,
		"home":        0x24,
		"left":        0x25,
		"up":          0x26,
		"right":       0x27,
		"down":        0x28,
		"printscreen": 0x2C,
		"prtsc":       0x2C,
		"insert":      0x2D,
		"ins":         0x2D,
		"delete":      0x2E,
		"del":         0x2E,
		"numlock":     0x90,
		"scrolllock":  0x91,
		"oem_3":       0xC0,
		"grave":       0xC0,
		"`":           0xC0,
		"-":           0xBD,
		"=":           0xBB,
		"[":           0xDB,
		"]":           0xDD,
		"\\":          0xDC,
		";":           0xBA,
		"'":           0xDE,
		",":           0xBC,
		".":           0xBE,
		"/":           0xBF,
	}
	for n := 1; n <= 24; n++ {
		m[fmt.Sprintf("f%d", n)] = uint32(0x6F + n)
	}
	for n := 0; n <= 9; n++ {
		m[fmt.Sprintf("numpad%d", n)] = uint32(0x60 + n)
	}
	return m
}()

// ParseHotkey parses a hotkey string like "end", "ctrl+f9", or "ctrl+alt+o"
// into Win32 RegisterHotKey (modifiers, virtualKey).
func ParseHotkey(spec string) (uint32, uint32, error) {
	rawParts := strings.Split(spec, "+")
	var parts []string
	for _, p := range rawParts {
		p = strings.ToLower(strings.TrimSpace(p))
		if p != "" {
			parts = append(parts, p)
		}
	}
	if len(parts) == 0 {
		return 0, 0, fmt.Errorf("hotkey cannot be empty")
	}

	var mods uint32
	var keyToken string
	for _, part := range parts {
		if m, ok := modifiers[part]; ok {
			mods |= m
			continue
		}
		if keyToken != "" {
			return 0, 0, fmt.Errorf("hotkey %q specifies more than one non-modifier key: %q, %q", spec, keyToken, part)
		}
		keyToken = part
	}
	if keyToken == "" {
		return 0, 0, fmt.Errorf("hotkey %q must include a non-modifier key (e.g. 'end' or 'ctrl+f9')", spec)
	}

	if vk, ok := namedKeys[keyToken]; ok {
		return mods, vk, nil
	}
	if len(keyToken) == 1 {
		ch := keyToken[0]
		if (ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9') {
			return mods, uint32(strings.ToUpper(keyToken)[0]), nil
		}
	}
	return 0, 0, fmt.Errorf("unsupported key %q in hotkey %q (examples: 'end', 'ctrl+end', 'ctrl+f9', 'pause')", keyToken, spec)
}
