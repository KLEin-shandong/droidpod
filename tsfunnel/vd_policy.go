package main

import (
	"encoding/json"
	"fmt"
	"math"
	"time"
)

const (
	defaultVdIdleTimeoutMinutes = 30
	minVdIdleTimeoutMinutes     = 0
	maxVdIdleTimeoutMinutes     = 24 * 60 // 1440 minutes (24 hours)

	defaultVdWidth  = 720
	defaultVdHeight = 1584
	defaultVdDPI    = 320

	minVdWidth  = 240
	maxVdWidth  = 1080
	minVdHeight = 240
	maxVdHeight = 2400
	minVdDPI    = 120
	maxVdDPI    = 640
)

func parseStrictInt(raw any) (int, bool) {
	switch v := raw.(type) {
	case int:
		return v, true
	case int32:
		return int(v), true
	case int64:
		if v < math.MinInt32 || v > math.MaxInt32 {
			return 0, false
		}
		return int(v), true
	case float64:
		if math.IsNaN(v) || math.IsInf(v, 0) || math.Trunc(v) != v {
			return 0, false
		}
		if v < math.MinInt32 || v > math.MaxInt32 {
			return 0, false
		}
		return int(v), true
	case json.Number:
		if n, err := v.Int64(); err == nil {
			if n < math.MinInt32 || n > math.MaxInt32 {
				return 0, false
			}
			return int(n), true
		}
		if f, err := v.Float64(); err == nil && !math.IsNaN(f) && !math.IsInf(f, 0) && math.Trunc(f) == f {
			if f < math.MinInt32 || f > math.MaxInt32 {
				return 0, false
			}
			return int(f), true
		}
		return 0, false
	default:
		return 0, false
	}
}

// parseVdIdleTimeoutMinutes validates the optional idle_timeout_minutes start
// argument. Omitted or nil defaults to 30 minutes; 0 disables idle auto-stop;
// values must be integers in [0, 1440] (24 hours max).
func parseVdIdleTimeoutMinutes(args map[string]any) (int, error) {
	if args == nil {
		return defaultVdIdleTimeoutMinutes, nil
	}
	raw, ok := args["idle_timeout_minutes"]
	if !ok || raw == nil {
		return defaultVdIdleTimeoutMinutes, nil
	}
	v, ok := parseStrictInt(raw)
	if !ok {
		return 0, fmt.Errorf("idle_timeout_minutes must be an integer between %d and %d (0 disables timeout, default %d).",
			minVdIdleTimeoutMinutes, maxVdIdleTimeoutMinutes, defaultVdIdleTimeoutMinutes)
	}
	if v < minVdIdleTimeoutMinutes || v > maxVdIdleTimeoutMinutes {
		return 0, fmt.Errorf("idle_timeout_minutes=%d is out of range (%d-%d; 0 disables timeout, max 24 hours).",
			v, minVdIdleTimeoutMinutes, maxVdIdleTimeoutMinutes)
	}
	return v, nil
}

func validateVdGeometry(width, height, dpi int) error {
	if width <= 0 {
		width = defaultVdWidth
	}
	if height <= 0 {
		height = defaultVdHeight
	}
	if dpi <= 0 {
		dpi = defaultVdDPI
	}
	if width < minVdWidth || width > maxVdWidth ||
		height < minVdHeight || height > maxVdHeight ||
		dpi < minVdDPI || dpi > maxVdDPI {
		return fmt.Errorf("Invalid virtual display geometry %dx%d@%d (width %d-%d, height %d-%d, dpi %d-%d).",
			width, height, dpi, minVdWidth, maxVdWidth, minVdHeight, maxVdHeight, minVdDPI, maxVdDPI)
	}
	return nil
}

// validateVdStartArgs validates arguments to phone_virtual_display_start before
// forwarding to the phone bridge.
func validateVdStartArgs(args map[string]any) error {
	if args == nil {
		return nil
	}
	if _, err := parseVdIdleTimeoutMinutes(args); err != nil {
		return err
	}
	width := defaultVdWidth
	if raw, ok := args["width"]; ok && raw != nil {
		v, ok := parseStrictInt(raw)
		if !ok {
			return fmt.Errorf("width must be an integer (%d-%d).", minVdWidth, maxVdWidth)
		}
		if v < 0 {
			return fmt.Errorf("width must be positive (%d-%d).", minVdWidth, maxVdWidth)
		}
		width = v
	}
	height := defaultVdHeight
	if raw, ok := args["height"]; ok && raw != nil {
		v, ok := parseStrictInt(raw)
		if !ok {
			return fmt.Errorf("height must be an integer (%d-%d).", minVdHeight, maxVdHeight)
		}
		if v < 0 {
			return fmt.Errorf("height must be positive (%d-%d).", minVdHeight, maxVdHeight)
		}
		height = v
	}
	dpi := defaultVdDPI
	if raw, ok := args["dpi"]; ok && raw != nil {
		v, ok := parseStrictInt(raw)
		if !ok {
			return fmt.Errorf("dpi must be an integer (%d-%d).", minVdDPI, maxVdDPI)
		}
		if v < 0 {
			return fmt.Errorf("dpi must be positive (%d-%d).", minVdDPI, maxVdDPI)
		}
		dpi = v
	}
	if err := validateVdGeometry(width, height, dpi); err != nil {
		return err
	}
	if raw, ok := args["package"]; ok && raw != nil {
		if _, ok := raw.(string); !ok {
			return fmt.Errorf("package must be a string.")
		}
	}
	return nil
}

// vdIdleTimeoutDuration converts an idle timeout in minutes to a Duration.
// Values <= 0 disable idle auto-stop (returns 0).
func vdIdleTimeoutDuration(minutes int) time.Duration {
	if minutes <= 0 {
		return 0
	}
	if minutes > maxVdIdleTimeoutMinutes {
		minutes = maxVdIdleTimeoutMinutes
	}
	return time.Duration(minutes) * time.Minute
}

// vdIdleDeadline returns the idle auto-stop deadline from now, or zero Time
// when idle timeout is disabled (minutes <= 0).
func vdIdleDeadline(now time.Time, minutes int) time.Time {
	d := vdIdleTimeoutDuration(minutes)
	if d <= 0 {
		return time.Time{}
	}
	return now.Add(d)
}

// vdIdleRemainingSeconds returns remaining whole seconds (rounded up) until the
// idle auto-stop deadline, or 0 when inactive, disabled, or already expired.
func vdIdleRemainingSeconds(now, deadline time.Time, active bool) int64 {
	if !active || deadline.IsZero() {
		return 0
	}
	rem := deadline.Sub(now)
	if rem <= 0 {
		return 0
	}
	ms := rem.Milliseconds()
	if ms <= 0 {
		return 1
	}
	return (ms + 999) / 1000
}

// vdIdleExpired reports whether an active virtual display has reached or passed
// its idle auto-stop deadline.
func vdIdleExpired(now, deadline time.Time, active bool) bool {
	return active && !deadline.IsZero() && !now.Before(deadline)
}
