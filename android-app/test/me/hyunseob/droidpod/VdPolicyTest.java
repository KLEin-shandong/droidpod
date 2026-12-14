package me.hyunseob.droidpod;

/** Plain-JVM unit tests for virtual display M5 security & robustness policies. */
final class VdPolicyTest {
    public static void main(String[] args) {
        run();
        System.out.println("VdPolicyTest: " + Check.checks + " checks, " + Check.failures + " failed");
        if (Check.failures > 0) System.exit(1);
    }

    static void run() {
        testIdleTimeoutParsing();
        testIdleTimeoutCalculations();
        testGeometryValidation();
        testSensitiveAppGuardForVirtualDisplay();
        testLockScreenPolicy();
        testPausePolicy();
        testKeepAliveWakeLockPolicy();
    }

    private static void testIdleTimeoutParsing() {
        Check.eq(30, VdPolicy.parseIdleTimeoutMinutes(null), "null defaults to 30");
        Check.eq(0, VdPolicy.parseIdleTimeoutMinutes(0), "0 disables timeout");
        Check.eq(1, VdPolicy.parseIdleTimeoutMinutes(1), "1 minute valid");
        Check.eq(1440, VdPolicy.parseIdleTimeoutMinutes(1440), "24h (1440) valid");
        Check.eq(45, VdPolicy.parseIdleTimeoutMinutes(45.0), "whole double valid");

        for (Object bad : new Object[] {-1, 1441, 1.5, Double.NaN, Double.POSITIVE_INFINITY, "30", Boolean.TRUE}) {
            boolean threw = false;
            try {
                VdPolicy.parseIdleTimeoutMinutes(bad);
            } catch (IllegalArgumentException expected) {
                threw = true;
            }
            Check.that(threw, "invalid idle_timeout_minutes rejected: " + bad);
        }
    }

    private static void testIdleTimeoutCalculations() {
        long t0 = 1_000_000L;
        Check.eq(0L, VdPolicy.computeIdleDeadlineMs(t0, 0), "disabled deadline is 0");
        Check.eq(0L, VdPolicy.computeIdleDeadlineMs(t0, -5), "negative deadline is 0");

        long dl = VdPolicy.computeIdleDeadlineMs(t0, 30);
        Check.eq(t0 + 30L * 60_000L, dl, "30m deadline");
        Check.eq(1800L, VdPolicy.computeIdleRemainingSeconds(t0, dl, true), "1800s remaining at t0");
        Check.eq(1L, VdPolicy.computeIdleRemainingSeconds(dl - 500L, dl, true), "500ms rounds up to 1s");
        Check.eq(0L, VdPolicy.computeIdleRemainingSeconds(dl, dl, true), "0s at deadline");
        Check.eq(0L, VdPolicy.computeIdleRemainingSeconds(t0, dl, false), "0s when inactive");

        Check.that(!VdPolicy.isIdleExpired(dl - 1L, dl, true), "not expired 1ms before deadline");
        Check.that(VdPolicy.isIdleExpired(dl, dl, true), "expired at exact deadline");
        Check.that(!VdPolicy.isIdleExpired(dl + 60_000L, dl, false), "inactive never expired");
        Check.that(!VdPolicy.isIdleExpired(t0 + 999_999_999L, 0L, true), "disabled timeout never expires");

        String msg = VdPolicy.idleStopMessage(30);
        Check.that(msg.contains("30 minutes"), "idle stop message states configured timeout");
    }

    private static void testGeometryValidation() {
        Check.eq(null, VdPolicy.validateGeometry(720, 1584, 320), "default geometry valid");
        Check.eq(null, VdPolicy.validateGeometry(240, 240, 120), "min bounds valid");
        Check.eq(null, VdPolicy.validateGeometry(1080, 2400, 640), "max bounds valid");
        Check.that(VdPolicy.validateGeometry(239, 1584, 320) != null, "width below min rejected");
        Check.that(VdPolicy.validateGeometry(1081, 1584, 320) != null, "width above max rejected");
        Check.that(VdPolicy.validateGeometry(720, 2401, 320) != null, "height above max rejected");
        Check.that(VdPolicy.validateGeometry(720, 1584, 641) != null, "dpi above max rejected");
    }

