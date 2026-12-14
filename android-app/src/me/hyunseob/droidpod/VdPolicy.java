package me.hyunseob.droidpod;

/**
 * Pure-Java policy helpers for virtual display argument validation, idle
 * timeout calculation, Sensitive App Guard package matching, lock-screen
 * gating, and pause gating. Has no {@code android.*} dependencies so it can be
 * verified directly on a plain JVM via {@code android-app/test.sh}.
 */
public final class VdPolicy {
    public static final int DEFAULT_IDLE_TIMEOUT_MINUTES = 30;
    public static final int MIN_IDLE_TIMEOUT_MINUTES = 0;
    public static final int MAX_IDLE_TIMEOUT_MINUTES = 24 * 60; // 1440 minutes (24 hours)

    public static final int MIN_WIDTH = 240;
    public static final int MAX_WIDTH = 1080;
    public static final int MIN_HEIGHT = 240;
    public static final int MAX_HEIGHT = 2400;
    public static final int MIN_DPI = 120;
    public static final int MAX_DPI = 640;

    /** Keep conditional PARTIAL_WAKE_LOCK held for 10 minutes after the last MCP activity, then release when idle. */
    public static final long MCP_WAKELOCK_IDLE_MS = 10 * 60_000L;
    /** Finite per-acquire safety timeout (15 minutes) so a WakeLock can never leak indefinitely. */
    public static final long WAKELOCK_SLICE_MS = 15 * 60_000L;

    private VdPolicy() {
    }

    /**
     * Parses and validates {@code idle_timeout_minutes}.
     * {@code null} yields {@link #DEFAULT_IDLE_TIMEOUT_MINUTES} (30);
     * {@code 0} disables idle auto-stop; values above 1440 (24h) or negative
     * or non-integral values throw {@link IllegalArgumentException}.
     */
    public static int parseIdleTimeoutMinutes(Object raw) {
        if (raw == null) {
            return DEFAULT_IDLE_TIMEOUT_MINUTES;
        }
        if (!(raw instanceof Number)) {
            throw new IllegalArgumentException(
                    "idle_timeout_minutes must be an integer between 0 and "
                            + MAX_IDLE_TIMEOUT_MINUTES + " (0 disables timeout, default "
                            + DEFAULT_IDLE_TIMEOUT_MINUTES + ").");
        }
        double d = ((Number) raw).doubleValue();
        int v = ((Number) raw).intValue();
        if (Double.isNaN(d) || Double.isInfinite(d) || d != (double) v) {
            throw new IllegalArgumentException(
                    "idle_timeout_minutes must be an integer between 0 and "
                            + MAX_IDLE_TIMEOUT_MINUTES + ".");
        }
        if (v < MIN_IDLE_TIMEOUT_MINUTES || v > MAX_IDLE_TIMEOUT_MINUTES) {
            throw new IllegalArgumentException(
                    "idle_timeout_minutes=" + v + " is out of range (0-"
                            + MAX_IDLE_TIMEOUT_MINUTES + "; 0 disables timeout, max 24 hours).");
        }
        return v;
    }

    /** Validates virtual display geometry; returns null if valid, otherwise an error message. */
    public static String validateGeometry(int width, int height, int dpi) {
        if (width < MIN_WIDTH || width > MAX_WIDTH
                || height < MIN_HEIGHT || height > MAX_HEIGHT
                || dpi < MIN_DPI || dpi > MAX_DPI) {
            return "Invalid virtual display geometry " + width + "x" + height + "@" + dpi
                    + " (width " + MIN_WIDTH + "-" + MAX_WIDTH
                    + ", height " + MIN_HEIGHT + "-" + MAX_HEIGHT
                    + ", dpi " + MIN_DPI + "-" + MAX_DPI + ").";
        }
        return null;
    }

    /** Computes the elapsed-realtime deadline in ms, or 0 when idle timeout is disabled. */
    public static long computeIdleDeadlineMs(long nowElapsedMs, int timeoutMinutes) {
        if (timeoutMinutes <= 0) return 0L;
        int clamped = Math.min(timeoutMinutes, MAX_IDLE_TIMEOUT_MINUTES);
        return nowElapsedMs + clamped * 60_000L;
    }

    /** Returns remaining whole seconds until idle auto-stop, or 0 when inactive/disabled/expired. */
    public static long computeIdleRemainingSeconds(long nowElapsedMs, long deadlineElapsedMs, boolean active) {
        if (!active || deadlineElapsedMs <= 0L) return 0L;
        long remainingMs = deadlineElapsedMs - nowElapsedMs;
        if (remainingMs <= 0L) return 0L;
        return (remainingMs + 999L) / 1000L;
    }

