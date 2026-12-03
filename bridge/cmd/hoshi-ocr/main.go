// Command hoshi-ocr is the Windows fullscreen Google Lens OCR companion bridge
// for Hoshi Reader Live (protocol v2).
package main

import (
	"bufio"
	"context"
	"flag"
	"fmt"
	"log/slog"
	"net"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"

	"github.com/steindekker/hoshi-reader/bridge/internal/hub"
	"github.com/steindekker/hoshi-reader/bridge/internal/lens"
	"github.com/steindekker/hoshi-reader/bridge/internal/screenshot"
	"github.com/steindekker/hoshi-reader/bridge/internal/server"
	"github.com/steindekker/hoshi-reader/bridge/internal/session"
	"github.com/steindekker/hoshi-reader/bridge/internal/status"
	"github.com/steindekker/hoshi-reader/bridge/internal/winocr"
)

// version is overridden at build time with -ldflags "-X main.version=...".
var version = "0.2.0"

func main() {
	pauseOnError := false
	for _, arg := range os.Args[1:] {
		if arg == "--pause-on-error" || arg == "-pause-on-error" {
			pauseOnError = true
			break
		}
	}
	if err := run(); err != nil {
		fmt.Fprintln(os.Stderr, "hoshi-ocr:", err)
		if pauseOnError {
			fmt.Fprint(os.Stderr, "\nPress Enter to close...")
			_, _ = bufio.NewReader(os.Stdin).ReadString('\n')
		}
		os.Exit(1)
	}
}

func run() error {
	var (
		configPath   = flag.String("config", "", "path to JSON config (default: %APPDATA%\\hoshi-ocr\\config.json)")
		host         = flag.String("host", "", "bind address (default: 0.0.0.0)")
		port         = flag.Int("port", -1, "HTTP/WebSocket port (default: 7277)")
		token        = flag.String("token", "", "optional Bearer token (or set HOSHI_OCR_TOKEN)")
		hostname     = flag.String("hostname", "", "display hostname reported to Hoshi Reader")
		hotkey       = flag.String("hotkey", "", "global hotkey, e.g. 'end', 'ctrl+f9', 'ctrl+end' (default: end)")
		monitor      = flag.Int("monitor", -99, "monitor: 0 = active window's monitor, 1..N = specific, -1 = all")
		allText      = flag.Bool("all-text", false, "send all OCR blocks instead of filtering to Japanese text")
		joinBlocks   = flag.Bool("join-blocks", false, "join all OCR blocks from one capture into a single cue")
		noDedupe     = flag.Bool("no-dedupe", false, "allow consecutive identical cues")
		shotWidth    = flag.Int("screenshot-width", -1, "override client-requested screenshot maxWidth (e.g. 1920, or 0 for native)")
		beep         = flag.Bool("beep", false, "play a Windows chime when OCR completes")
		once         = flag.Bool("once", false, "capture and OCR the current screen once, print results, and exit")
		imagePath    = flag.String("image", "", "OCR an existing image file with Google Lens, print results, and exit")
		pauseOnErr   = flag.Bool("pause-on-error", false, "wait for Enter before exiting on error (for shortcuts)")
		verbose      = flag.Bool("v", false, "enable debug logging")
		showVersion  = flag.Bool("version", false, "print version and exit")
	)
	flag.Parse()
	_ = pauseOnErr

	if *showVersion {
		fmt.Println("hoshi-ocr", version)
		return nil
	}

	cfg, err := winocr.LoadConfig(*configPath)
	if err != nil {
		return err
	}
	if *host != "" {
		cfg.Host = *host
	}
	if *port >= 0 {
		cfg.Port = *port
	}
	if *token != "" {
		cfg.Token = *token
	}
	if *hostname != "" {
		cfg.Hostname = *hostname
	}
	if *hotkey != "" {
		cfg.Hotkey = *hotkey
	}
	if *monitor != -99 {
		cfg.Monitor = *monitor
	}
	if *allText {
		cfg.JapaneseOnly = false
	}
	if *joinBlocks {
		cfg.JoinBlocks = true
	}
	if *noDedupe {
		cfg.Dedupe = false
	}
	if *shotWidth >= 0 {
		w := *shotWidth
		cfg.ScreenshotWidth = &w
	}
	if *beep {
		cfg.Beep = true
	}
	if *verbose {
		cfg.Verbose = true
	}

	level := slog.LevelInfo
	if cfg.Verbose {
		level = slog.LevelDebug
	}
	log := slog.New(slog.NewTextHandler(os.Stderr, &slog.HandlerOptions{Level: level}))
	slog.SetDefault(log)

	lensClient := lens.New(lens.Options{
		Language:     cfg.OCRLanguage,
		MaxDimension: cfg.OCRMaxDimension,
		Timeout:      time.Duration(cfg.OCRTimeoutSec * float64(time.Second)),
	})

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	if *imagePath != "" {
		return runImageOnce(ctx, lensClient, *imagePath, cfg)
	}
	if *once {
		return runScreenOnce(ctx, lensClient, cfg)
	}

	winocr.EnableDPIAwareness()

	h := hub.New()
	reg := session.NewRegistry(h)
	tracker := status.NewTracker()
	tracker.SetOnChange(func() { h.Publish(server.StatusChanged{}) })
	tracker.SetScreenshot(true, "gdi")
	srcHandle := tracker.Register("lens-ocr", "ocr", fmt.Sprintf("Google Lens (%s)", cfg.Hotkey), true)

	ocrSession := winocr.NewSession(winocr.SessionOptions{
		Config:     cfg,
		Registry:   reg,
		Status:     srcHandle,
		Recognizer: lensClient,
		Log:        log,
	})

	srv := server.New(server.Options{
		Version:      version,
		Hostname:     cfg.Hostname,
		Token:        cfg.Token,
		Registry:     reg,
		Tracker:      tracker,
		Log:          log,
		PingInterval: time.Duration(cfg.PingIntervalSec * float64(time.Second)),
		ReservedIDs:  []string{winocr.SessionID},
	})

	addr := net.JoinHostPort(cfg.Host, fmt.Sprintf("%d", cfg.Port))
	ln, err := net.Listen("tcp", addr)
	if err != nil {
		return err
	}

	stopHotkey, err := winocr.StartHotkey(ctx, cfg.Hotkey, func() {
		go func() {
			_, _ = ocrSession.Trigger(ctx)
		}()
	})
	if err != nil {
		_ = ln.Close()
		return err
	}
	defer stopHotkey()

	monDesc := "active window"
	if cfg.Monitor == -1 {
		monDesc = "all"
	} else if cfg.Monitor > 0 {
		monDesc = fmt.Sprintf("%d", cfg.Monitor)
	}
	log.Info("hoshi-ocr listening (protocol v2)",
		"addr", ln.Addr().String(),
		"hostname", cfg.Hostname,
		"hotkey", cfg.Hotkey,
		"japanese_only", cfg.JapaneseOnly,
		"monitor", monDesc,
		"auth", cfg.Token != "",
		"version", version,
	)
	log.Info("connect from Hoshi Reader Android -> Settings > Live",
		"host", cfg.Hostname,
		"port", cfg.Port,
	)

	errc := make(chan error, 1)
	go func() { errc <- srv.Serve(ln) }()

	select {
	case err := <-errc:
		stop()
		return err
	case <-ctx.Done():
	}

	log.Info("shutting down hoshi-ocr")
	sctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	return srv.Shutdown(sctx)
}

