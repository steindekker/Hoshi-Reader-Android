// Package winocr implements the Windows fullscreen Google Lens OCR bridge
// (global hotkey, DPI-aware screen capture, OCR session, and per-capture
// screenshot cache) on top of hoshi-bridge's v2 server and session registry.
package winocr

import (
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strconv"
)

// Config holds runtime settings for hoshi-ocr. JSON field names match the
// original Python win-ocr config so existing %APPDATA%\hoshi-ocr\config.json
// files work unchanged.
type Config struct {
	Host                string  `json:"host"`
	Port                int     `json:"port"`
	Token               string  `json:"token"`
	Hostname            string  `json:"hostname"`
	Hotkey              string  `json:"hotkey"`
	Monitor             int     `json:"monitor"` // 0 = active window's monitor, 1..N = specific, -1 = all
	JapaneseOnly        bool    `json:"japanese_only"`
	JoinBlocks          bool    `json:"join_blocks"`
	Dedupe              bool    `json:"dedupe"`
	MaxCues             int     `json:"max_cues"`
	ScreenshotCacheSize int     `json:"screenshot_cache_size"`
	ScreenshotWidth     *int    `json:"screenshot_width"` // nil = honor client maxWidth; 0 = native
	OCRLanguage         string  `json:"ocr_language"`
	OCRTimeoutSec       float64 `json:"ocr_timeout"`
	OCRMaxDimension     int     `json:"ocr_max_dimension"`
	PingIntervalSec     float64 `json:"ping_interval"`
	Beep                bool    `json:"beep"`
	Verbose             bool    `json:"verbose"`
}

// DefaultConfig returns sensible defaults for hoshi-ocr.
func DefaultConfig() Config {
	host, _ := os.Hostname()
	return Config{
		Host:                "0.0.0.0",
		Port:                7277,
		Hostname:            host,
		Hotkey:              "end",
		Monitor:             0,
		JapaneseOnly:        true,
		JoinBlocks:          false,
		Dedupe:              true,
		MaxCues:             200,
		ScreenshotCacheSize: 50,
		ScreenshotWidth:     nil,
		OCRLanguage:         "ja",
		OCRTimeoutSec:       30.0,
		OCRMaxDimension:     1920,
		PingIntervalSec:     20.0,
		Beep:                false,
		Verbose:             false,
	}
}

// DefaultConfigPath returns %APPDATA%\hoshi-ocr\config.json on Windows or
// ~/.config/hoshi-ocr/config.json elsewhere.
func DefaultConfigPath() string {
	if appdata := os.Getenv("APPDATA"); appdata != "" {
		return filepath.Join(appdata, "hoshi-ocr", "config.json")
	}
	home, _ := os.UserHomeDir()
	return filepath.Join(home, ".config", "hoshi-ocr", "config.json")
}

// LoadConfig loads defaults, then an optional JSON config file (if present),
// then environment overrides (HOSHI_OCR_HOST, HOSHI_OCR_PORT, HOSHI_OCR_TOKEN,
// HOSHI_OCR_HOTKEY).
func LoadConfig(path string) (Config, error) {
	cfg := DefaultConfig()
	if path == "" {
		path = DefaultConfigPath()
	}
	if data, err := os.ReadFile(path); err == nil {
		if err := json.Unmarshal(data, &cfg); err != nil {
			return Config{}, fmt.Errorf("parse config %s: %w", path, err)
		}
	} else if !errors.Is(err, os.ErrNotExist) {
		return Config{}, fmt.Errorf("read config %s: %w", path, err)
	}

	if v := os.Getenv("HOSHI_OCR_HOST"); v != "" {
		cfg.Host = v
	}
	if v := os.Getenv("HOSHI_OCR_PORT"); v != "" {
		p, err := strconv.Atoi(v)
		if err != nil {
			return Config{}, fmt.Errorf("invalid HOSHI_OCR_PORT %q: %w", v, err)
		}
		cfg.Port = p
	}
	if v := os.Getenv("HOSHI_OCR_TOKEN"); v != "" {
		cfg.Token = v
	}
	if v := os.Getenv("HOSHI_OCR_HOTKEY"); v != "" {
		cfg.Hotkey = v
	}

	if cfg.MaxCues < 1 {
		cfg.MaxCues = 1
	}
	if cfg.ScreenshotCacheSize < 1 {
		cfg.ScreenshotCacheSize = 1
	}
	return cfg, nil
}