    /** Reports whether the active virtual display has reached or passed its idle deadline. */
    public static boolean isIdleExpired(long nowElapsedMs, long deadlineElapsedMs, boolean active) {
        return active && deadlineElapsedMs > 0L && nowElapsedMs >= deadlineElapsedMs;
    }

    /** Human-readable status reason recorded when idle timeout automatically stops the virtual display. */
    public static String idleStopMessage(int timeoutMinutes) {
        return "Virtual display auto-stopped after " + timeoutMinutes + " minutes of inactivity.";
    }

    /** Picks the freshest package name on the virtual display: live topPackage, falling back to launchedPackage. */
    public static String effectivePackage(String topPackage, String launchedPackage) {
        String top = topPackage == null ? "" : topPackage.trim();
        if (!top.isEmpty()) return top;
        return launchedPackage == null ? "" : launchedPackage.trim();
    }

    /**
     * Checks whether the virtual display's current top package (or launched fallback)
     * is covered by {@link SensitiveApps}. Returns the matched package name or {@code null}.
     */
    public static String blockedSensitivePackage(boolean guardEnabled, String topPackage, String launchedPackage) {
        if (!guardEnabled) return null;
        String pkg = effectivePackage(topPackage, launchedPackage);
        if (!pkg.isEmpty() && SensitiveApps.isSensitive(pkg)) {
            return pkg;
        }
        return null;
    }

    /**
     * Lock-screen policy for virtual display RPC actions:
     * <ul>
     *   <li>{@code virtual_display_start}: refused while locked (prevents silently launching apps).</li>
     *   <li>{@code screenshot}, {@code get_tree}, {@code click}, {@code scroll}, {@code global_action}
     *       with {@code display_id != 0}: refused while locked.</li>
     *   <li>{@code virtual_display_status}: allowed (reports {@code real_screen_locked: true}).</li>
     *   <li>{@code virtual_display_stop}: allowed (safe resource teardown).</li>
     * </ul>
     */
    public static boolean isLockedBlockedVirtualDisplayAction(String action, int displayId) {
        if (action == null) return false;
        if ("virtual_display_start".equals(action)) return true;
        if ("virtual_display_status".equals(action) || "virtual_display_stop".equals(action)) {
            return false;
        }
        if (displayId != 0) {
            return "screenshot".equals(action)
                    || "get_tree".equals(action)
                    || "click".equals(action)
                    || "scroll".equals(action)
                    || "global_action".equals(action);
        }
        return false;
    }

    /** Pause policy: every RPC action (including all virtual display actions) except pairing_code is refused while paused. */
    public static boolean isPausedBlockedAction(String action) {
        return action != null && !"pairing_code".equals(action);
    }

    /**
     * Conditional WakeLock policy: hold a {@code PARTIAL_WAKE_LOCK} (never waking the screen)
     * only while the service is running, not paused, and at least one of the following holds:
     * <ul>
     *   <li>a virtual display session is active,</li>
     *   <li>an MCP event stream ({@code GET /mcp}) is currently open, or</li>
     *   <li>authenticated MCP activity occurred within {@code idleWindowMs}.</li>
     * </ul>
     * Releases automatically when idle or paused to limit standby battery draw.
     */
    public static boolean shouldHoldWakeLock(
            boolean serviceRunning,
            boolean paused,
            boolean vdActive,
            int activeMcpStreams,
            long nowElapsedMs,
            long lastMcpActivityElapsedMs,
            long idleWindowMs) {
        if (!serviceRunning || paused) return false;
        if (vdActive || activeMcpStreams > 0) return true;
        if (idleWindowMs <= 0L || lastMcpActivityElapsedMs <= 0L) return false;
        long elapsed = nowElapsedMs - lastMcpActivityElapsedMs;
        return elapsed >= 0L && elapsed < idleWindowMs;
    }

    /**
     * Delay (in ms) until the next WakeLock renewal or idle-release check, or {@code 0} when
     * the WakeLock should be released immediately.
     */
    public static long nextWakeLockCheckDelayMs(
            boolean serviceRunning,
            boolean paused,
            boolean vdActive,
            int activeMcpStreams,
            long nowElapsedMs,
            long lastMcpActivityElapsedMs,
            long idleWindowMs) {
        if (!shouldHoldWakeLock(serviceRunning, paused, vdActive, activeMcpStreams,
                nowElapsedMs, lastMcpActivityElapsedMs, idleWindowMs)) {
            return 0L;
        }
        if (vdActive || activeMcpStreams > 0) {
            return WAKELOCK_SLICE_MS / 2L;
        }
        long remaining = (lastMcpActivityElapsedMs + idleWindowMs) - nowElapsedMs;
        return Math.max(1_000L, Math.min(remaining, WAKELOCK_SLICE_MS / 2L));
    }
}