    private static void testSensitiveAppGuardForVirtualDisplay() {
        // Non-sensitive app allowed.
        Check.eq(null,
                VdPolicy.blockedSensitivePackage(true, "com.hihonor.calculator", "com.hihonor.calculator"),
                "calculator not sensitive");
        // Live top switch from calculator -> Bitwarden must be blocked immediately.
        Check.eq("com.x8bit.bitwarden",
                VdPolicy.blockedSensitivePackage(true, "com.x8bit.bitwarden", "com.hihonor.calculator"),
                "live switch to Bitwarden blocked");
        // Prefix match (com.chase.*) works on virtual display.
        Check.eq("com.chase.sig.android",
                VdPolicy.blockedSensitivePackage(true, "com.chase.sig.android", ""),
                "prefix sensitive package blocked");
        // Empty topPackage falls back to launchedPackage.
        Check.eq("com.google.android.apps.authenticator2",
                VdPolicy.blockedSensitivePackage(true, "", "com.google.android.apps.authenticator2"),
                "launchedPackage fallback blocked");
        // Guard disabled respects existing DroidPod setting.
        Check.eq(null,
                VdPolicy.blockedSensitivePackage(false, "com.x8bit.bitwarden", "com.x8bit.bitwarden"),
                "guard disabled allows app");
    }

    private static void testLockScreenPolicy() {
        Check.that(VdPolicy.isLockedBlockedVirtualDisplayAction("virtual_display_start", 0),
                "start refused while locked");
        Check.that(!VdPolicy.isLockedBlockedVirtualDisplayAction("virtual_display_status", 0),
                "status allowed while locked");
        Check.that(!VdPolicy.isLockedBlockedVirtualDisplayAction("virtual_display_stop", 0),
                "stop allowed while locked");

        for (String action : new String[] {"screenshot", "get_tree", "click", "scroll", "global_action"}) {
            Check.that(VdPolicy.isLockedBlockedVirtualDisplayAction(action, -1),
                    action + " on display_id=-1 refused while locked");
            Check.that(VdPolicy.isLockedBlockedVirtualDisplayAction(action, 3),
                    action + " on display_id=3 refused while locked");
            Check.that(!VdPolicy.isLockedBlockedVirtualDisplayAction(action, 0),
                    action + " on display_id=0 (real screen) untouched by VD lock gate");
        }
    }

    private static void testPausePolicy() {
        for (String action : new String[] {
                "virtual_display_start", "virtual_display_stop", "virtual_display_status",
                "screenshot", "get_tree", "click", "scroll", "global_action"
        }) {
            Check.that(VdPolicy.isPausedBlockedAction(action), action + " blocked while paused");
        }
        Check.that(!VdPolicy.isPausedBlockedAction("pairing_code"), "pairing_code exempt from pause");
    }

    private static void testKeepAliveWakeLockPolicy() {
        long idle = VdPolicy.MCP_WAKELOCK_IDLE_MS;
        long t0 = 1_000_000L;

        // Stopped or paused never holds WakeLock even if VD is active or stream open.
        Check.that(!VdPolicy.shouldHoldWakeLock(false, false, true, 1, t0, t0, idle),
                "stopped service never holds wakelock");
        Check.that(!VdPolicy.shouldHoldWakeLock(true, true, true, 1, t0, t0, idle),
                "paused service never holds wakelock");
        Check.eq(0L, VdPolicy.nextWakeLockCheckDelayMs(true, true, true, 1, t0, t0, idle),
                "paused service next delay is 0");

        // Running + idle (no VD, no streams, no recent MCP activity) releases WakeLock.
        Check.that(!VdPolicy.shouldHoldWakeLock(true, false, false, 0, t0, 0L, idle),
                "idle with no activity releases wakelock");
        Check.that(!VdPolicy.shouldHoldWakeLock(true, false, false, 0, t0 + idle, t0, idle),
                "activity at exact idle boundary releases wakelock");
        Check.that(!VdPolicy.shouldHoldWakeLock(true, false, false, 0, t0 + idle + 1L, t0, idle),
                "expired MCP activity releases wakelock");

        // Active virtual display holds WakeLock and renews periodically.
        Check.that(VdPolicy.shouldHoldWakeLock(true, false, true, 0, t0 + idle * 5, 0L, idle),
                "active VD holds wakelock");
        Check.eq(VdPolicy.WAKELOCK_SLICE_MS / 2L,
                VdPolicy.nextWakeLockCheckDelayMs(true, false, true, 0, t0 + idle * 5, 0L, idle),
                "active VD schedules periodic renew");

        // Open MCP event stream holds WakeLock.
        Check.that(VdPolicy.shouldHoldWakeLock(true, false, false, 1, t0 + idle * 5, 0L, idle),
                "open MCP stream holds wakelock");

        // Recent MCP activity holds WakeLock until idle deadline.
        Check.that(VdPolicy.shouldHoldWakeLock(true, false, false, 0, t0 + 60_000L, t0, idle),
                "recent MCP activity (60s) holds wakelock");
        Check.eq(Math.min(idle - 60_000L, VdPolicy.WAKELOCK_SLICE_MS / 2L),
                VdPolicy.nextWakeLockCheckDelayMs(true, false, false, 0, t0 + 60_000L, t0, idle),
                "recent MCP activity schedules check at idle expiry");
    }
}
