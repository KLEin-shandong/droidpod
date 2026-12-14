package me.hyunseob.droidpod.vd;

import android.app.ActivityOptions;
import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.hardware.display.VirtualDisplayConfig;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import org.json.JSONObject;

/**
 * Shizuku UserService running with Shizuku's privileged uid (typically shell, uid=2000).
 * Manages a single trusted virtual display backed by a low-memory ImageReader and launches
 * validated package LAUNCHER activities onto it without disturbing the physical screen.
 * Intentionally exposes no generic shell command execution interface.
 */
public class VdUserService extends IVdService.Stub {
    private static final String TAG = "DroidPodVdService";
    private static final String VD_NAME = "DroidPodVD";
    private static final String SHELL_PACKAGE = "com.android.shell";

    public static final int DEFAULT_WIDTH = 720;
    public static final int DEFAULT_HEIGHT = 1584;
    public static final int DEFAULT_DPI = 320;

    private static final int MIN_WIDTH = 240;
    private static final int MAX_WIDTH = 1080;
    private static final int MIN_HEIGHT = 240;
    private static final int MAX_HEIGHT = 2400;
    private static final int MIN_DPI = 120;
    private static final int MAX_DPI = 640;

    public static final int ERR_INVALID_ARGS = -1;
    public static final int ERR_PERMISSION_DENIED = -2;
    public static final int ERR_CREATE_FAILED = -3;
    public static final int ERR_INTERNAL = -4;

    private static final int USER_ID_PRIMARY = 0;
    private static final int DISPLAY_IME_POLICY_HIDE_FALLBACK = 2;

    private static final int JPEG_QUALITY_DEFAULT = 80;
    private static final int JPEG_QUALITY_FALLBACK_1 = 60;
    private static final int JPEG_QUALITY_FALLBACK_2 = 45;
    private static final int MAX_BINDER_JPEG_BYTES = 700 * 1024;

    private static final int INJECT_INPUT_EVENT_MODE_ASYNC = 0;
    private static final long TAP_HOLD_MS = 40L;
    private static final long KEY_HOLD_MS = 20L;
    private static final int SWIPE_DEFAULT_DURATION_MS = 300;
    private static final int SWIPE_MIN_DURATION_MS = 50;
    private static final int SWIPE_MAX_DURATION_MS = 5000;
    private static final int SWIPE_MAX_REQUEST_DURATION_MS = 10000;

    private static final Pattern PACKAGE_NAME_PATTERN =
            Pattern.compile("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+$");

    // Standard public & hidden DisplayManager virtual display flag bitmasks (resolved dynamically first).
    private static final int FALLBACK_FLAG_PUBLIC = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC; // 1 << 0
    private static final int FALLBACK_FLAG_OWN_CONTENT_ONLY = DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY; // 1 << 3
    private static final int FALLBACK_FLAG_SUPPORTS_TOUCH = 1 << 6;
    private static final int FALLBACK_FLAG_ROTATES_WITH_CONTENT = 1 << 7;
    private static final int FALLBACK_FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 << 8;
    private static final int FALLBACK_FLAG_TRUSTED = 1 << 10;
    private static final int FALLBACK_FLAG_OWN_DISPLAY_GROUP = 1 << 11;
    private static final int FALLBACK_FLAG_ALWAYS_UNLOCKED = 1 << 12;

    static {
        exemptHiddenApisBestEffort();
    }

    private final Object lock = new Object();
    private final Object frameLock = new Object();
    private final Object inputLock = new Object();
    private final Context injectedContext;
    private final AtomicLong totalFrames = new AtomicLong(0);

    private Context cachedShellContext;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;
    private HandlerThread readerThread;
    private int displayId = -1;
    private int width;
    private int height;
    private int dpi;
    private int activeFlags;
    private String activeFlagsNames = "";
    private String createPath = "";
    private boolean imePolicyApplied;
    private String launchedPackage = "";
    private String launchedComponent = "";
    private String lastError = "";

    // Latest frame cache (guarded solely by frameLock; never acquire lock while holding frameLock).
    private Bitmap latestBitmap;
    private byte[] packedRowBytes;
    private ByteBuffer packedRowBuffer;
    private long latestFrameSeq;
    private long cachedJpegSeq;
    private byte[] cachedJpeg;

    public VdUserService() {
        this.injectedContext = null;
    }

    public VdUserService(Context context) {
        // Shizuku prefers the (Context) constructor when present.
        this.injectedContext = context;
    }

    @Override
    public int getUid() {
        return Process.myUid();
    }

    @Override
    public void destroy() {
        Log.i(TAG, "VdUserService.destroy() called; cleaning up virtual display and exiting.");
        synchronized (lock) {
            releaseLocked();
        }
        System.exit(0);
    }

