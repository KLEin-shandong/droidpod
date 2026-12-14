package me.hyunseob.droidpod.vd;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Log;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import me.hyunseob.droidpod.BridgeService;
import me.hyunseob.droidpod.VdPolicy;
import org.json.JSONObject;
import rikka.shizuku.Shizuku;

/**
 * Coordinates Shizuku availability checks, permission requests, and binding to
 * {@link VdUserService}. All Shizuku calls are isolated and exception-safe so
 * missing or unauthorized Shizuku never crashes the app or impacts real-screen features.
 */
public final class ShizukuBridge {
    private static final String TAG = "DroidPodShizuku";
    private static final int REQUEST_CODE_PERMISSION = 1101;
    private static final String USER_SERVICE_PROCESS_SUFFIX = "vd_service";
    private static final int TOP_POLL_ATTEMPTS = 6;
    private static final long TOP_POLL_INTERVAL_MS = 250L;

    /** Calculator package probe order: AOSP standard first, Honor MagicOS second, Google fallback. */
    public static final String[] CALCULATOR_CANDIDATES = new String[] {
            "com.android.calculator2",
            "com.hihonor.calculator",
            "com.google.android.calculator"
    };

    public enum Status {
        NOT_RUNNING,
        UNSUPPORTED_VERSION,
        UNAUTHORIZED,
        BINDING,
        BOUND,
        ERROR
    }

    public static final class State {
        public final Status status;
        public final int uid;
        public final String detail;

        public State(Status status, int uid, String detail) {
            this.status = status;
            this.uid = uid;
            this.detail = detail == null ? "" : detail;
        }

        public boolean isBound() {
            return status == Status.BOUND && uid >= 0;
        }

        public boolean canRequestPermission() {
            return status == Status.UNAUTHORIZED;
        }

        public boolean canRetry() {
            return status == Status.ERROR;
        }
    }

    public interface Listener {
        void onShizukuStateChanged(State state);
    }

    public static final class VdState {
        public final boolean busy;
        public final boolean active;
        public final int displayId;
        public final int width;
        public final int height;
        public final int dpi;
        public final String topPackage;
        public final String topActivity;
        public final String launchedPackage;
        public final String flagsHex;
        public final String error;
        public final String rawStatusJson;
        public final boolean hasFrame;
        public final long frames;

        public VdState(
                boolean busy,
                boolean active,
                int displayId,
                int width,
                int height,
                int dpi,
                String topPackage,
                String topActivity,
                String launchedPackage,
                String flagsHex,
                String error,
                String rawStatusJson) {
            this(busy, active, displayId, width, height, dpi, topPackage, topActivity,
                    launchedPackage, flagsHex, error, rawStatusJson, false, 0L);
        }

        public VdState(
                boolean busy,
                boolean active,
                int displayId,
                int width,
                int height,
                int dpi,
                String topPackage,
                String topActivity,
                String launchedPackage,
                String flagsHex,
                String error,
                String rawStatusJson,
                boolean hasFrame,
                long frames) {
            this.busy = busy;
            this.active = active;
            this.displayId = displayId;
            this.width = width;
            this.height = height;
            this.dpi = dpi;
            this.topPackage = topPackage == null ? "" : topPackage;
            this.topActivity = topActivity == null ? "" : topActivity;
            this.launchedPackage = launchedPackage == null ? "" : launchedPackage;
            this.flagsHex = flagsHex == null ? "" : flagsHex;
            this.error = error == null ? "" : error;
            this.rawStatusJson = rawStatusJson == null ? "" : rawStatusJson;
            this.hasFrame = hasFrame;
            this.frames = Math.max(0L, frames);
        }

        public static VdState inactive() {
            return new VdState(false, false, -1, 0, 0, 0, "", "", "", "", "", "", false, 0L);
        }

        public VdState withBusy(boolean nextBusy) {
            return new VdState(nextBusy, active, displayId, width, height, dpi,
                    topPackage, topActivity, launchedPackage, flagsHex, nextBusy ? "" : error,
                    rawStatusJson, hasFrame, frames);
        }

        public VdState withError(String nextError) {
            return new VdState(false, active, displayId, width, height, dpi,
                    topPackage, topActivity, launchedPackage, flagsHex, nextError,
                    rawStatusJson, hasFrame, frames);
        }
    }

    /** Synchronous virtual display operation result for MCP RPC calls. */
    public static final class SyncResult {
        public final boolean ok;
        public final State shizukuState;
        public final VdState vdState;
        public final int createCode;
        public final boolean wasActive;
        public final int previousDisplayId;
        public final byte[] frameJpeg;
        public final String errorCode;
        public final String errorMessage;

        private SyncResult(
                boolean ok,
                State shizukuState,
                VdState vdState,
                int createCode,
                boolean wasActive,
                int previousDisplayId,
                byte[] frameJpeg,
                String errorCode,
                String errorMessage) {
            this.ok = ok;
            this.shizukuState = shizukuState == null ? new State(Status.NOT_RUNNING, -1, "") : shizukuState;
            this.vdState = vdState == null ? VdState.inactive() : vdState;
            this.createCode = createCode;
            this.wasActive = wasActive;
            this.previousDisplayId = previousDisplayId;
            this.frameJpeg = frameJpeg;
            this.errorCode = errorCode == null ? "" : errorCode;
            this.errorMessage = errorMessage == null ? "" : errorMessage;
        }

        static SyncResult success(State shizukuState, VdState vdState) {
            return new SyncResult(true, shizukuState, vdState, vdState != null ? vdState.displayId : -1,
                    false, -1, null, "", "");
        }

        static SyncResult successStop(State shizukuState, VdState after, boolean wasActive, int previousDisplayId) {
            return new SyncResult(true, shizukuState, after, -1, wasActive, previousDisplayId, null, "", "");
        }

        static SyncResult successFrame(State shizukuState, VdState vdState, byte[] jpeg) {
            return new SyncResult(true, shizukuState, vdState, vdState != null ? vdState.displayId : -1,
                    false, -1, jpeg, "", "");
        }

        static SyncResult failure(State shizukuState, VdState vdState, String errorCode, String errorMessage) {
            return new SyncResult(false, shizukuState, vdState, -1, false, -1, null, errorCode, errorMessage);
        }
    }

    public static final class ShotDimensions {
        public final int displayId;
        public final int screenWidth;
        public final int screenHeight;
        public final int imageWidth;
        public final int imageHeight;

        ShotDimensions(int displayId, int screenWidth, int screenHeight, int imageWidth, int imageHeight) {
            this.displayId = displayId;
            this.screenWidth = screenWidth;
            this.screenHeight = screenHeight;
            this.imageWidth = imageWidth;
            this.imageHeight = imageHeight;
        }
    }

    public interface VdListener {
        void onVirtualDisplayStateChanged(VdState state);
    }

    public interface FrameCallback {
        void onFrameResult(byte[] jpegBytes, Bitmap bitmap, String error);
    }

    public interface ActionCallback {
        void onActionResult(boolean ok, String error);
    }

    private static final ShizukuBridge INSTANCE = new ShizukuBridge();

    public static ShizukuBridge getInstance() {
        return INSTANCE;
    }