func runImageOnce(ctx context.Context, client *lens.Client, path string, cfg winocr.Config) error {
	img, err := screenshot.DecodeFile(path)
	if err != nil {
		return fmt.Errorf("decode %s: %w", path, err)
	}
	texts, err := client.RecognizeTexts(ctx, img, lens.ExtractOptions{
		JapaneseOnly: cfg.JapaneseOnly,
		JoinBlocks:   cfg.JoinBlocks,
	})
	if err != nil {
		return err
	}
	b := img.Bounds()
	fmt.Printf("Image: %s | Size: %dx%d\n", path, b.Dx(), b.Dy())
	printTexts(texts)
	return nil
}

func runScreenOnce(ctx context.Context, client *lens.Client, cfg winocr.Config) error {
	winocr.EnableDPIAwareness()
	frame, err := winocr.CaptureScreen(cfg.Monitor)
	if err != nil {
		return err
	}
	texts, err := client.RecognizeTexts(ctx, frame.Image, lens.ExtractOptions{
		JapaneseOnly: cfg.JapaneseOnly,
		JoinBlocks:   cfg.JoinBlocks,
	})
	if err != nil {
		return err
	}
	b := frame.Image.Bounds()
	title := strings.TrimSpace(frame.WindowTitle)
	if title == "" {
		title = "(none)"
	}
	fmt.Printf("Window: %s | Monitor: %d | Size: %dx%d\n", title, frame.MonitorIndex, b.Dx(), b.Dy())
	printTexts(texts)
	return nil
}

func printTexts(texts []string) {
	if len(texts) == 0 {
		fmt.Println("(no matching text detected)")
		return
	}
	for i, t := range texts {
		fmt.Printf("[%d] %s\n", i+1, t)
	}
}