    @Override
    public int createVirtualDisplay(int reqWidth, int reqHeight, int reqDpi) {
        int w = reqWidth <= 0 ? DEFAULT_WIDTH : reqWidth;
        int h = reqHeight <= 0 ? DEFAULT_HEIGHT : reqHeight;
        int d = reqDpi <= 0 ? DEFAULT_DPI : reqDpi;

        synchronized (lock) {
            // Always release any existing virtual display first to keep a single clean session.
            releaseLocked();

            if (w < MIN_WIDTH || w > MAX_WIDTH || h < MIN_HEIGHT || h > MAX_HEIGHT
                    || d < MIN_DPI || d > MAX_DPI) {
                lastError = "invalid display size/dpi: " + w + "x" + h + "@" + d;
                Log.w(TAG, lastError);
                return ERR_INVALID_ARGS;
            }

            try {
                Context shellCtx = resolveShellContextLocked();
                if (shellCtx == null) {
                    lastError = "failed to resolve shell Context";
                    Log.e(TAG, lastError);
                    return ERR_CREATE_FAILED;
                }

                // Allocate low-memory ImageReader (maxImages=2) and keep only the latest frame in a
                // single reusable Bitmap, closing every acquired Image immediately in finally.
                HandlerThread ht = new HandlerThread("vd-image-reader");
                ht.start();
                Handler handler = new Handler(ht.getLooper());
                ImageReader reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2);
                totalFrames.set(0);
                reader.setOnImageAvailableListener(this::drainLatestFrameFromReader, handler);

                readerThread = ht;
                imageReader = reader;

                Surface surface = reader.getSurface();
                List<FlagTier> tiers = buildFlagTiers();
                List<String> failureNotes = new ArrayList<>();
                boolean sawSecurityException = false;

                for (FlagTier tier : tiers) {
                    CreateResult res = tryCreateWithFlags(shellCtx, w, h, d, surface, tier.flags);
                    if (res.virtualDisplay != null) {
                        Display disp = res.virtualDisplay.getDisplay();
                        int id = disp != null ? disp.getDisplayId() : -1;
                        if (id > 0) {
                            virtualDisplay = res.virtualDisplay;
                            displayId = id;
                            width = w;
                            height = h;
                            dpi = d;
                            activeFlags = tier.flags;
                            activeFlagsNames = tier.names;
                            createPath = res.path;
                            imePolicyApplied = applyImePolicyHideBestEffort(id);
                            launchedPackage = "";
                            launchedComponent = "";
                            lastError = "";
                            Log.i(TAG, "Created virtual display #" + id + " (" + w + "x" + h + "@" + d
                                    + ") via " + createPath + " flags=0x" + Integer.toHexString(tier.flags)
                                    + " [" + tier.names + "] imeHide=" + imePolicyApplied);
                            return id;
                        }
                        safeReleaseDisplay(res.virtualDisplay);
                        failureNotes.add(tier.label + ": invalid displayId=" + id);
                    } else {
                        if (res.securityException) sawSecurityException = true;
                        failureNotes.add(tier.label + ": " + res.error);
                        Log.w(TAG, "Virtual display creation failed for " + tier.label + ": " + res.error);
                    }
                }

                // All tiers failed: clean up ImageReader and thread immediately.
                releaseLocked();
                lastError = "createVirtualDisplay failed: " + joinNotes(failureNotes);
                Log.e(TAG, lastError);
                return sawSecurityException ? ERR_PERMISSION_DENIED : ERR_CREATE_FAILED;
            } catch (Throwable t) {
                releaseLocked();
                lastError = "createVirtualDisplay exception: " + rootMessage(t);
                Log.e(TAG, lastError, t);
                return isSecurityException(t) ? ERR_PERMISSION_DENIED : ERR_INTERNAL;
            }
        }
    }

    @Override
    public boolean releaseVirtualDisplay() {
        synchronized (lock) {
            try {
                releaseLocked();
                lastError = "";
                return true;
            } catch (Throwable t) {
                lastError = "releaseVirtualDisplay failed: " + rootMessage(t);
                Log.e(TAG, lastError, t);
                return false;
            }
        }
    }

    @Override
    public boolean launchOnVirtualDisplay(String packageName) {
        if (!isValidPackageName(packageName)) {
            synchronized (lock) {
                lastError = "invalid package name: " + (packageName == null ? "null" : packageName);
            }
            Log.w(TAG, "Rejected launch with invalid package name.");
            return false;
        }

        int targetDisplayId;
        Context shellCtx;
        synchronized (lock) {
            if (virtualDisplay == null || displayId <= 0) {
                lastError = "virtual display is not active";
                return false;
            }
            targetDisplayId = displayId;
            shellCtx = resolveShellContextLocked();
        }

        if (shellCtx == null) {
            synchronized (lock) {
                lastError = "failed to resolve shell Context for launch";
            }
            return false;
        }

        try {
            ComponentName launcher = resolveLauncherComponent(shellCtx, packageName);
            if (launcher == null) {
                synchronized (lock) {
                    lastError = "package not found or no launcher activity: " + packageName;
                }
                Log.w(TAG, "No LAUNCHER activity found for package: " + packageName);
                return false;
            }

            Intent intent = new Intent(Intent.ACTION_MAIN);
            intent.addCategory(Intent.CATEGORY_LAUNCHER);
            intent.setComponent(launcher);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);

            ActivityOptions options = ActivityOptions.makeBasic();
            options.setLaunchDisplayId(targetDisplayId);
            Bundle optionsBundle = options.toBundle();

            String callingPkg = callingPackageName();
            List<String> attempts = new ArrayList<>();

            // Path 1: IActivityTaskManager.startActivityAsUser (Android 10-16 primary path).
            String atmErr = tryStartViaBinderService(
                    "IActivityTaskManager",
                    getActivityTaskManagerService(),
                    callingPkg,
                    intent,
                    optionsBundle);
            if (atmErr == null) {
                synchronized (lock) {
                    launchedPackage = packageName;
                    launchedComponent = launcher.flattenToShortString();
                    lastError = "";
                }
                Log.i(TAG, "Launched " + launcher.flattenToShortString()
                        + " on display #" + targetDisplayId + " via IActivityTaskManager");
                return true;
            }
            attempts.add("ATM: " + atmErr);

            // Path 2: IActivityManager.startActivityAsUser fallback.
            String amErr = tryStartViaBinderService(
                    "IActivityManager",
                    getActivityManagerService(),
                    callingPkg,
                    intent,
                    optionsBundle);
            if (amErr == null) {
                synchronized (lock) {
                    launchedPackage = packageName;
                    launchedComponent = launcher.flattenToShortString();
                    lastError = "";
                }
                Log.i(TAG, "Launched " + launcher.flattenToShortString()
                        + " on display #" + targetDisplayId + " via IActivityManager");
                return true;
            }
            attempts.add("AM: " + amErr);

            // Path 3: Context.startActivity(intent, optionsBundle) last-resort fallback.
            try {
                shellCtx.startActivity(intent, optionsBundle);
                synchronized (lock) {
                    launchedPackage = packageName;
                    launchedComponent = launcher.flattenToShortString();
                    lastError = "";
                }
                Log.i(TAG, "Launched " + launcher.flattenToShortString()
                        + " on display #" + targetDisplayId + " via Context.startActivity");
                return true;
            } catch (Throwable ctxErr) {
                attempts.add("Context: " + rootMessage(ctxErr));
            }

            synchronized (lock) {
                lastError = "launch failed for " + packageName + " on display #" + targetDisplayId
                        + " (" + joinNotes(attempts) + ")";
            }
            Log.e(TAG, lastError);
            return false;
        } catch (Throwable t) {
            synchronized (lock) {
                lastError = "launch exception for " + packageName + ": " + rootMessage(t);
            }
            Log.e(TAG, lastError, t);
            return false;
        }
    }

    @Override
    public String virtualDisplayStatus() {
        boolean active;
        int curDisplayId;
        int curWidth;
        int curHeight;
        int curDpi;
        int curFlags;
        String curFlagsNames;
        String curCreatePath;
        boolean curImeApplied;
        String curLaunchedPkg;
        String curLaunchedComp;
        String curError;

        synchronized (lock) {
            active = virtualDisplay != null && displayId > 0;
            curDisplayId = active ? displayId : -1;
            curWidth = active ? width : 0;
            curHeight = active ? height : 0;
            curDpi = active ? dpi : 0;
            curFlags = active ? activeFlags : 0;
            curFlagsNames = active ? activeFlagsNames : "";
            curCreatePath = active ? createPath : "";
            curImeApplied = active && imePolicyApplied;
            curLaunchedPkg = active ? launchedPackage : "";
            curLaunchedComp = active ? launchedComponent : "";
            curError = lastError == null ? "" : lastError;
        }

        boolean hasFrame;
        synchronized (frameLock) {
            hasFrame = active && latestFrameSeq > 0 && latestBitmap != null && !latestBitmap.isRecycled();
        }

        TopActivityInfo top = active ? queryTopActivityOnDisplay(curDisplayId) : TopActivityInfo.EMPTY;

        try {
            JSONObject obj = new JSONObject();
            obj.put("active", active);
            obj.put("displayId", curDisplayId);
            obj.put("width", curWidth);
            obj.put("height", curHeight);
            obj.put("dpi", curDpi);
            obj.put("flags", curFlags);
            obj.put("flagsHex", active ? "0x" + Integer.toHexString(curFlags) : "");
            obj.put("flagsNames", curFlagsNames);
            obj.put("createPath", curCreatePath);
            obj.put("imePolicyApplied", curImeApplied);
            obj.put("launchedPackage", curLaunchedPkg);
            obj.put("launchedComponent", curLaunchedComp);
            obj.put("topPackage", top.packageName);
            obj.put("topActivity", top.componentShort);
            obj.put("topSource", top.source);
            obj.put("hasFrame", hasFrame);
            obj.put("frames", totalFrames.get());
            obj.put("error", curError);
            obj.put("lastError", curError);
            return obj.toString();
        } catch (Throwable t) {
            return "{\"active\":" + active + ",\"displayId\":" + curDisplayId
                    + ",\"error\":\"status json error: " + sanitizeForJson(rootMessage(t))
                    + "\",\"lastError\":\"status json error: " + sanitizeForJson(rootMessage(t)) + "\"}";
        }
    }

    @Override
    public byte[] captureFrame() {
        ImageReader reader;
        int curDisplayId;
        synchronized (lock) {
            if (virtualDisplay == null || displayId <= 0 || imageReader == null) {
                lastError = "captureFrame failed: virtual display is not active";
                return null;
            }
            reader = imageReader;
            curDisplayId = displayId;
        }

        // Pull any pending frame not yet processed by the ImageReader HandlerThread.
        drainLatestFrameFromReader(reader);

        byte[] jpeg;
        String encodeErr = null;
        synchronized (frameLock) {
            if (latestFrameSeq <= 0 || latestBitmap == null || latestBitmap.isRecycled()) {
                jpeg = null;
                encodeErr = "no frame available yet on display #" + curDisplayId;
            } else if (cachedJpeg != null && cachedJpegSeq == latestFrameSeq) {
                jpeg = cachedJpeg;
            } else {
                try {
                    jpeg = encodeBitmapToJpeg(latestBitmap);
                    if (jpeg == null || jpeg.length == 0) {
                        encodeErr = "captureFrame JPEG compression returned empty bytes";
                        jpeg = null;
                    } else {
                        cachedJpeg = jpeg;
                        cachedJpegSeq = latestFrameSeq;
                    }
                } catch (Throwable t) {
                    encodeErr = "captureFrame encode exception: " + rootMessage(t);
                    jpeg = null;
                }
            }
        }

        if (jpeg == null) {
            setLastError(encodeErr != null ? encodeErr : "captureFrame failed: no frame available");
            return null;
        }

        clearCaptureLastErrorIfMatching();
        return jpeg;
    }

    @Override
    public boolean tap(int x, int y) {
        int targetDisplayId;
        int curWidth;
        int curHeight;
        synchronized (lock) {
            if (virtualDisplay == null || displayId <= 0) {
                lastError = "tap failed: virtual display is not active";
                return false;
            }
            targetDisplayId = displayId;
            curWidth = width;
            curHeight = height;
        }

        if (x < 0 || x >= curWidth || y < 0 || y >= curHeight) {
            setLastError("tap coordinates out of bounds: (" + x + "," + y + ") for " + curWidth + "x" + curHeight);
            return false;
        }

        synchronized (inputLock) {
            long downTime = SystemClock.uptimeMillis();
            if (!injectTouchEvent(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, targetDisplayId, "tap DOWN")) {
                return false;
            }
            if (!sleepInterruptibly(TAP_HOLD_MS)) {
                setLastError("tap interrupted between DOWN and UP");
                return false;
            }
            if (!isActiveDisplay(targetDisplayId)) {
                setLastError("tap aborted: virtual display #" + targetDisplayId + " was released");
                return false;
            }
            long upTime = Math.max(downTime, SystemClock.uptimeMillis());
            if (!injectTouchEvent(downTime, upTime, MotionEvent.ACTION_UP, x, y, targetDisplayId, "tap UP")) {
                return false;
            }
        }

        setLastError("");
        return true;
    }

    @Override
    public boolean swipe(int x1, int y1, int x2, int y2, int durationMs) {
        int targetDisplayId;
        int curWidth;
        int curHeight;
        synchronized (lock) {
            if (virtualDisplay == null || displayId <= 0) {
                lastError = "swipe failed: virtual display is not active";
                return false;
            }
            targetDisplayId = displayId;
            curWidth = width;
            curHeight = height;
        }

        if (x1 < 0 || x1 >= curWidth || y1 < 0 || y1 >= curHeight
                || x2 < 0 || x2 >= curWidth || y2 < 0 || y2 >= curHeight) {
            setLastError("swipe coordinates out of bounds: (" + x1 + "," + y1 + ")->("
                    + x2 + "," + y2 + ") for " + curWidth + "x" + curHeight);
            return false;
        }
        if (durationMs < 0 || durationMs > SWIPE_MAX_REQUEST_DURATION_MS) {
            setLastError("swipe invalid durationMs: " + durationMs);
            return false;
        }
        int effectiveDuration = durationMs == 0
                ? SWIPE_DEFAULT_DURATION_MS
                : Math.max(SWIPE_MIN_DURATION_MS, Math.min(SWIPE_MAX_DURATION_MS, durationMs));
        int steps = Math.max(2, Math.min(60, effectiveDuration / 16));

        synchronized (inputLock) {
            long downTime = SystemClock.uptimeMillis();
            if (!injectTouchEvent(downTime, downTime, MotionEvent.ACTION_DOWN, x1, y1, targetDisplayId, "swipe DOWN")) {
                return false;
            }

            for (int i = 1; i <= steps; i++) {
                long targetTime = downTime + ((long) effectiveDuration * i) / steps;
                long waitMs = targetTime - SystemClock.uptimeMillis();
                if (waitMs > 0 && !sleepInterruptibly(waitMs)) {
                    setLastError("swipe interrupted during MOVE");
                    return false;
                }
                if (!isActiveDisplay(targetDisplayId)) {
                    setLastError("swipe aborted: virtual display #" + targetDisplayId + " was released");
                    return false;
                }
                float progress = (float) i / (float) steps;
                float fx = x1 + (x2 - x1) * progress;
                float fy = y1 + (y2 - y1) * progress;
                long now = Math.max(downTime, SystemClock.uptimeMillis());
                if (!injectTouchEvent(downTime, now, MotionEvent.ACTION_MOVE, fx, fy, targetDisplayId, "swipe MOVE")) {
                    return false;
                }
            }

            if (!isActiveDisplay(targetDisplayId)) {
                setLastError("swipe aborted before UP: virtual display #" + targetDisplayId + " was released");
                return false;
            }
            long upTime = Math.max(downTime, SystemClock.uptimeMillis());
            if (!injectTouchEvent(downTime, upTime, MotionEvent.ACTION_UP, x2, y2, targetDisplayId, "swipe UP")) {
                return false;
            }
        }

        setLastError("");
        return true;
    }

    @Override
    public boolean keyEvent(int keyCode) {
        int targetDisplayId;
        synchronized (lock) {
            if (virtualDisplay == null || displayId <= 0) {
                lastError = "keyEvent failed: virtual display is not active";
                return false;
            }
            targetDisplayId = displayId;
        }

        if (keyCode <= 0 || keyCode > KeyEvent.getMaxKeyCode()) {
            setLastError("keyEvent invalid keyCode: " + keyCode);
            return false;
        }

        synchronized (inputLock) {
            long downTime = SystemClock.uptimeMillis();
            KeyEvent down = new KeyEvent(
                    downTime, downTime,
                    KeyEvent.ACTION_DOWN,
                    keyCode,
                    0,
                    0,
                    KeyCharacterMap.VIRTUAL_KEYBOARD,
                    0,
                    KeyEvent.FLAG_FROM_SYSTEM,
                    InputDevice.SOURCE_KEYBOARD);
            if (!injectInputEvent(down, targetDisplayId, "keyEvent(" + keyCode + ") DOWN")) {
                return false;
            }
            if (!sleepInterruptibly(KEY_HOLD_MS)) {
                setLastError("keyEvent interrupted between DOWN and UP");
                return false;
            }
            if (!isActiveDisplay(targetDisplayId)) {
                setLastError("keyEvent aborted: virtual display #" + targetDisplayId + " was released");
                return false;
            }
            long upTime = Math.max(downTime, SystemClock.uptimeMillis());
            KeyEvent up = new KeyEvent(
                    downTime, upTime,
                    KeyEvent.ACTION_UP,
                    keyCode,
                    0,
                    0,
                    KeyCharacterMap.VIRTUAL_KEYBOARD,
                    0,
                    KeyEvent.FLAG_FROM_SYSTEM,
                    InputDevice.SOURCE_KEYBOARD);
            if (!injectInputEvent(up, targetDisplayId, "keyEvent(" + keyCode + ") UP")) {
                return false;
            }
        }

        setLastError("");
        return true;
    }

    // ---- Internal lifecycle & cleanup -------------------------------------

    private void releaseLocked() {
        VirtualDisplay vd = virtualDisplay;
        ImageReader reader = imageReader;
        HandlerThread ht = readerThread;

        virtualDisplay = null;
        imageReader = null;
        readerThread = null;
        displayId = -1;
        width = 0;
        height = 0;
        dpi = 0;
        activeFlags = 0;
        activeFlagsNames = "";
        createPath = "";
        imePolicyApplied = false;
        launchedPackage = "";
        launchedComponent = "";

        if (reader != null) {
            try {
                reader.setOnImageAvailableListener(null, null);
            } catch (Throwable ignored) {
            }
        }
        safeReleaseDisplay(vd);
        if (reader != null) {
            try {
                reader.close();
            } catch (Throwable ignored) {
            }
        }
        if (ht != null) {
            try {
                ht.quitSafely();
            } catch (Throwable ignored) {
            }
        }
        clearLatestFrameCache();
    }

    // ---- Frame capture & ImageReader conversion ---------------------------

    private void drainLatestFrameFromReader(ImageReader reader) {
        if (reader == null) return;
        synchronized (frameLock) {
            Image img = null;
            try {
                img = reader.acquireLatestImage();
                if (img == null) return;
                if (copyImageToLatestBitmapLocked(img)) {
                    totalFrames.incrementAndGet();
                    latestFrameSeq++;
                    cachedJpeg = null;
                    cachedJpegSeq = 0;
                }
            } catch (Throwable t) {
                // Reader may be closing concurrently during releaseVirtualDisplay/destroy.
                Log.d(TAG, "ImageReader acquire/copy skipped: " + rootMessage(t));
            } finally {
                if (img != null) {
                    try {
                        img.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
    }

    private boolean copyImageToLatestBitmapLocked(Image img) {
        int imgWidth = img.getWidth();
        int imgHeight = img.getHeight();
        if (imgWidth <= 0 || imgHeight <= 0) return false;

        Image.Plane[] planes = img.getPlanes();
        if (planes == null || planes.length == 0) return false;
        Image.Plane plane = planes[0];
        ByteBuffer src = plane.getBuffer();
        if (src == null) return false;

        int pixelStride = plane.getPixelStride();
        int rowStride = plane.getRowStride();
        if (pixelStride <= 0 || rowStride < imgWidth * pixelStride) return false;

        if (latestBitmap == null || latestBitmap.isRecycled()
                || latestBitmap.getWidth() != imgWidth || latestBitmap.getHeight() != imgHeight) {
            if (latestBitmap != null && !latestBitmap.isRecycled()) {
                latestBitmap.recycle();
            }
            latestBitmap = Bitmap.createBitmap(imgWidth, imgHeight, Bitmap.Config.ARGB_8888);
        }

        int tightRowBytes = imgWidth * 4;
        if (pixelStride == 4 && rowStride == tightRowBytes && src.capacity() >= tightRowBytes * imgHeight) {
            src.rewind();
            latestBitmap.copyPixelsFromBuffer(src);
            return true;
        }

        // Handle arbitrary rowStride padding (and short unpadded final row) without over-reading src.
        int needed = tightRowBytes * imgHeight;
        if (packedRowBytes == null || packedRowBytes.length != needed) {
            packedRowBytes = new byte[needed];
            packedRowBuffer = ByteBuffer.wrap(packedRowBytes);
        }

        int srcLimit = src.limit();
        for (int y = 0; y < imgHeight; y++) {
            int srcRowStart = y * rowStride;
            int dstRowStart = y * tightRowBytes;
            if (pixelStride == 4) {
                if (srcRowStart + tightRowBytes > srcLimit) {
                    return false;
                }
                src.position(srcRowStart);
                src.get(packedRowBytes, dstRowStart, tightRowBytes);
            } else {
                int lastPixelEnd = srcRowStart + (imgWidth - 1) * pixelStride + 4;
                if (lastPixelEnd > srcLimit) {
                    return false;
                }
                for (int x = 0; x < imgWidth; x++) {
                    int p = srcRowStart + x * pixelStride;
                    int d = dstRowStart + x * 4;
                    packedRowBytes[d] = src.get(p);
                    packedRowBytes[d + 1] = src.get(p + 1);
                    packedRowBytes[d + 2] = src.get(p + 2);
                    packedRowBytes[d + 3] = src.get(p + 3);
                }
            }
        }

        packedRowBuffer.rewind();
        latestBitmap.copyPixelsFromBuffer(packedRowBuffer);
        return true;
    }

    private static byte[] encodeBitmapToJpeg(Bitmap bmp) {
        int[] qualities = new int[] {
                JPEG_QUALITY_DEFAULT,
                JPEG_QUALITY_FALLBACK_1,
                JPEG_QUALITY_FALLBACK_2
        };
        byte[] lastBytes = null;
        for (int quality : qualities) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
            boolean ok = bmp.compress(Bitmap.CompressFormat.JPEG, quality, out);
            if (!ok) return null;
            lastBytes = out.toByteArray();
            if (lastBytes.length <= MAX_BINDER_JPEG_BYTES) {
                return lastBytes;
            }
        }
        return lastBytes;
    }

    private void clearLatestFrameCache() {
        synchronized (frameLock) {
            if (latestBitmap != null && !latestBitmap.isRecycled()) {
                latestBitmap.recycle();
            }
            latestBitmap = null;
            packedRowBytes = null;
            packedRowBuffer = null;
            cachedJpeg = null;
            latestFrameSeq = 0;
            cachedJpegSeq = 0;
        }
    }

    // ---- Input injection (strictly scoped to our virtual display) ---------

    private boolean injectTouchEvent(
            long downTime,
            long eventTime,
            int action,
            float x,
            float y,
            int targetDisplayId,
            String label) {
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[1];
        props[0] = new MotionEvent.PointerProperties();
        props[0].id = 0;
        props[0].toolType = MotionEvent.TOOL_TYPE_FINGER;

        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[1];
        coords[0] = new MotionEvent.PointerCoords();
        coords[0].x = x;
        coords[0].y = y;
        coords[0].pressure = (action == MotionEvent.ACTION_UP) ? 0.0f : 1.0f;
        coords[0].size = 1.0f;

        MotionEvent ev = MotionEvent.obtain(
                downTime,
                eventTime,
                action,
                1,
                props,
                coords,
                0,
                0,
                1.0f,
                1.0f,
                0,
                0,
                InputDevice.SOURCE_TOUCHSCREEN,
                0);
        try {
            return injectInputEvent(ev, targetDisplayId, label);
        } finally {
            ev.recycle();
        }
    }

    private boolean injectInputEvent(InputEvent event, int targetDisplayId, String actionLabel) {
        String displayErr = applyAndVerifyDisplayId(event, targetDisplayId);
        if (displayErr != null) {
            setLastError(actionLabel + ": " + displayErr);
            Log.w(TAG, actionLabel + ": " + displayErr);
            return false;
        }

        List<String> notes = new ArrayList<>();
        Object[] services = new Object[] {
                getInputManagerService(),
                getInputManagerGlobal(),
                getInputManagerLegacy()
        };
        String[] serviceNames = new String[] {
                "IInputManager",
                "InputManagerGlobal",
                "InputManager"
        };

        for (int i = 0; i < services.length; i++) {
            Object svc = services[i];
            if (svc == null) {
                notes.add(serviceNames[i] + "=null");
                continue;
            }
            try {
                Method inject = findInjectInputEventMethod(svc.getClass());
                if (inject == null) {
                    notes.add(serviceNames[i] + ": injectInputEvent(InputEvent,int) not found");
                    continue;
                }
                Object res = inject.invoke(svc, event, INJECT_INPUT_EVENT_MODE_ASYNC);
                if (res instanceof Boolean && (Boolean) res) {
                    return true;
                }
                notes.add(serviceNames[i] + " returned " + res);
            } catch (Throwable t) {
                notes.add(serviceNames[i] + ": " + rootMessage(t));
            }
        }

        String err = actionLabel + " failed: " + joinNotes(notes);
        setLastError(err);
        Log.w(TAG, err);
        return false;
    }

    private static String applyAndVerifyDisplayId(InputEvent event, int targetDisplayId) {
        if (targetDisplayId <= 0) {
            return "refusing to inject to non-virtual displayId=" + targetDisplayId;
        }
        try {
            Method setDisplayId = findDisplayIdSetter(event.getClass());
            if (setDisplayId == null) {
                return "InputEvent.setDisplayId(int) not found";
            }
            setDisplayId.invoke(event, targetDisplayId);

            Method getDisplayId = findDisplayIdGetter(event.getClass());
            if (getDisplayId != null) {
                Object actual = getDisplayId.invoke(event);
                if (actual instanceof Integer && ((Integer) actual) != targetDisplayId) {
                    return "displayId mismatch after setDisplayId (expected="
                            + targetDisplayId + ", actual=" + actual + ")";
                }
            }
            return null;
        } catch (Throwable t) {
            return "setDisplayId(" + targetDisplayId + ") failed: " + rootMessage(t);
        }
    }

    private static Method findDisplayIdSetter(Class<?> cls) {
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            try {
                Method m = cur.getDeclaredMethod("setDisplayId", int.class);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
                cur = cur.getSuperclass();
            }
        }
        try {
            Method m = InputEvent.class.getMethod("setDisplayId", int.class);
            m.setAccessible(true);
            return m;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Method findDisplayIdGetter(Class<?> cls) {
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            try {
                Method m = cur.getDeclaredMethod("getDisplayId");
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
                cur = cur.getSuperclass();
            }
        }
        try {
            Method m = InputEvent.class.getMethod("getDisplayId");
            m.setAccessible(true);
            return m;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Method findInjectInputEventMethod(Class<?> cls) {
        try {
            Method m = cls.getMethod("injectInputEvent", InputEvent.class, int.class);
            m.setAccessible(true);
            return m;
        } catch (NoSuchMethodException ignored) {
        }
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            for (Method m : cur.getDeclaredMethods()) {
                if (!"injectInputEvent".equals(m.getName())) continue;
                Class<?>[] p = m.getParameterTypes();
                if (p.length == 2 && p[0] == InputEvent.class && p[1] == int.class) {
                    m.setAccessible(true);
                    return m;
                }
            }
            cur = cur.getSuperclass();
        }
        return null;
    }

    private static Object getInputManagerService() {
        return getBinderInterface("input", "android.hardware.input.IInputManager$Stub");
    }

    private static Object getInputManagerGlobal() {
        try {
            Class<?> cls = Class.forName("android.hardware.input.InputManagerGlobal");
            Method m = cls.getDeclaredMethod("getInstance");
            m.setAccessible(true);
            return m.invoke(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object getInputManagerLegacy() {
        try {
            Class<?> cls = Class.forName("android.hardware.input.InputManager");
            Method m = cls.getDeclaredMethod("getInstance");
            m.setAccessible(true);
            return m.invoke(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private boolean isActiveDisplay(int expectedDisplayId) {
        synchronized (lock) {
            return virtualDisplay != null && displayId > 0 && displayId == expectedDisplayId;
        }
    }

    private void setLastError(String err) {
        synchronized (lock) {
            lastError = err == null ? "" : err;
        }
    }

    private void clearCaptureLastErrorIfMatching() {
        synchronized (lock) {
            if (lastError != null && (lastError.startsWith("captureFrame")
                    || lastError.startsWith("no frame available"))) {
                lastError = "";
            }
        }
    }

    private static boolean sleepInterruptibly(long ms) {
        if (ms <= 0) return true;
        try {
            Thread.sleep(ms);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static void safeReleaseDisplay(VirtualDisplay vd) {
        if (vd == null) return;
        try {
            vd.release();
        } catch (Throwable t) {
            Log.w(TAG, "VirtualDisplay.release() threw: " + rootMessage(t));
        }
    }

    // ---- Virtual display creation paths -----------------------------------

    private static final class FlagTier {
        final String label;
        final int flags;
        final String names;

        FlagTier(String label, int flags, String names) {
            this.label = label;
            this.flags = flags;
            this.names = names;
        }
    }

    private static final class CreateResult {
        final VirtualDisplay virtualDisplay;
        final String path;
        final String error;
        final boolean securityException;

        static CreateResult ok(VirtualDisplay vd, String path) {
            return new CreateResult(vd, path, "", false);
        }

        static CreateResult fail(String error, boolean sec) {
            return new CreateResult(null, "", error, sec);
        }

        private CreateResult(VirtualDisplay vd, String path, String error, boolean sec) {
            this.virtualDisplay = vd;
            this.path = path;
            this.error = error;
            this.securityException = sec;
        }
    }

    private static List<FlagTier> buildFlagTiers() {
        int flagPublic = resolveDisplayFlag("VIRTUAL_DISPLAY_FLAG_PUBLIC", FALLBACK_FLAG_PUBLIC);
        int flagOwnContent = resolveDisplayFlag("VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY", FALLBACK_FLAG_OWN_CONTENT_ONLY);
        int flagTouch = resolveDisplayFlag("VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH", FALLBACK_FLAG_SUPPORTS_TOUCH);
        int flagRotates = resolveDisplayFlag("VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT", FALLBACK_FLAG_ROTATES_WITH_CONTENT);
        int flagDestroy = resolveDisplayFlag("VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL", FALLBACK_FLAG_DESTROY_CONTENT_ON_REMOVAL);
        int flagTrusted = resolveDisplayFlag("VIRTUAL_DISPLAY_FLAG_TRUSTED", FALLBACK_FLAG_TRUSTED);
        int flagOwnGroup = resolveDisplayFlag("VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP", FALLBACK_FLAG_OWN_DISPLAY_GROUP);
        int flagAlwaysUnlocked = resolveDisplayFlag("VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED", FALLBACK_FLAG_ALWAYS_UNLOCKED);
        // Android 14/15/16 optional isolation flags: only enable if present on this device's DisplayManager.
        int flagOwnFocus = resolveDisplayFlag("VIRTUAL_DISPLAY_FLAG_OWN_FOCUS", 0);
        int flagNoStealFocus = resolveDisplayFlag("VIRTUAL_DISPLAY_FLAG_STEAL_TOP_FOCUS_DISABLED", 0);

        List<FlagTier> tiers = new ArrayList<>(3);

        // Tier 1: Full trusted isolated display (preferred on Android 14-16).
        int t1 = flagPublic | flagOwnContent | flagTouch | flagRotates | flagDestroy
                | flagTrusted | flagOwnGroup | flagAlwaysUnlocked | flagOwnFocus | flagNoStealFocus;
        StringBuilder t1Names = new StringBuilder(
                "PUBLIC|OWN_CONTENT_ONLY|SUPPORTS_TOUCH|ROTATES_WITH_CONTENT|DESTROY_CONTENT_ON_REMOVAL|TRUSTED|OWN_DISPLAY_GROUP|ALWAYS_UNLOCKED");
        if (flagOwnFocus != 0) t1Names.append("|OWN_FOCUS");
        if (flagNoStealFocus != 0) t1Names.append("|STEAL_TOP_FOCUS_DISABLED");
        tiers.add(new FlagTier("tier1-full", t1, t1Names.toString()));

        // Tier 2: Drop ALWAYS_UNLOCKED / OWN_FOCUS / STEAL_TOP_FOCUS_DISABLED (in case ROM restricts them for shell).
        int t2 = flagPublic | flagOwnContent | flagTouch | flagRotates | flagDestroy
                | flagTrusted | flagOwnGroup;
        if (t2 != t1) {
            tiers.add(new FlagTier("tier2-trusted-group", t2,
                    "PUBLIC|OWN_CONTENT_ONLY|SUPPORTS_TOUCH|ROTATES_WITH_CONTENT|DESTROY_CONTENT_ON_REMOVAL|TRUSTED|OWN_DISPLAY_GROUP"));
        }

        // Tier 3: Minimal trusted display (keeps TRUSTED + OWN_CONTENT_ONLY + DESTROY_CONTENT_ON_REMOVAL).
        int t3 = flagPublic | flagOwnContent | flagTouch | flagDestroy | flagTrusted;
        tiers.add(new FlagTier("tier3-trusted-min", t3,
                "PUBLIC|OWN_CONTENT_ONLY|SUPPORTS_TOUCH|DESTROY_CONTENT_ON_REMOVAL|TRUSTED"));

        return tiers;
    }

    private static int resolveDisplayFlag(String fieldName, int fallback) {
        try {
            Field f = DisplayManager.class.getDeclaredField(fieldName);
            f.setAccessible(true);
            return f.getInt(null);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private CreateResult tryCreateWithFlags(
            Context shellCtx, int w, int h, int d, Surface surface, int flags) {
        List<String> notes = new ArrayList<>();

        // Path A: Construct DisplayManager(shellCtx) directly so mContext is guaranteed to carry
        // com.android.shell package attribution (avoids AppOps uid=2000 vs "android" mismatch).
        try {
            Constructor<DisplayManager> ctor = DisplayManager.class.getDeclaredConstructor(Context.class);
            ctor.setAccessible(true);
            DisplayManager dm = ctor.newInstance(shellCtx);
            VirtualDisplay vd = createViaDisplayManager(dm, w, h, d, surface, flags);
            if (vd != null) {
                return CreateResult.ok(vd, "DisplayManager(shellContext)");
            }
            notes.add("DisplayManager(shellContext) returned null");
        } catch (Throwable t) {
            if (isSecurityException(t)) {
                return CreateResult.fail("DisplayManager(shellContext): " + rootMessage(t), true);
            }
            notes.add("DisplayManager(shellContext): " + rootMessage(t));
        }

        // Path B: shellCtx.getSystemService(DisplayManager.class).
        try {
            DisplayManager dm = (DisplayManager) shellCtx.getSystemService(Context.DISPLAY_SERVICE);
            if (dm != null) {
                VirtualDisplay vd = createViaDisplayManager(dm, w, h, d, surface, flags);
                if (vd != null) {
                    return CreateResult.ok(vd, "shellContext.getSystemService(DisplayManager)");
                }
                notes.add("getSystemService(DisplayManager) returned null");
            } else {
                notes.add("getSystemService(DisplayManager) unavailable");
            }
        } catch (Throwable t) {
            if (isSecurityException(t)) {
                return CreateResult.fail("getSystemService(DisplayManager): " + rootMessage(t), true);
            }
            notes.add("getSystemService(DisplayManager): " + rootMessage(t));
        }

        // Path C: DisplayManagerGlobal.getInstance().createVirtualDisplay(...) reflection fallback.
        try {
            VirtualDisplay vd = createViaDisplayManagerGlobal(shellCtx, w, h, d, surface, flags);
            if (vd != null) {
                return CreateResult.ok(vd, "DisplayManagerGlobal.createVirtualDisplay");
            }
            notes.add("DisplayManagerGlobal returned null");
        } catch (Throwable t) {
            return CreateResult.fail("DisplayManagerGlobal: " + rootMessage(t), isSecurityException(t));
        }

        return CreateResult.fail(joinNotes(notes), false);
    }

    private static VirtualDisplay createViaDisplayManager(
            DisplayManager dm, int w, int h, int d, Surface surface, int flags) {
        if (Build.VERSION.SDK_INT >= 34) {
            VirtualDisplayConfig config = new VirtualDisplayConfig.Builder(VD_NAME, w, h, d)
                    .setSurface(surface)
                    .setFlags(flags)
                    .build();
            return dm.createVirtualDisplay(config);
        }
        return dm.createVirtualDisplay(VD_NAME, w, h, d, surface, flags);
    }

    private static VirtualDisplay createViaDisplayManagerGlobal(
            Context shellCtx, int w, int h, int d, Surface surface, int flags) throws Exception {
        Class<?> dmgClass = Class.forName("android.hardware.display.DisplayManagerGlobal");
        Method getInstance = dmgClass.getDeclaredMethod("getInstance");
        getInstance.setAccessible(true);
        Object dmg = getInstance.invoke(null);
        if (dmg == null) throw new IllegalStateException("DisplayManagerGlobal.getInstance() returned null");

        Object config = null;
        if (Build.VERSION.SDK_INT >= 30) {
            config = new VirtualDisplayConfig.Builder(VD_NAME, w, h, d)
                    .setSurface(surface)
                    .setFlags(flags)
                    .build();
        }

        // Prefer overloads taking VirtualDisplayConfig.
        if (config != null) {
            for (Method m : dmgClass.getDeclaredMethods()) {
                if (!"createVirtualDisplay".equals(m.getName())) continue;
                Class<?>[] params = m.getParameterTypes();
                boolean hasConfig = false;
                for (Class<?> p : params) {
                    if (p.getName().equals("android.hardware.display.VirtualDisplayConfig")) {
                        hasConfig = true;
                        break;
                    }
                }
                if (!hasConfig) continue;
                Object[] args = new Object[params.length];
                boolean supported = true;
                for (int i = 0; i < params.length; i++) {
                    Class<?> p = params[i];
                    if (Context.class.isAssignableFrom(p)) {
                        args[i] = shellCtx;
                    } else if (p.getName().equals("android.hardware.display.VirtualDisplayConfig")) {
                        args[i] = config;
                    } else if (p == String.class) {
                        args[i] = shellCtx.getPackageName();
                    } else if (!p.isPrimitive()) {
                        args[i] = null; // MediaProjection, Callback, Executor, Handler, IVirtualDisplayCallback
                    } else {
                        supported = false;
                        break;
                    }
                }
                if (supported) {
                    m.setAccessible(true);
                    Object res = m.invoke(dmg, args);
                    if (res instanceof VirtualDisplay) {
                        return (VirtualDisplay) res;
                    }
                }
            }
        }
        throw new NoSuchMethodException("No compatible DisplayManagerGlobal.createVirtualDisplay overload found");
    }

    private static boolean applyImePolicyHideBestEffort(int targetDisplayId) {
        try {
            int hidePolicy = DISPLAY_IME_POLICY_HIDE_FALLBACK;
            try {
                Class<?> wmClass = Class.forName("android.view.WindowManager");
                Field f = wmClass.getDeclaredField("DISPLAY_IME_POLICY_HIDE");
                f.setAccessible(true);
                hidePolicy = f.getInt(null);
            } catch (Throwable ignored) {
            }

            Object wm = getWindowManagerService();
            if (wm == null) return false;
            Method setPolicy = wm.getClass().getMethod("setDisplayImePolicy", int.class, int.class);
            setPolicy.setAccessible(true);
            setPolicy.invoke(wm, targetDisplayId, hidePolicy);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "setDisplayImePolicy(HIDE) skipped: " + rootMessage(t));
            return false;
        }
    }

    // ---- Activity launch & launcher resolution ----------------------------

    private static ComponentName resolveLauncherComponent(Context shellCtx, String packageName) {
        PackageManager pm = shellCtx.getPackageManager();
        if (pm != null) {
            try {
                Intent launch = pm.getLaunchIntentForPackage(packageName);
                if (launch != null && launch.getComponent() != null) {
                    return launch.getComponent();
                }
            } catch (Throwable t) {
                Log.w(TAG, "getLaunchIntentForPackage failed for " + packageName + ": " + rootMessage(t));
            }

            try {
                Intent query = new Intent(Intent.ACTION_MAIN);
                query.addCategory(Intent.CATEGORY_LAUNCHER);
                query.setPackage(packageName);
                List<ResolveInfo> list = pm.queryIntentActivities(query, 0);
                ComponentName comp = firstComponent(list);
                if (comp != null) return comp;
            } catch (Throwable t) {
                Log.w(TAG, "PackageManager.queryIntentActivities failed for " + packageName + ": " + rootMessage(t));
            }
        }

        // Fallback via IPackageManager for shell uid in case local Context PackageManager is restricted.
        try {
            Object ipm = getPackageManagerService();
            if (ipm == null) return null;
            Intent query = new Intent(Intent.ACTION_MAIN);
            query.addCategory(Intent.CATEGORY_LAUNCHER);
            query.setPackage(packageName);
            Object slice = null;
            for (Method m : ipm.getClass().getMethods()) {
                if (!"queryIntentActivities".equals(m.getName())) continue;
                Class<?>[] p = m.getParameterTypes();
                if (p.length == 4 && p[0] == Intent.class && p[1] == String.class
                        && (p[2] == long.class || p[2] == int.class) && p[3] == int.class) {
                    m.setAccessible(true);
                    Object flagsArg = (p[2] == long.class) ? Long.valueOf(0L) : Integer.valueOf(0);
                    slice = m.invoke(ipm, query, null, flagsArg, USER_ID_PRIMARY);
                    break;
                }
            }
            if (slice != null) {
                Method getList = slice.getClass().getMethod("getList");
                Object rawList = getList.invoke(slice);
                if (rawList instanceof List<?>) {
                    return firstComponent((List<?>) rawList);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "IPackageManager.queryIntentActivities failed for " + packageName + ": " + rootMessage(t));
        }
        return null;
    }

    private static ComponentName firstComponent(List<?> infos) {
        if (infos == null) return null;
        for (Object item : infos) {
            if (item instanceof ResolveInfo) {
                ActivityInfo ai = ((ResolveInfo) item).activityInfo;
                if (ai != null && ai.packageName != null && ai.name != null) {
                    return new ComponentName(ai.packageName, ai.name);
                }
            }
        }
        return null;
    }

    /**
     * Invokes startActivityAsUser on IActivityTaskManager or IActivityManager.
     * Returns null on success, or an error description on failure.
     */
    private static String tryStartViaBinderService(
            String serviceLabel, Object service, String callingPkg, Intent intent, Bundle options) {
        if (service == null) return serviceLabel + " unavailable";

        Method best = null;
        for (Method m : service.getClass().getMethods()) {
            if (!"startActivityAsUser".equals(m.getName())) continue;
            Class<?>[] p = m.getParameterTypes();
            if (p.length >= 10 && p[p.length - 1] == int.class && containsType(p, Intent.class)
                    && containsType(p, Bundle.class)) {
                best = m;
                // Prefer the Android 11-16 overload with callingFeatureId (12 params).
                if (p.length == 12) break;
            }
        }
        if (best == null) return "startActivityAsUser method not found";

        try {
            Class<?>[] params = best.getParameterTypes();
            Object[] args = new Object[params.length];
            int intentIdx = -1;
            for (int i = 0; i < params.length; i++) {
                if (params[i] == Intent.class) {
                    intentIdx = i;
                    break;
                }
            }
            for (int i = 0; i < params.length; i++) {
                Class<?> p = params[i];
                if (p == Intent.class) {
                    args[i] = intent;
                } else if (p == Bundle.class) {
                    args[i] = options;
                } else if (i == params.length - 1 && p == int.class) {
                    args[i] = USER_ID_PRIMARY;
                } else if (p == String.class) {
                    // Parameter 1 (before Intent) is callingPackage; callingFeatureId/resolvedType/resultWho stay null.
                    args[i] = (i == 1 && i < intentIdx) ? callingPkg : null;
                } else if (p == int.class) {
                    args[i] = 0;
                } else if (p == boolean.class) {
                    args[i] = Boolean.FALSE;
                } else {
                    args[i] = null;
                }
            }
            best.setAccessible(true);
            Object ret = best.invoke(service, args);
            if (ret instanceof Integer) {
                int rc = (Integer) ret;
                if (rc >= 0) return null; // START_SUCCESS (0), START_TASK_TO_FRONT (2), START_DELIVERED_TO_TOP (3), etc.
                return "startActivityAsUser returned rc=" + rc;
            }
            return null;
        } catch (Throwable t) {
            return rootMessage(t);
        }
    }

    // ---- Top activity inspection on virtual display -----------------------

    private static final class TopActivityInfo {
        static final TopActivityInfo EMPTY = new TopActivityInfo("", "", "");
        final String packageName;
        final String componentShort;
        final String source;

        TopActivityInfo(String packageName, String componentShort, String source) {
            this.packageName = packageName == null ? "" : packageName;
            this.componentShort = componentShort == null ? "" : componentShort;
            this.source = source == null ? "" : source;
        }
    }

    private static TopActivityInfo queryTopActivityOnDisplay(int targetDisplayId) {
        Object atm = getActivityTaskManagerService();
        if (atm != null) {
            // Path 1: IActivityTaskManager.getAllRootTaskInfosOnDisplay(int displayId)
            try {
                Method m = atm.getClass().getMethod("getAllRootTaskInfosOnDisplay", int.class);
                m.setAccessible(true);
                Object listObj = m.invoke(atm, targetDisplayId);
                TopActivityInfo found = extractTopFromTaskList(
                        listObj, -1, "IActivityTaskManager.getAllRootTaskInfosOnDisplay");
                if (!found.packageName.isEmpty()) return found;
            } catch (Throwable ignored) {
            }

            // Path 2: IActivityTaskManager.getAllRootTaskInfos() filtered by displayId
            try {
                Method m = atm.getClass().getMethod("getAllRootTaskInfos");
                m.setAccessible(true);
                Object listObj = m.invoke(atm);
                TopActivityInfo found = extractTopFromTaskList(
                        listObj, targetDisplayId, "IActivityTaskManager.getAllRootTaskInfos");
                if (!found.packageName.isEmpty()) return found;
            } catch (Throwable ignored) {
            }

            // Path 3: IActivityTaskManager.getTasks(...)
            TopActivityInfo fromAtmTasks = queryViaGetTasks(atm, targetDisplayId, "IActivityTaskManager.getTasks");
            if (!fromAtmTasks.packageName.isEmpty()) return fromAtmTasks;
        }

        // Path 4: IActivityManager.getTasks(...)
        Object am = getActivityManagerService();
        if (am != null) {
            TopActivityInfo fromAmTasks = queryViaGetTasks(am, targetDisplayId, "IActivityManager.getTasks");
            if (!fromAmTasks.packageName.isEmpty()) return fromAmTasks;
        }

        return TopActivityInfo.EMPTY;
    }

    private static TopActivityInfo queryViaGetTasks(Object service, int targetDisplayId, String source) {
        // Try 4-arg (int maxNum, boolean filterOnlyVisibleRecents, boolean keepIntentExtra, int displayId) first.
        try {
            Method m4 = service.getClass().getMethod(
                    "getTasks", int.class, boolean.class, boolean.class, int.class);
            m4.setAccessible(true);
            Object listObj = m4.invoke(service, 20, false, false, targetDisplayId);
            TopActivityInfo found = extractTopFromTaskList(listObj, targetDisplayId, source + "(4)");
            if (!found.packageName.isEmpty()) return found;
        } catch (Throwable ignored) {
        }

        // Try 3-arg (int maxNum, boolean filterOnlyVisibleRecents, boolean keepIntentExtra).
        try {
            Method m3 = service.getClass().getMethod(
                    "getTasks", int.class, boolean.class, boolean.class);
            m3.setAccessible(true);
            Object listObj = m3.invoke(service, 20, false, false);
            TopActivityInfo found = extractTopFromTaskList(listObj, targetDisplayId, source + "(3)");
            if (!found.packageName.isEmpty()) return found;
        } catch (Throwable ignored) {
        }

        // Try 1-arg (int maxNum).
        try {
            Method m1 = service.getClass().getMethod("getTasks", int.class);
            m1.setAccessible(true);
            Object listObj = m1.invoke(service, 20);
            TopActivityInfo found = extractTopFromTaskList(listObj, targetDisplayId, source + "(1)");
            if (!found.packageName.isEmpty()) return found;
        } catch (Throwable ignored) {
        }

        return TopActivityInfo.EMPTY;
    }

    private static TopActivityInfo extractTopFromTaskList(
            Object listObj, int filterDisplayId, String source) {
        if (!(listObj instanceof List<?>)) return TopActivityInfo.EMPTY;
        List<?> list = (List<?>) listObj;
        ComponentName fallbackComp = null;

        for (Object item : list) {
            if (item == null) continue;
            if (filterDisplayId >= 0) {
                Integer itemDisplayId = readIntField(item, "displayId");
                if (itemDisplayId == null || itemDisplayId != filterDisplayId) continue;
            }
            ComponentName top = readComponentField(item, "topActivity");
            if (top == null) {
                top = readComponentField(item, "baseActivity");
            }
            if (top == null) continue;

            Boolean visible = readBooleanField(item, "visible");
            if (visible == null) visible = readBooleanField(item, "isVisible");
            if (visible == null || visible) {
                return new TopActivityInfo(top.getPackageName(), top.flattenToShortString(), source);
            }
            if (fallbackComp == null) {
                fallbackComp = top;
            }
        }

        if (fallbackComp != null) {
            return new TopActivityInfo(
                    fallbackComp.getPackageName(), fallbackComp.flattenToShortString(), source);
        }
        return TopActivityInfo.EMPTY;
    }

    // ---- Shell Context & System Service helpers ---------------------------

    private Context resolveShellContextLocked() {
        if (cachedShellContext != null) return cachedShellContext;

        Context base = injectedContext;
        if (base == null) {
            base = obtainSystemContextViaActivityThread();
        }
        if (base == null) return null;

        String desiredPkg = callingPackageName();
        if (desiredPkg.equals(base.getPackageName())) {
            cachedShellContext = base;
            return cachedShellContext;
        }

        try {
            Context pkgCtx = base.createPackageContext(desiredPkg, Context.CONTEXT_IGNORE_SECURITY);
            if (pkgCtx != null && desiredPkg.equals(pkgCtx.getPackageName())) {
                cachedShellContext = pkgCtx;
                return cachedShellContext;
            }
        } catch (Throwable t) {
            Log.w(TAG, "createPackageContext(" + desiredPkg + ") failed, using wrapper: " + rootMessage(t));
        }

        cachedShellContext = new ShellContextWrapper(base, desiredPkg);
        return cachedShellContext;
    }

    private static String callingPackageName() {
        return Process.myUid() == Process.SHELL_UID ? SHELL_PACKAGE : "android";
    }

    private static Context obtainSystemContextViaActivityThread() {
        try {
            Class<?> atClass = Class.forName("android.app.ActivityThread");
            Method current = atClass.getDeclaredMethod("currentActivityThread");
            current.setAccessible(true);
            Object thread = current.invoke(null);
            if (thread == null) {
                Method sysMain = atClass.getDeclaredMethod("systemMain");
                sysMain.setAccessible(true);
                thread = sysMain.invoke(null);
            }
            if (thread != null) {
                Method getSysCtx = atClass.getDeclaredMethod("getSystemContext");
                getSysCtx.setAccessible(true);
                Object ctx = getSysCtx.invoke(thread);
                if (ctx instanceof Context) return (Context) ctx;
            }
        } catch (Throwable t) {
            Log.w(TAG, "ActivityThread.getSystemContext failed: " + rootMessage(t));
        }
        return null;
    }

    private static final class ShellContextWrapper extends ContextWrapper {
        private final String pkgName;

        ShellContextWrapper(Context base, String pkgName) {
            super(base);
            this.pkgName = pkgName;
        }

        @Override
        public String getPackageName() {
            return pkgName;
        }

        @Override
        public String getOpPackageName() {
            return pkgName;
        }

        @Override
        public String getAttributionTag() {
            return null;
        }

        @Override
        public Context getApplicationContext() {
            return this;
        }
    }

    private static Object getActivityTaskManagerService() {
        try {
            Class<?> cls = Class.forName("android.app.ActivityTaskManager");
            Method m = cls.getDeclaredMethod("getService");
            m.setAccessible(true);
            Object svc = m.invoke(null);
            if (svc != null) return svc;
        } catch (Throwable ignored) {
        }
        return getBinderInterface("activity_task", "android.app.IActivityTaskManager$Stub");
    }

    private static Object getActivityManagerService() {
        try {
            Class<?> cls = Class.forName("android.app.ActivityManager");
            Method m = cls.getDeclaredMethod("getService");
            m.setAccessible(true);
            Object svc = m.invoke(null);
            if (svc != null) return svc;
        } catch (Throwable ignored) {
        }
        return getBinderInterface("activity", "android.app.IActivityManager$Stub");
    }

    private static Object getWindowManagerService() {
        try {
            Class<?> cls = Class.forName("android.view.WindowManagerGlobal");
            Method m = cls.getDeclaredMethod("getWindowManagerService");
            m.setAccessible(true);
            Object svc = m.invoke(null);
            if (svc != null) return svc;
        } catch (Throwable ignored) {
        }
        return getBinderInterface("window", "android.view.IWindowManager$Stub");
    }

    private static Object getPackageManagerService() {
        try {
            Class<?> cls = Class.forName("android.app.AppGlobals");
            Method m = cls.getDeclaredMethod("getPackageManager");
            m.setAccessible(true);
            Object svc = m.invoke(null);
            if (svc != null) return svc;
        } catch (Throwable ignored) {
        }
        return getBinderInterface("package", "android.content.pm.IPackageManager$Stub");
    }

    private static Object getBinderInterface(String serviceName, String stubClassName) {
        try {
            Class<?> smClass = Class.forName("android.os.ServiceManager");
            Method getService = smClass.getDeclaredMethod("getService", String.class);
            getService.setAccessible(true);
            IBinder binder = (IBinder) getService.invoke(null, serviceName);
            if (binder == null) return null;
            Class<?> stubClass = Class.forName(stubClassName);
            Method asInterface = stubClass.getDeclaredMethod("asInterface", IBinder.class);
            asInterface.setAccessible(true);
            return asInterface.invoke(null, binder);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void exemptHiddenApisBestEffort() {
        try {
            Class<?> vmRuntimeClass = Class.forName("dalvik.system.VMRuntime");
            Method getRuntime = vmRuntimeClass.getDeclaredMethod("getRuntime");
            getRuntime.setAccessible(true);
            Object runtime = getRuntime.invoke(null);
            Method setExemptions = vmRuntimeClass.getDeclaredMethod("setHiddenApiExemptions", String[].class);
            setExemptions.setAccessible(true);
            setExemptions.invoke(runtime, (Object) new String[]{"L"});
        } catch (Throwable ignored) {
            // Expected to be a no-op or restricted on some runtimes; shell app_process usually allows it.
        }
    }

    // ---- Reflection & utility helpers -------------------------------------

    public static boolean isValidPackageName(String packageName) {
        if (packageName == null || packageName.length() < 3 || packageName.length() > 128) {
            return false;
        }
        return PACKAGE_NAME_PATTERN.matcher(packageName).matches();
    }

    private static boolean containsType(Class<?>[] types, Class<?> target) {
        for (Class<?> t : types) {
            if (t == target) return true;
        }
        return false;
    }

    private static Field findField(Class<?> cls, String name) {
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            try {
                Field f = cur.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
                cur = cur.getSuperclass();
            }
        }
        return null;
    }

    private static ComponentName readComponentField(Object obj, String fieldName) {
        try {
            Field f = findField(obj.getClass(), fieldName);
            if (f == null) return null;
            Object v = f.get(obj);
            return v instanceof ComponentName ? (ComponentName) v : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Integer readIntField(Object obj, String fieldName) {
        try {
            Field f = findField(obj.getClass(), fieldName);
            if (f == null) return null;
            Object v = f.get(obj);
            return v instanceof Integer ? (Integer) v : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Boolean readBooleanField(Object obj, String fieldName) {
        try {
            Field f = findField(obj.getClass(), fieldName);
            if (f == null) return null;
            Object v = f.get(obj);
            return v instanceof Boolean ? (Boolean) v : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean isSecurityException(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            if (cur instanceof SecurityException) return true;
            cur = cur.getCause();
        }
        return false;
    }

    private static String rootMessage(Throwable t) {
        if (t == null) return "unknown error";
        Throwable cur = t;
        while (cur instanceof InvocationTargetException && cur.getCause() != null) {
            cur = cur.getCause();
        }
        String msg = cur.getMessage();
        return (msg == null || msg.isEmpty()) ? cur.getClass().getSimpleName()
                : (cur.getClass().getSimpleName() + ": " + msg);
    }

    private static String joinNotes(List<String> notes) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < notes.size(); i++) {
            if (i > 0) sb.append("; ");
            sb.append(notes.get(i));
        }
        return sb.toString();
    }

    private static String sanitizeForJson(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "'").replace("\n", " ");
    }
}