    private final Object lock = new Object();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<VdListener> vdListeners = new CopyOnWriteArrayList<>();
    private final ExecutorService rpcPool = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "droidpod-shizuku");
        t.setDaemon(true);
        return t;
    });
    private final ScheduledExecutorService idleScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "droidpod-vd-idle");
        t.setDaemon(true);
        return t;
    });

    private Context appContext;
    private boolean initialized;
    private boolean binding;
    private Shizuku.UserServiceArgs serviceArgs;
    private IVdService boundService;
    private IBinder userServiceBinder;
    private IBinder.DeathRecipient userServiceDeathRecipient;
    private int idleTimeoutMinutes = VdPolicy.DEFAULT_IDLE_TIMEOUT_MINUTES;
    private long idleDeadlineElapsedMs = 0L;
    private ScheduledFuture<?> idleFuture;
    private String stopReason = "";
    private String stopReasonMessage = "";
    private volatile State state = new State(Status.NOT_RUNNING, -1, "");
    private volatile VdState vdState = VdState.inactive();
    private volatile ShotDimensions lastShotDimensions;

    private final Shizuku.OnBinderReceivedListener binderReceivedListener = () -> {
        try {
            Log.i(TAG, "Shizuku binder received.");
            synchronized (lock) {
                if (state.status == Status.ERROR) {
                    state = new State(Status.NOT_RUNNING, -1, "");
                }
            }
            refresh();
        } catch (Throwable t) {
            Log.w(TAG, "binderReceivedListener error (isolated): " + safeMessage(t));
        }
    };

    private final Shizuku.OnBinderDeadListener binderDeadListener = () -> {
        try {
            Log.w(TAG, "Shizuku binder died.");
            State next;
            VdState nextVd;
            synchronized (lock) {
                next = resetDisconnectedLocked(new State(Status.NOT_RUNNING, -1, ""), "");
                nextVd = vdState;
            }
            notifyListeners(next);
            notifyVdListeners(nextVd);
        } catch (Throwable t) {
            Log.w(TAG, "binderDeadListener error (isolated): " + safeMessage(t));
        }
    };

    private final Shizuku.OnRequestPermissionResultListener permissionResultListener =
            (requestCode, grantResult) -> {
                try {
                    if (requestCode != REQUEST_CODE_PERMISSION) return;
                    if (grantResult == PackageManager.PERMISSION_GRANTED) {
                        Log.i(TAG, "Shizuku permission granted.");
                        bindUserService();
                    } else {
                        Log.w(TAG, "Shizuku permission denied.");
                        State next;
                        synchronized (lock) {
                            boundService = null;
                            binding = false;
                            next = updateStateLocked(new State(Status.UNAUTHORIZED, -1, ""));
                        }
                        notifyListeners(next);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "permissionResultListener error (isolated): " + safeMessage(t));
                }
            };

    private final ServiceConnection serviceConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            try {
                if (binder == null || !binder.pingBinder()) {
                    Log.w(TAG, "VdUserService connected with null or dead binder.");
                    State next;
                    VdState nextVd;
                    synchronized (lock) {
                        next = resetDisconnectedLocked(
                                new State(Status.ERROR, -1, "Dead UserService binder"),
                                "Dead UserService binder");
                        nextVd = vdState;
                    }
                    notifyListeners(next);
                    notifyVdListeners(nextVd);
                    return;
                }
                final IVdService svc = IVdService.Stub.asInterface(binder);
                final IBinder.DeathRecipient deathRecipient = () -> {
                    try {
                        handleUserServiceDied(binder, "UserService process died");
                    } catch (Throwable t) {
                        Log.w(TAG, "handleUserServiceDied error (isolated): " + safeMessage(t));
                    }
                };
                try {
                    binder.linkToDeath(deathRecipient, 0);
                } catch (Throwable e) {
                    Log.w(TAG, "VdUserService binder died before linkToDeath: " + safeMessage(e));
                    State next;
                    VdState nextVd;
                    synchronized (lock) {
                        boolean shizukuAlive = safePingBinder();
                        next = resetDisconnectedLocked(
                                shizukuAlive
                                        ? new State(Status.ERROR, -1, "Dead UserService binder")
                                        : new State(Status.NOT_RUNNING, -1, ""),
                                shizukuAlive ? "Dead UserService binder" : "");
                        nextVd = vdState;
                    }
                    notifyListeners(next);
                    notifyVdListeners(nextVd);
                    return;
                }
                synchronized (lock) {
                    unlinkUserServiceLocked();
                    boundService = svc;
                    userServiceBinder = binder;
                    userServiceDeathRecipient = deathRecipient;
                }
                rpcPool.execute(() -> verifyConnectedService(svc));
            } catch (Throwable t) {
                Log.w(TAG, "onServiceConnected error (isolated): " + safeMessage(t));
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            try {
                Log.w(TAG, "VdUserService disconnected.");
                State next;
                VdState nextVd;
                synchronized (lock) {
                    boolean shizukuAlive = safePingBinder();
                    State disconnectedState = shizukuAlive
                            ? new State(Status.ERROR, -1, "UserService disconnected")
                            : new State(Status.NOT_RUNNING, -1, "");
                    next = resetDisconnectedLocked(disconnectedState, shizukuAlive ? "UserService disconnected" : "");
                    nextVd = vdState;
                }
                notifyListeners(next);
                notifyVdListeners(nextVd);
            } catch (Throwable t) {
                Log.w(TAG, "onServiceDisconnected error (isolated): " + safeMessage(t));
            }
        }
    };

    private ShizukuBridge() {
    }

    /** Idempotently registers Shizuku listeners and performs an initial status check. */
    public void init(Context context) {
        if (context == null) return;
        boolean shouldRegister = false;
        synchronized (lock) {
            if (appContext == null) {
                appContext = context.getApplicationContext();
            }
            if (!initialized) {
                initialized = true;
                shouldRegister = true;
            }
        }
        if (shouldRegister) {
            try {
                Shizuku.addBinderReceivedListenerSticky(binderReceivedListener);
                Shizuku.addBinderDeadListener(binderDeadListener);
                Shizuku.addRequestPermissionResultListener(permissionResultListener);
            } catch (Throwable t) {
                Log.w(TAG, "Failed to register Shizuku listeners: " + safeMessage(t));
            }
        }
        refresh();
    }

    public State getState() {
        return state;
    }

    public void addListener(Listener listener) {
        if (listener != null) listeners.addIfAbsent(listener);
    }

    public void removeListener(Listener listener) {
        if (listener != null) listeners.remove(listener);
    }

    public VdState getVdState() {
        return vdState;
    }

    public void addVdListener(VdListener listener) {
        if (listener != null) vdListeners.addIfAbsent(listener);
    }

    public void removeVdListener(VdListener listener) {
        if (listener != null) vdListeners.remove(listener);
    }

    /**
     * Checks Shizuku binder and permission status, auto-binding once authorized
     * unless already bound, binding, or waiting for manual retry after an error.
     */
    public State refresh() {
        State toNotify = null;
        VdState vdToNotify = null;
        boolean shouldBind = false;
        synchronized (lock) {
            if (!safePingBinder()) {
                toNotify = resetDisconnectedLocked(new State(Status.NOT_RUNNING, -1, ""), "");
                vdToNotify = vdState;
            } else if (safeIsPreV11()) {
                toNotify = resetDisconnectedLocked(new State(Status.UNSUPPORTED_VERSION, -1, "Shizuku v11+ required"), "");
                vdToNotify = vdState;
            } else if (!safeIsPermissionGranted()) {
                toNotify = resetDisconnectedLocked(new State(Status.UNAUTHORIZED, -1, ""), "");
                vdToNotify = vdState;
            } else if (boundService != null && isBinderAlive(boundService) && state.status == Status.BOUND) {
                return state;
            } else if (boundService != null && !isBinderAlive(boundService)) {
                toNotify = resetDisconnectedLocked(
                        new State(Status.ERROR, -1, "UserService binder died"),
                        "UserService binder died");
                vdToNotify = vdState;
                if (appContext != null) {
                    shouldBind = true;
                }
            } else if (binding) {
                return state;
            } else if (state.status == Status.ERROR) {
                // Avoid a tight reconnect loop if UserService crashed; explicit retry,
                // binder reconnect, or the next sync RPC call will rebind once.
                return state;
            } else if (appContext != null) {
                shouldBind = true;
            }
        }
        if (toNotify != null) {
            notifyListeners(toNotify);
        }
        if (vdToNotify != null) {
            notifyVdListeners(vdToNotify);
        }
        if (shouldBind) {
            bindUserService();
        }
        return state;
    }

    /**
     * Triggers Shizuku permission prompt when unauthorized, or binds/retries UserService if already granted.
     * Safe to invoke from the UI thread; never throws.
     */
    public void requestPermissionOrBind() {
        if (!safePingBinder()) {
            State next;
            synchronized (lock) {
                boundService = null;
                binding = false;
                next = updateStateLocked(new State(Status.NOT_RUNNING, -1, ""));
            }
            notifyListeners(next);
            return;
        }
        if (safeIsPreV11()) {
            State next;
            synchronized (lock) {
                next = updateStateLocked(new State(Status.UNSUPPORTED_VERSION, -1, "Shizuku v11+ required"));
            }
            notifyListeners(next);
            return;
        }
        if (safeIsPermissionGranted()) {
            bindUserService();
            return;
        }
        try {
            Shizuku.requestPermission(REQUEST_CODE_PERMISSION);
        } catch (Throwable t) {
            Log.w(TAG, "Shizuku.requestPermission failed: " + safeMessage(t));
            State next;
            synchronized (lock) {
                next = updateStateLocked(new State(Status.ERROR, -1, safeMessage(t)));
            }
            notifyListeners(next);
        }
    }

    /** Binds {@link VdUserService} through Shizuku and queries {@code getUid()} upon connection. */
    public void bindUserService() {
        Shizuku.UserServiceArgs args;
        State bindingState;
        synchronized (lock) {
            if (appContext == null) {
                return;
            }
            if (!safePingBinder()) {
                boundService = null;
                binding = false;
                bindingState = updateStateLocked(new State(Status.NOT_RUNNING, -1, ""));
                args = null;
            } else if (!safeIsPermissionGranted()) {
                boundService = null;
                binding = false;
                bindingState = updateStateLocked(new State(Status.UNAUTHORIZED, -1, ""));
                args = null;
            } else if (binding) {
                return;
            } else if (boundService != null && isBinderAlive(boundService) && state.status == Status.BOUND) {
                return;
            } else {
                args = ensureUserServiceArgsLocked(appContext);
                binding = true;
                bindingState = updateStateLocked(new State(Status.BINDING, -1, ""));
            }
        }
        if (bindingState != null) {
            notifyListeners(bindingState);
        }
        if (args == null) return;
        try {
            Shizuku.bindUserService(args, serviceConnection);
        } catch (Throwable t) {
            Log.w(TAG, "Shizuku.bindUserService failed: " + safeMessage(t));
            State err;
            synchronized (lock) {
                binding = false;
                boundService = null;
                err = updateStateLocked(new State(Status.ERROR, -1, safeMessage(t)));
            }
            notifyListeners(err);
        }
    }

    /** Unbinds and asks Shizuku to stop {@link VdUserService}. Safe when not bound. */
    public void unbind() {
        Shizuku.UserServiceArgs args;
        VdState resetVd;
        synchronized (lock) {
            args = serviceArgs;
            unlinkUserServiceLocked();
            boundService = null;
            binding = false;
            clearShotDimensions();
            cancelIdleTimerLocked();
            resetVd = updateVdStateLocked(VdState.inactive());
        }
        notifyVdListeners(resetVd);
        if (args != null && safePingBinder()) {
            try {
                Shizuku.unbindUserService(args, serviceConnection, true);
            } catch (Throwable t) {
                Log.w(TAG, "Shizuku.unbindUserService failed: " + safeMessage(t));
            }
        }
        State next;
        synchronized (lock) {
            if (!safePingBinder()) {
                next = updateStateLocked(new State(Status.NOT_RUNNING, -1, ""));
            } else if (!safeIsPermissionGranted()) {
                next = updateStateLocked(new State(Status.UNAUTHORIZED, -1, ""));
            } else {
                next = updateStateLocked(new State(Status.ERROR, -1, "Unbound"));
            }
        }
        notifyListeners(next);
    }

    /** Queries the bound UserService's uid directly, or returns -1 if unavailable. */
    public int queryUid() {
        IVdService svc;
        synchronized (lock) {
            svc = boundService;
        }
        if (svc == null) return -1;
        try {
            return svc.getUid();
        } catch (Throwable t) {
            Log.w(TAG, "VdUserService.getUid() failed: " + safeMessage(t));
            return -1;
        }
    }

    /** Creates (or recreates) the virtual display asynchronously on the background RPC thread. */
    public void createVirtualDisplay(int width, int height, int dpi) {
        setVdBusy();
        rpcPool.execute(() -> {
            IVdService svc = requireBoundService();
            if (svc == null) {
                publishVdState(vdState.withError("Shizuku UserService not connected"));
                return;
            }
            try {
                int id = svc.createVirtualDisplay(width, height, dpi);
                VdState parsed = fetchVdStatusOrThrow(svc);
                if (id < 0 && parsed.error.isEmpty()) {
                    parsed = parsed.withError("createVirtualDisplay failed (code=" + id + ")");
                }
                if (parsed.active) {
                    synchronized (lock) {
                        clearStopReasonLocked();
                        armIdleTimerLocked(VdPolicy.DEFAULT_IDLE_TIMEOUT_MINUTES);
                    }
                    ensureBridgeServiceRunning();
                }
                publishVdState(parsed);
            } catch (Throwable t) {
                Log.w(TAG, "createVirtualDisplay RPC failed: " + safeMessage(t));
                if (!handleRemoteFailure(svc, t)) {
                    publishVdState(vdState.withError(safeMessage(t)));
                }
            }
        });
    }

    /** Launches a validated package on the active virtual display asynchronously. */
    public void launchOnVirtualDisplay(String packageName) {
        setVdBusy();
        rpcPool.execute(() -> {
            IVdService svc = requireBoundService();
            if (svc == null) {
                publishVdState(vdState.withError("Shizuku UserService not connected"));
                return;
            }
            try {
                boolean ok = svc.launchOnVirtualDisplay(packageName);
                VdState parsed = ok
                        ? pollForTopPackage(svc, packageName)
                        : fetchVdStatus(svc);
                if (!ok && parsed.error.isEmpty()) {
                    parsed = parsed.withError("launch failed: " + packageName);
                }
                publishVdState(parsed);
            } catch (Throwable t) {
                Log.w(TAG, "launchOnVirtualDisplay RPC failed: " + safeMessage(t));
                publishVdState(vdState.withError(safeMessage(t)));
            }
        });
    }

    /**
     * Ensures a default virtual display (720x1584 @ 320dpi) exists and launches the system
     * calculator on it, probing common AOSP and Honor calculator packages in order.
     */
    public void launchCalculatorOnVirtualDisplay() {
        setVdBusy();
        rpcPool.execute(() -> {
            IVdService svc = requireBoundService();
            if (svc == null) {
                publishVdState(vdState.withError("Shizuku UserService not connected"));
                return;
            }
            try {
                VdState current = fetchVdStatus(svc);
                if (!current.active || current.displayId <= 0) {
                    int id = svc.createVirtualDisplay(
                            VdUserService.DEFAULT_WIDTH,
                            VdUserService.DEFAULT_HEIGHT,
                            VdUserService.DEFAULT_DPI);
                    current = fetchVdStatus(svc);
                    if (id <= 0 || !current.active) {
                        String err = !current.error.isEmpty()
                                ? current.error
                                : ("createVirtualDisplay failed (code=" + id + ")");
                        publishVdState(current.withError(err));
                        return;
                    }
                }

                String launchFailure = "";
                for (String candidate : CALCULATOR_CANDIDATES) {
                    boolean launched = svc.launchOnVirtualDisplay(candidate);
                    if (launched) {
                        VdState settled = pollForTopPackage(svc, candidate);
                        if (settled.active) {
                            synchronized (lock) {
                                clearStopReasonLocked();
                                armIdleTimerLocked(VdPolicy.DEFAULT_IDLE_TIMEOUT_MINUTES);
                            }
                            ensureBridgeServiceRunning();
                        }
                        publishVdState(settled);
                        return;
                    }
                    VdState probe = fetchVdStatus(svc);
                    if (!probe.error.isEmpty() && !probe.error.contains("package not found")) {
                        launchFailure = candidate + ": " + probe.error;
                    }
                }

                VdState latest = fetchVdStatus(svc);
                String err = !launchFailure.isEmpty()
                        ? launchFailure
                        : ("Calculator not found (tried: " + String.join(", ", CALCULATOR_CANDIDATES) + ")");
                publishVdState(latest.withError(err));
            } catch (Throwable t) {
                Log.w(TAG, "launchCalculatorOnVirtualDisplay failed: " + safeMessage(t));
                if (!handleRemoteFailure(svc, t)) {
                    publishVdState(vdState.withError(safeMessage(t)));
                }
            }
        });
    }

    /** Releases the active virtual display and its ImageReader asynchronously. */
    public void releaseVirtualDisplay() {
        setVdBusy();
        clearShotDimensions();
        synchronized (lock) {
            cancelIdleTimerLocked();
            clearStopReasonLocked();
        }
        rpcPool.execute(() -> {
            IVdService svc = requireBoundService();
            if (svc == null) {
                publishVdState(VdState.inactive());
                return;
            }
            try {
                boolean ok = svc.releaseVirtualDisplay();
                VdState parsed = fetchVdStatusOrThrow(svc);
                if (!ok && parsed.error.isEmpty()) {
                    parsed = parsed.withError("releaseVirtualDisplay returned false");
                }
                publishVdState(parsed);
            } catch (Throwable t) {
                Log.w(TAG, "releaseVirtualDisplay RPC failed: " + safeMessage(t));
                if (!handleRemoteFailure(svc, t)) {
                    publishVdState(vdState.withError(safeMessage(t)));
                }
            }
        });
    }

    /** Refreshes virtual display status (including top activity package) asynchronously. */
    public void refreshVirtualDisplayStatus() {
        rpcPool.execute(() -> {
            IVdService svc = requireBoundService();
            if (svc == null) {
                publishVdState(VdState.inactive());
                return;
            }
            if (vdState.busy) return;
            try {
                publishVdState(fetchVdStatus(svc));
            } catch (Throwable t) {
                Log.w(TAG, "virtualDisplayStatus RPC failed: " + safeMessage(t));
            }
        });
    }

    /**
     * Captures the latest virtual display frame on the background RPC thread, decodes
     * the JPEG to a Bitmap off the UI thread, and delivers the result on the main thread.
     */
    public void captureFrame(FrameCallback callback) {
        if (callback == null) return;
        rpcPool.execute(() -> {
            IVdService svc = requireBoundService();
            if (svc == null) {
                postFrameResult(callback, null, null, "Shizuku UserService not connected");
                return;
            }
            try {
                byte[] jpeg = svc.captureFrame();
                if (jpeg == null || jpeg.length == 0) {
                    VdState st = fetchVdStatus(svc);
                    if (!st.active && !vdState.busy) {
                        publishVdState(st);
                    }
                    String err = !st.error.isEmpty() ? st.error : "no frame available";
                    postFrameResult(callback, null, null, err);
                    return;
                }
                Bitmap bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
                if (bmp == null) {
                    postFrameResult(callback, jpeg, null, "failed to decode frame JPEG");
                    return;
                }
                postFrameResult(callback, jpeg, bmp, "");
            } catch (Throwable t) {
                String err = safeMessage(t);
                Log.w(TAG, "captureFrame RPC failed: " + err);
                postFrameResult(callback, null, null, err);
            }
        });
    }

    /** Injects a touch tap at virtual display coordinates (x, y) on the background RPC thread. */
    public void tap(int x, int y, ActionCallback callback) {
        rpcPool.execute(() -> {
            IVdService svc = requireBoundService();
            if (svc == null) {
                postActionResult(callback, false, "Shizuku UserService not connected");
                return;
            }
            try {
                boolean ok = svc.tap(x, y);
                finishInputAction(svc, ok, "tap failed", callback);
            } catch (Throwable t) {
                String err = safeMessage(t);
                Log.w(TAG, "tap RPC failed: " + err);
                postActionResult(callback, false, err);
            }
        });
    }

    /** Injects a touch swipe on the active virtual display on the background RPC thread. */
    public void swipe(int x1, int y1, int x2, int y2, int durationMs, ActionCallback callback) {
        rpcPool.execute(() -> {
            IVdService svc = requireBoundService();
            if (svc == null) {
                postActionResult(callback, false, "Shizuku UserService not connected");
                return;
            }
            try {
                boolean ok = svc.swipe(x1, y1, x2, y2, durationMs);
                finishInputAction(svc, ok, "swipe failed", callback);
            } catch (Throwable t) {
                String err = safeMessage(t);
                Log.w(TAG, "swipe RPC failed: " + err);
                postActionResult(callback, false, err);
            }
        });
    }

    /** Injects a key event (e.g. KeyEvent.KEYCODE_BACK) on the active virtual display. */
    public void keyEvent(int keyCode, ActionCallback callback) {
        rpcPool.execute(() -> {
            IVdService svc = requireBoundService();
            if (svc == null) {
                postActionResult(callback, false, "Shizuku UserService not connected");
                return;
            }
            try {
                boolean ok = svc.keyEvent(keyCode);
                finishInputAction(svc, ok, "keyEvent failed", callback);
            } catch (Throwable t) {
                String err = safeMessage(t);
                Log.w(TAG, "keyEvent RPC failed: " + err);
                postActionResult(callback, false, err);
            }
        });
    }

    private void finishInputAction(
            IVdService svc, boolean ok, String fallbackError, ActionCallback callback) {
        if (!ok) {
            VdState st = fetchVdStatus(svc);
            if (!vdState.busy) {
                publishVdState(st);
            }
            String err = !st.error.isEmpty() ? st.error : fallbackError;
            postActionResult(callback, false, err);
            return;
        }
        if (!vdState.error.isEmpty() && !vdState.busy) {
            publishVdState(fetchVdStatus(svc));
        }
        postActionResult(callback, true, "");
    }

    // ---------------------------------------------------------------- synchronous MCP RPC helpers

    public static String statusCodeName(Status status) {
        if (status == null) return "not_running";
        switch (status) {
            case NOT_RUNNING:
                return "not_running";
            case UNSUPPORTED_VERSION:
                return "unsupported_version";
            case UNAUTHORIZED:
                return "unauthorized";
            case BINDING:
                return "binding";
            case BOUND:
                return "bound";
            case ERROR:
                return "error";
            default:
                return "not_running";
        }
    }

    public void recordShotDimensions(int displayId, int screenW, int screenH, int imageW, int imageH) {
        if (displayId <= 0 || screenW <= 0 || screenH <= 0 || imageW <= 0 || imageH <= 0) return;
        lastShotDimensions = new ShotDimensions(displayId, screenW, screenH, imageW, imageH);
    }

    public ShotDimensions getShotDimensions(int displayId) {
        ShotDimensions d = lastShotDimensions;
        if (d == null || d.displayId != displayId) return null;
        return d;
    }

    public void clearShotDimensions() {
        lastShotDimensions = null;
    }

    public int getIdleTimeoutMinutes() {
        synchronized (lock) {
            return idleTimeoutMinutes;
        }
    }

    public long getIdleRemainingSeconds() {
        synchronized (lock) {
            return VdPolicy.computeIdleRemainingSeconds(
                    SystemClock.elapsedRealtime(), idleDeadlineElapsedMs, vdState.active);
        }
    }

    public String getStopReason() {
        synchronized (lock) {
            return stopReason;
        }
    }

    public String getStopReasonMessage() {
        synchronized (lock) {
            return stopReasonMessage;
        }
    }

    /** Refreshes the idle auto-stop timer whenever a virtual display tool call runs while VD is active. */
    public void recordVdActivity() {
        synchronized (lock) {
            if (vdState.active && idleTimeoutMinutes > 0) {
                armIdleTimerLocked(idleTimeoutMinutes);
            }
        }
    }

    private IVdService ensureBoundForSync(Context ctx, long waitBindMs) {
        if (ctx != null) {
            init(ctx);
        } else {
            refresh();
        }
        IVdService svc = requireBoundService();
        if (svc != null) return svc;

        // If Shizuku is running and authorized, attempt one automatic rebind even
        // after a prior UserService crash/disconnect (Status.ERROR) without restarting the app.
        boolean shouldAttemptRebind = false;
        synchronized (lock) {
            if (appContext != null
                    && !binding
                    && safePingBinder()
                    && !safeIsPreV11()
                    && safeIsPermissionGranted()
                    && (boundService == null || !isBinderAlive(boundService))) {
                shouldAttemptRebind = true;
            }
        }
        if (shouldAttemptRebind) {
            Log.i(TAG, "Auto-rebinding Shizuku VdUserService on sync call.");
            bindUserService();
        }

        long deadline = System.currentTimeMillis() + Math.max(0L, waitBindMs);
        while (state.status == Status.BINDING && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(50L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            svc = requireBoundService();
            if (svc != null) return svc;
        }
        return requireBoundService();
    }

    private SyncResult shizukuNotBoundFailure(State st) {
        Status status = st == null ? Status.NOT_RUNNING : st.status;
        String detail = st == null ? "" : st.detail;
        switch (status) {
            case NOT_RUNNING:
                return SyncResult.failure(st, VdState.inactive(), "shizuku_not_running",
                        "Shizuku service is not running on the phone.");
            case UNSUPPORTED_VERSION:
                return SyncResult.failure(st, VdState.inactive(), "shizuku_unsupported",
                        detail.isEmpty() ? "Shizuku v11 or newer is required." : detail);
            case UNAUTHORIZED:
                return SyncResult.failure(st, VdState.inactive(), "shizuku_unauthorized",
                        "DroidPod is not authorized in Shizuku. Grant permission in DroidPod or Shizuku.");
            case ERROR:
                return SyncResult.failure(st, VdState.inactive(), "shizuku_error",
                        detail.isEmpty() ? "Shizuku UserService failed to connect." : "Shizuku UserService error: " + detail);
            case BINDING:
                return SyncResult.failure(st, VdState.inactive(), "shizuku_not_bound",
                        "Shizuku UserService is still connecting. Retry in a moment.");
            default:
                return SyncResult.failure(st, VdState.inactive(), "shizuku_not_bound",
                        "Shizuku UserService is not connected.");
        }
    }

    /** Synchronously queries Shizuku and virtual display status. Always succeeds even if Shizuku is unavailable. */
    public SyncResult queryStatusSync(Context ctx) {
        IVdService svc = ensureBoundForSync(ctx, 1500L);
        State st = getState();
        if (svc == null) {
            VdState inactive = VdState.inactive();
            String msg = !st.detail.isEmpty() ? st.detail : getStopReasonMessage();
            if (!msg.isEmpty()) inactive = inactive.withError(msg);
            return SyncResult.success(st, inactive);
        }
        try {
            VdState vd = fetchVdStatusOrThrow(svc);
            if (!vd.active) {
                String preservedReason;
                synchronized (lock) {
                    cancelIdleTimerLocked();
                    preservedReason = stopReasonMessage;
                }
                if (vd.error.isEmpty() && !preservedReason.isEmpty()) {
                    vd = vd.withError(preservedReason);
                }
            } else {
                ensureBridgeServiceRunning();
            }
            if (!vdState.busy) {
                publishVdState(vd);
            }
            return SyncResult.success(st, vd);
        } catch (Throwable t) {
            String err = safeMessage(t);
            Log.w(TAG, "queryStatusSync failed: " + err);
            if (handleRemoteFailure(svc, t)) {
                return SyncResult.success(getState(), getVdState());
            }
            return SyncResult.success(st, vdState.withError(err));
        }
    }

    /** Synchronously creates (or recreates) the virtual display with default idle timeout. */
    public SyncResult startVirtualDisplaySync(Context ctx, int width, int height, int dpi, String packageName) {
        return startVirtualDisplaySync(ctx, width, height, dpi, packageName, VdPolicy.DEFAULT_IDLE_TIMEOUT_MINUTES);
    }

    /** Synchronously creates (or recreates) the virtual display and optionally launches a package on it. */
    public SyncResult startVirtualDisplaySync(
            Context ctx, int width, int height, int dpi, String packageName, int idleTimeoutMin) {
        IVdService svc = ensureBoundForSync(ctx, 2000L);
        State st = getState();
        if (svc == null) {
            return shizukuNotBoundFailure(st);
        }
        clearShotDimensions();
        synchronized (lock) {
            clearStopReasonLocked();
            cancelIdleTimerLocked();
        }
        try {
            int id = svc.createVirtualDisplay(width, height, dpi);
            if (id <= 0) {
                VdState parsed = fetchVdStatusOrThrow(svc);
                publishVdState(parsed);
                String code = (id == VdUserService.ERR_INVALID_ARGS)
                        ? "invalid_args"
                        : "virtual_display_start_failed";
                String msg = !parsed.error.isEmpty()
                        ? parsed.error
                        : "createVirtualDisplay failed (code=" + id + ")";
                return SyncResult.failure(st, parsed, code, msg);
            }

            String pkg = packageName == null ? "" : packageName.trim();
            if (!pkg.isEmpty()) {
                boolean launched = svc.launchOnVirtualDisplay(pkg);
                if (!launched) {
                    VdState errState = fetchVdStatusOrThrow(svc);
                    String errMsg = !errState.error.isEmpty()
                            ? errState.error
                            : ("Failed to launch " + pkg + " on virtual display #" + id);
                    // Clean up the empty virtual display so a failed start leaves no orphan display.
                    try {
                        svc.releaseVirtualDisplay();
                    } catch (Throwable ignored) {
                    }
                    VdState after = fetchVdStatusOrThrow(svc);
                    publishVdState(after.withError(errMsg));
                    return SyncResult.failure(st, after.withError(errMsg),
                            "virtual_display_launch_failed", errMsg);
                }
                VdState parsed = pollForTopPackage(svc, pkg);
                if (parsed.active) {
                    synchronized (lock) {
                        armIdleTimerLocked(idleTimeoutMin);
                    }
                    ensureBridgeServiceRunning();
                }
                publishVdState(parsed);
                return SyncResult.success(st, parsed);
            }

            VdState parsed = fetchVdStatusOrThrow(svc);
            if (parsed.active) {
                synchronized (lock) {
                    armIdleTimerLocked(idleTimeoutMin);
                }
                ensureBridgeServiceRunning();
            }
            publishVdState(parsed);
            return SyncResult.success(st, parsed);
        } catch (Throwable t) {
            String err = safeMessage(t);
            Log.w(TAG, "startVirtualDisplaySync failed: " + err);
            if (handleRemoteFailure(svc, t)) {
                return shizukuNotBoundFailure(getState());
            }
            VdState failed = vdState.withError(err);
            publishVdState(failed);
            return SyncResult.failure(st, failed, "virtual_display_start_failed", err);
        }
    }

    /** Synchronously releases the active virtual display. */
    public SyncResult stopVirtualDisplaySync(Context ctx) {
        IVdService svc = ensureBoundForSync(ctx, 2000L);
        State st = getState();
        if (svc == null) {
            return shizukuNotBoundFailure(st);
        }
        clearShotDimensions();
        synchronized (lock) {
            cancelIdleTimerLocked();
            clearStopReasonLocked();
        }
        try {
            VdState before = fetchVdStatusOrThrow(svc);
            svc.releaseVirtualDisplay();
            VdState after = fetchVdStatusOrThrow(svc);
            publishVdState(after);
            return SyncResult.successStop(st, after, before.active, before.displayId);
        } catch (Throwable t) {
            String err = safeMessage(t);
            Log.w(TAG, "stopVirtualDisplaySync failed: " + err);
            if (handleRemoteFailure(svc, t)) {
                return shizukuNotBoundFailure(getState());
            }
            VdState failed = vdState.withError(err);
            publishVdState(failed);
            return SyncResult.failure(st, failed, "virtual_display_stop_failed", err);
        }
    }

    /** Synchronously captures a JPEG frame from the active virtual display, optionally waiting briefly for the first frame. */
    public SyncResult captureFrameSync(Context ctx, long waitForFrameMs) {
        IVdService svc = ensureBoundForSync(ctx, 1500L);
        State st = getState();
        if (svc == null) {
            return shizukuNotBoundFailure(st);
        }
        try {
            byte[] jpeg = svc.captureFrame();
            long deadline = System.currentTimeMillis() + Math.max(0L, waitForFrameMs);
            while ((jpeg == null || jpeg.length == 0) && System.currentTimeMillis() < deadline) {
                VdState check = fetchVdStatusOrThrow(svc);
                if (!check.active) {
                    publishVdState(check);
                    return SyncResult.failure(st, check, "virtual_display_not_active",
                            "Virtual display is not active.");
                }
                try {
                    Thread.sleep(150L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                jpeg = svc.captureFrame();
            }
            VdState cur = fetchVdStatusOrThrow(svc);
            if (!cur.active) {
                publishVdState(cur);
                return SyncResult.failure(st, cur, "virtual_display_not_active",
                        "Virtual display is not active.");
            }
            if (jpeg == null || jpeg.length == 0) {
                String err = !cur.error.isEmpty()
                        ? cur.error
                        : ("No frame available yet on virtual display #" + cur.displayId);
                return SyncResult.failure(st, cur, "virtual_display_no_frame", err);
            }
            return SyncResult.successFrame(st, cur, jpeg);
        } catch (Throwable t) {
            String err = safeMessage(t);
            Log.w(TAG, "captureFrameSync failed: " + err);
            if (handleRemoteFailure(svc, t)) {
                return shizukuNotBoundFailure(getState());
            }
            return SyncResult.failure(st, vdState, "virtual_display_no_frame", err);
        }
    }

    /** Synchronously injects a tap into the active virtual display. */
    public SyncResult tapSync(Context ctx, int x, int y) {
        IVdService svc = ensureBoundForSync(ctx, 1500L);
        State st = getState();
        if (svc == null) {
            return shizukuNotBoundFailure(st);
        }
        try {
            boolean ok = svc.tap(x, y);
            if (!ok) {
                VdState cur = fetchVdStatusOrThrow(svc);
                if (!vdState.busy) publishVdState(cur);
                String err = !cur.error.isEmpty() ? cur.error : "tap failed on virtual display";
                return SyncResult.failure(st, cur, "virtual_display_input_failed", err);
            }
            return SyncResult.success(st, fetchVdStatusOrThrow(svc));
        } catch (Throwable t) {
            String err = safeMessage(t);
            Log.w(TAG, "tapSync failed: " + err);
            if (handleRemoteFailure(svc, t)) {
                return shizukuNotBoundFailure(getState());
            }
            return SyncResult.failure(st, vdState, "virtual_display_input_failed", err);
        }
    }

    /** Synchronously injects a swipe into the active virtual display. */
    public SyncResult swipeSync(Context ctx, int x1, int y1, int x2, int y2, int durationMs) {
        IVdService svc = ensureBoundForSync(ctx, 1500L);
        State st = getState();
        if (svc == null) {
            return shizukuNotBoundFailure(st);
        }
        try {
            boolean ok = svc.swipe(x1, y1, x2, y2, durationMs);
            if (!ok) {
                VdState cur = fetchVdStatusOrThrow(svc);
                if (!vdState.busy) publishVdState(cur);
                String err = !cur.error.isEmpty() ? cur.error : "swipe failed on virtual display";
                return SyncResult.failure(st, cur, "virtual_display_input_failed", err);
            }
            return SyncResult.success(st, fetchVdStatusOrThrow(svc));
        } catch (Throwable t) {
            String err = safeMessage(t);
            Log.w(TAG, "swipeSync failed: " + err);
            if (handleRemoteFailure(svc, t)) {
                return shizukuNotBoundFailure(getState());
            }
            return SyncResult.failure(st, vdState, "virtual_display_input_failed", err);
        }
    }

    /** Synchronously injects a key event into the active virtual display. */
    public SyncResult keyEventSync(Context ctx, int keyCode) {
        IVdService svc = ensureBoundForSync(ctx, 1500L);
        State st = getState();
        if (svc == null) {
            return shizukuNotBoundFailure(st);
        }
        try {
            boolean ok = svc.keyEvent(keyCode);
            if (!ok) {
                VdState cur = fetchVdStatusOrThrow(svc);
                if (!vdState.busy) publishVdState(cur);
                String err = !cur.error.isEmpty() ? cur.error : "keyEvent failed on virtual display";
                return SyncResult.failure(st, cur, "virtual_display_input_failed", err);
            }
            return SyncResult.success(st, fetchVdStatusOrThrow(svc));
        } catch (Throwable t) {
            String err = safeMessage(t);
            Log.w(TAG, "keyEventSync failed: " + err);
            if (handleRemoteFailure(svc, t)) {
                return shizukuNotBoundFailure(getState());
            }
            return SyncResult.failure(st, vdState, "virtual_display_input_failed", err);
        }
    }

    /**
     * Releases any active virtual display on Pause / Revoke All without throwing.
     * Safe no-op when Shizuku is not initialized or not bound.
     */
    public void stopVirtualDisplayBestEffort() {
        stopVirtualDisplayBestEffort("");
    }

    /** Releases any active virtual display without throwing, optionally recording a stop reason. */
    public void stopVirtualDisplayBestEffort(String reason) {
        String safeReason = reason == null ? "" : reason.trim();
        String reasonMsg = stopReasonMessageFor(safeReason);
        clearShotDimensions();
        synchronized (lock) {
            cancelIdleTimerLocked();
            if (!safeReason.isEmpty() && vdState.active) {
                stopReason = safeReason;
                stopReasonMessage = reasonMsg;
            }
        }
        IVdService svc = requireBoundService();
        if (svc == null) {
            if (vdState.active) {
                publishVdState(reasonMsg.isEmpty() ? VdState.inactive() : VdState.inactive().withError(reasonMsg));
            }
            return;
        }
        Runnable task = () -> {
            try {
                IVdService live = requireBoundService();
                if (live == null) {
                    publishVdState(reasonMsg.isEmpty() ? VdState.inactive() : VdState.inactive().withError(reasonMsg));
                    return;
                }
                live.releaseVirtualDisplay();
                VdState after = fetchVdStatusOrThrow(live);
                if (!after.active && after.error.isEmpty() && !reasonMsg.isEmpty()) {
                    after = after.withError(reasonMsg);
                }
                publishVdState(after);
                Log.i(TAG, "Released virtual display" + (safeReason.isEmpty() ? "" : " (" + safeReason + ")"));
            } catch (Throwable t) {
                Log.w(TAG, "stopVirtualDisplayBestEffort failed: " + safeMessage(t));
                if (!handleRemoteFailure(svc, t)) {
                    publishVdState(reasonMsg.isEmpty() ? VdState.inactive() : VdState.inactive().withError(reasonMsg));
                }
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            rpcPool.execute(task);
        } else {
            task.run();
        }
    }

    private void postFrameResult(FrameCallback callback, byte[] jpeg, Bitmap bmp, String error) {
        if (callback == null) return;
        String safeErr = error == null ? "" : error;
        mainHandler.post(() -> {
            try {
                callback.onFrameResult(jpeg, bmp, safeErr);
            } catch (Throwable t) {
                Log.w(TAG, "FrameCallback error: " + safeMessage(t));
            }
        });
    }

    private void postActionResult(ActionCallback callback, boolean ok, String error) {
        if (callback == null) return;
        String safeErr = error == null ? "" : error;
        mainHandler.post(() -> {
            try {
                callback.onActionResult(ok, safeErr);
            } catch (Throwable t) {
                Log.w(TAG, "ActionCallback error: " + safeMessage(t));
            }
        });
    }

    private IVdService requireBoundService() {
        State deadState = null;
        VdState deadVd = null;
        synchronized (lock) {
            if (boundService != null) {
                if (safePingBinder() && isBinderAlive(boundService)) {
                    return boundService;
                }
                boolean shizukuAlive = safePingBinder();
                State next = shizukuAlive
                        ? new State(Status.ERROR, -1, "UserService binder died")
                        : new State(Status.NOT_RUNNING, -1, "");
                deadState = resetDisconnectedLocked(next, shizukuAlive ? "UserService binder died" : "");
                deadVd = vdState;
            }
        }
        if (deadState != null) notifyListeners(deadState);
        if (deadVd != null) notifyVdListeners(deadVd);
        return null;
    }

    private void handleUserServiceDied(IBinder deadBinder, String reason) {
        Log.w(TAG, "VdUserService binder death notified: " + reason);
        State next = null;
        VdState nextVd = null;
        synchronized (lock) {
            if (userServiceBinder != deadBinder) return;
            boolean shizukuAlive = safePingBinder();
            State nextState = shizukuAlive
                    ? new State(Status.ERROR, -1, reason)
                    : new State(Status.NOT_RUNNING, -1, "");
            next = resetDisconnectedLocked(nextState, shizukuAlive ? reason : "");
            nextVd = vdState;
        }
        if (next != null) notifyListeners(next);
        if (nextVd != null) notifyVdListeners(nextVd);
    }

    private boolean handleRemoteFailure(IVdService svc, Throwable t) {
        boolean disconnected = (t instanceof RemoteException)
                || !safePingBinder()
                || !isBinderAlive(svc);
        if (!disconnected) return false;
        State next = null;
        VdState nextVd = null;
        synchronized (lock) {
            if (boundService == svc || boundService == null) {
                boolean shizukuAlive = safePingBinder();
                String err = shizukuAlive ? ("UserService disconnected: " + safeMessage(t)) : "";
                State nextState = shizukuAlive
                        ? new State(Status.ERROR, -1, err)
                        : new State(Status.NOT_RUNNING, -1, "");
                next = resetDisconnectedLocked(nextState, err);
                nextVd = vdState;
            }
        }
        if (next != null) notifyListeners(next);
        if (nextVd != null) notifyVdListeners(nextVd);
        return true;
    }

    private State resetDisconnectedLocked(State nextState, String vdError) {
        unlinkUserServiceLocked();
        boundService = null;
        binding = false;
        clearShotDimensions();
        cancelIdleTimerLocked();
        State updated = updateStateLocked(nextState);
        VdState inactive = (vdError == null || vdError.isEmpty())
                ? VdState.inactive()
                : VdState.inactive().withError(vdError);
        updateVdStateLocked(inactive);
        return updated;
    }

    private void unlinkUserServiceLocked() {
        if (userServiceBinder != null && userServiceDeathRecipient != null) {
            try {
                userServiceBinder.unlinkToDeath(userServiceDeathRecipient, 0);
            } catch (Throwable ignored) {
            }
        }
        userServiceBinder = null;
        userServiceDeathRecipient = null;
    }

    private void armIdleTimerLocked(int minutes) {
        cancelIdleTimerLocked();
        int clamped = Math.max(VdPolicy.MIN_IDLE_TIMEOUT_MINUTES,
                Math.min(minutes, VdPolicy.MAX_IDLE_TIMEOUT_MINUTES));
        idleTimeoutMinutes = clamped;
        long now = SystemClock.elapsedRealtime();
        idleDeadlineElapsedMs = VdPolicy.computeIdleDeadlineMs(now, clamped);
        if (clamped > 0) {
            final long delayMs = clamped * 60_000L;
            final int configuredMinutes = clamped;
            idleFuture = idleScheduler.schedule(
                    () -> onIdleTimeoutFired(configuredMinutes), delayMs, TimeUnit.MILLISECONDS);
        }
    }

    private void cancelIdleTimerLocked() {
        if (idleFuture != null) {
            idleFuture.cancel(false);
            idleFuture = null;
        }
        idleDeadlineElapsedMs = 0L;
    }

    private void clearStopReasonLocked() {
        stopReason = "";
        stopReasonMessage = "";
    }

    private static String stopReasonMessageFor(String reason) {
        if ("paused".equals(reason)) {
            return "Virtual display stopped because DroidPod was paused.";
        }
        if ("revoked".equals(reason)) {
            return "Virtual display stopped because remote access was revoked.";
        }
        if ("blocked_app".equals(reason)) {
            return "Virtual display stopped by Sensitive App Guard.";
        }
        if ("service_stopped".equals(reason)) {
            return "Virtual display stopped because BridgeService stopped.";
        }
        return "";
    }

    private void onIdleTimeoutFired(int configuredMinutes) {
        synchronized (lock) {
            if (!VdPolicy.isIdleExpired(SystemClock.elapsedRealtime(), idleDeadlineElapsedMs, vdState.active)) {
                return;
            }
            cancelIdleTimerLocked();
            stopReason = "idle_timeout";
            stopReasonMessage = VdPolicy.idleStopMessage(configuredMinutes);
        }
        String reasonMsg = VdPolicy.idleStopMessage(configuredMinutes);
        Log.i(TAG, reasonMsg);
        clearShotDimensions();
        IVdService svc = requireBoundService();
        if (svc == null) {
            publishVdState(VdState.inactive().withError(reasonMsg));
            return;
        }
        try {
            svc.releaseVirtualDisplay();
            VdState after = fetchVdStatusOrThrow(svc);
            if (!after.active && after.error.isEmpty()) {
                after = after.withError(reasonMsg);
            }
            publishVdState(after);
        } catch (Throwable t) {
            Log.w(TAG, "Idle timeout release failed: " + safeMessage(t));
            if (!handleRemoteFailure(svc, t)) {
                publishVdState(VdState.inactive().withError(reasonMsg));
            }
        }
    }

    private void ensureBridgeServiceRunning() {
        Context ctx;
        synchronized (lock) {
            ctx = appContext;
        }
        if (ctx != null && !BridgeService.isRunning()) {
            BridgeService.ensureStarted(ctx);
        }
    }

    private VdState pollForTopPackage(IVdService svc, String expectedPkg) throws RemoteException {
        VdState latest = fetchVdStatusOrThrow(svc);
        for (int i = 0; i < TOP_POLL_ATTEMPTS; i++) {
            if (expectedPkg.equals(latest.topPackage)) {
                return latest;
            }
            if (i >= 2 && !latest.topPackage.isEmpty()) {
                return latest;
            }
            try {
                Thread.sleep(TOP_POLL_INTERVAL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return latest;
            }
            latest = fetchVdStatusOrThrow(svc);
        }
        return latest;
    }

    private VdState fetchVdStatusOrThrow(IVdService svc) throws RemoteException {
        String json = svc.virtualDisplayStatus();
        return parseVdStatusJson(json);
    }

    private VdState fetchVdStatus(IVdService svc) {
        try {
            return fetchVdStatusOrThrow(svc);
        } catch (Throwable t) {
            if (handleRemoteFailure(svc, t)) {
                return getVdState();
            }
            return vdState.withError(safeMessage(t));
        }
    }

    private static VdState parseVdStatusJson(String json) {
        if (json == null || json.isEmpty()) {
            return VdState.inactive();
        }
        try {
            JSONObject obj = new JSONObject(json);
            String err = obj.optString("lastError", "");
            if (err.isEmpty()) {
                err = obj.optString("error", "");
            }
            return new VdState(
                    false,
                    obj.optBoolean("active", false),
                    obj.optInt("displayId", -1),
                    obj.optInt("width", 0),
                    obj.optInt("height", 0),
                    obj.optInt("dpi", 0),
                    obj.optString("topPackage", ""),
                    obj.optString("topActivity", ""),
                    obj.optString("launchedPackage", ""),
                    obj.optString("flagsHex", ""),
                    err,
                    json,
                    obj.optBoolean("hasFrame", false),
                    obj.optLong("frames", 0L));
        } catch (Throwable t) {
            return new VdState(false, false, -1, 0, 0, 0, "", "", "", "",
                    "status parse error: " + safeMessage(t), json);
        }
    }

    private void setVdBusy() {
        VdState next;
        synchronized (lock) {
            next = updateVdStateLocked(vdState.withBusy(true));
        }
        notifyVdListeners(next);
    }

    private void publishVdState(VdState candidate) {
        VdState next;
        synchronized (lock) {
            next = updateVdStateLocked(candidate == null ? VdState.inactive() : candidate);
        }
        notifyVdListeners(next);
    }

    private VdState updateVdStateLocked(VdState candidate) {
        vdState = candidate;
        return candidate;
    }

    private void notifyVdListeners(VdState snapshot) {
        if (snapshot == null) return;
        mainHandler.post(() -> {
            for (VdListener l : vdListeners) {
                try {
                    l.onVirtualDisplayStateChanged(snapshot);
                } catch (Throwable t) {
                    Log.w(TAG, "VdListener error: " + safeMessage(t));
                }
            }
        });
    }

    private void verifyConnectedService(IVdService svc) {
        try {
            int uid = svc.getUid();
            Log.i(TAG, "VdUserService bound; uid=" + uid);
            State next = null;
            synchronized (lock) {
                if (boundService == svc) {
                    binding = false;
                    next = updateStateLocked(new State(Status.BOUND, uid, ""));
                }
            }
            if (next != null) notifyListeners(next);
            try {
                publishVdState(fetchVdStatus(svc));
            } catch (Throwable ignored) {
            }
        } catch (Throwable t) {
            Log.w(TAG, "VdUserService.getUid() failed after connect: " + safeMessage(t));
            State err = null;
            VdState errVd = null;
            synchronized (lock) {
                if (boundService == svc) {
                    boolean shizukuAlive = safePingBinder();
                    State nextState = shizukuAlive
                            ? new State(Status.ERROR, -1, safeMessage(t))
                            : new State(Status.NOT_RUNNING, -1, "");
                    err = resetDisconnectedLocked(nextState, shizukuAlive ? safeMessage(t) : "");
                    errVd = vdState;
                }
            }
            if (err != null) notifyListeners(err);
            if (errVd != null) notifyVdListeners(errVd);
        }
    }

    private Shizuku.UserServiceArgs ensureUserServiceArgsLocked(Context ctx) {
        if (serviceArgs == null) {
            serviceArgs = new Shizuku.UserServiceArgs(
                    new ComponentName(ctx.getPackageName(), VdUserService.class.getName()))
                    .daemon(false)
                    .processNameSuffix(USER_SERVICE_PROCESS_SUFFIX)
                    .debuggable(false)
                    .version(appVersionCode(ctx));
        }
        return serviceArgs;
    }

    private State updateStateLocked(State candidate) {
        State prev = state;
        if (prev.status == candidate.status
                && prev.uid == candidate.uid
                && prev.detail.equals(candidate.detail)) {
            return null;
        }
        state = candidate;
        return candidate;
    }

    private void notifyListeners(State snapshot) {
        if (snapshot == null) return;
        mainHandler.post(() -> {
            for (Listener l : listeners) {
                try {
                    l.onShizukuStateChanged(snapshot);
                } catch (Throwable t) {
                    Log.w(TAG, "Shizuku listener error: " + safeMessage(t));
                }
            }
        });
    }

    private static boolean safePingBinder() {
        try {
            return Shizuku.pingBinder();
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean safeIsPreV11() {
        try {
            return Shizuku.isPreV11();
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean safeIsPermissionGranted() {
        try {
            return Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean isBinderAlive(IVdService svc) {
        try {
            IBinder b = svc.asBinder();
            return b != null && b.isBinderAlive();
        } catch (Throwable t) {
            return false;
        }
    }

    @SuppressWarnings("deprecation")
    private static int appVersionCode(Context ctx) {
        try {
            PackageInfo info = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            if (Build.VERSION.SDK_INT >= 28) {
                return (int) info.getLongVersionCode();
            }
            return info.versionCode;
        } catch (Throwable t) {
            return 1;
        }
    }

    private static String safeMessage(Throwable t) {
        if (t == null) return "unknown error";
        String msg = t.getMessage();
        if (msg != null && !msg.trim().isEmpty()) {
            return msg.trim();
        }
        return t.getClass().getSimpleName();
    }
}
