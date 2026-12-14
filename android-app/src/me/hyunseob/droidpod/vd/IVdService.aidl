package me.hyunseob.droidpod.vd;

/**
 * Shizuku UserService AIDL interface for virtual display management.
 * Intentionally exposes no generic shell execution method.
 */
interface IVdService {
    /** Returns Process.myUid() inside the Shizuku UserService process (2000 for adb shell). */
    int getUid() = 1;

    /**
     * Transaction code 16777115 (IBinder.FIRST_CALL_TRANSACTION + 16777114),
     * matching ShizukuApiConstants.USER_SERVICE_TRANSACTION_destroy so Shizuku
     * can stop this UserService cleanly on unbind/removal.
     */
    void destroy() = 16777114;

    /**
     * Creates a trusted virtual display, releasing any previous display first.
     * Pass <= 0 for width/height/dpi to use defaults (720x1584 @ 320dpi).
     * Returns positive displayId on success, or negative error code on failure.
     */
    int createVirtualDisplay(int width, int height, int dpi) = 2;

    /** Releases the active virtual display and its ImageReader. Returns true when cleaned up. */
    boolean releaseVirtualDisplay() = 3;

    /** Launches the LAUNCHER activity of packageName on the active virtual display. */
    boolean launchOnVirtualDisplay(String packageName) = 4;

    /**
     * Returns JSON status containing active, displayId, width, height, dpi,
     * flags/flagsHex/flagsNames, topPackage, topActivity, launchedPackage,
     * hasFrame, frames, error, and lastError.
     */
    String virtualDisplayStatus() = 5;

    /**
     * Captures the latest virtual display frame as JPEG (~quality 80, native size).
     * Returns null if display is inactive or no frame is available (reason recorded in lastError).
     */
    byte[] captureFrame() = 6;

    /** Injects a touch tap (ACTION_DOWN + ACTION_UP) on the active virtual display. */
    boolean tap(int x, int y) = 7;

    /** Injects a touch swipe gesture on the active virtual display. */
    boolean swipe(int x1, int y1, int x2, int y2, int durationMs) = 8;

    /** Injects a key event (ACTION_DOWN + ACTION_UP, e.g. KEYCODE_BACK=4) on the active virtual display. */
    boolean keyEvent(int keyCode) = 9;
}
