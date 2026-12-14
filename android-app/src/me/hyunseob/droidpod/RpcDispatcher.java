package me.hyunseob.droidpod;

import android.Manifest;
import android.app.KeyguardManager;
import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;
import android.view.KeyEvent;
import java.io.ByteArrayOutputStream;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import me.hyunseob.droidpod.vd.ShizukuBridge;
import me.hyunseob.droidpod.vd.VdUserService;
import org.json.JSONArray;
import org.json.JSONObject;

/** Runs the actions tsfunnel asks for over the local RPC link, one input at a time. */
final class RpcDispatcher {
    private static final String TAG = "DroidPod";
    private final Context ctx;

    RpcDispatcher(Context ctx) {
        this.ctx = ctx;
    }

    /** Where the RPC handler puts the calling client's id among an action's parameters. */
    static final String PARAM_CALLER_ID = "_caller_id";
    private static final Set<String> MUTATING = new HashSet<>(Arrays.asList(
            "click", "type", "scroll", "global_action", "open_app", "open_url", "reply_notification",
            "virtual_display_start", "virtual_display_stop"));
    private static final Set<String> OVERLAY_ACTIONS = new HashSet<>(Arrays.asList(
            "get_tree", "screenshot", "wait", "click", "type", "scroll", "global_action", "open_app", "open_url"));

    /** Actions that capture or touch whatever is on screen right now. */
    private static final Set<String> SCREEN_INPUTS = new HashSet<>(Arrays.asList(
            "screenshot", "click", "type", "scroll"));
    // The condition can clear before the input returns; the original refusal still ends the hold.
    private static final Set<String> HOLD_CANCELLATIONS = new HashSet<>(Arrays.asList(
            "paused", "screen_off", "device_locked", "blocked_app", "protected_ui", "blocked_notification"));
    private static final Set<String> BLOCKED_SCHEMES = new HashSet<>(Arrays.asList(
            "intent", "android-app", "file", "content", "javascript", "data", "about", "blob"));
    private static final int JOURNAL_SIZE = 5;

    /**
     * One input at a time. A second caller is turned away at once instead of
     * queueing, because two agents driving the same screen would each act on a
     * tree the other has already changed.
     */
    private static final ReentrantLock inputLock = new ReentrantLock();
    private static volatile String busyWith = "";

    private static final class JournalEntry {
        String tool;
        long ts;
        String outcome = "in_flight";
        String summary;
        String errorCode;
        long tookMs = -1;
    }

    /** The last few inputs, so a client that got "unknown" can see what really happened. */
    private static final ArrayDeque<JournalEntry> journal = new ArrayDeque<>();

    /**
     * Runs one RPC and always answers with a result object: failures are
     * structured (outcome / error_code) rather than thrown, so the MCP client
     * can tell "nothing happened" from "something may have happened".
     */
    JSONObject dispatch(String action, JSONObject p, long deadline, String callerName, long leaseTtlMs) {
        boolean mutating = MUTATING.contains(action);
        boolean showOverlay = OVERLAY_ACTIONS.contains(action) && !isVirtualDisplayRequest(p);
        PhoneAccessibilityService ax = showOverlay ? PhoneAccessibilityService.instance : null;
        // A read can carry the previous control's full TTL. Never renew from the read path.
        // Virtual display requests operate off-screen, so showOverlay is false (ax == null)
        // and they never acquire ControlScreenHold on the physical display.
        ControlScreenHold hold = ax == null || !mutating || leaseTtlMs <= 0
                || ("global_action".equals(action) && "wake".equalsIgnoreCase(p.optString("action")))
                ? null : ax.screenHold;
        // Capture before checking pause so a quick pause/resume also invalidates this request.
        long ticket = hold == null ? 0 : hold.generation();
        // tsfunnel already refuses everything while paused; this holds even if
        // the two ever disagree. Only the consent page's code lookup passes,
        // and tsfunnel does not approve anything while paused either.
        if (Prefs.isPaused(ctx) && !"pairing_code".equals(action)) {
            return BridgeException.guarded("paused", "DroidPod is paused on the phone.").toJson(true);
        }
        if (!mutating) {
            boolean overlayStarted = startOverlay(ax, callerName, action);
            JSONObject result;
            try {
                result = dispatchInner(action, p, deadline);
            } catch (BridgeException e) {
                result = failure(e, p, false);
            } catch (Throwable t) {
                Log.e(TAG, "RPC " + action + " failed", t);
                result = BridgeException.failed("internal_error", String.valueOf(t)).toJson(false);
            }
            if (overlayStarted) finishOverlay(ax, result, leaseTtlMs);
            return result;
        }

        if (!inputLock.tryLock()) {
            return BridgeException.notSent("busy",
                    "Another input (phone_" + busyWith + ") is still running on the phone.").toJson(true);
        }
        JournalEntry entry = journalBegin(action, p);
        JSONObject result = null;
        boolean overlayStarted = false;
        boolean provisional = false;
        try {
            busyWith = action;
            overlayStarted = startOverlay(ax, callerName, action);
            if (hold != null && overlayStarted) provisional = hold.begin(ticket, leaseTtlMs);
            try {
                result = dispatchInner(action, p, deadline);
            } catch (BridgeException e) {
                result = failure(e, p, true);
            } catch (Throwable t) {
                // An unexpected failure mid-action says nothing about delivery.
                Log.e(TAG, "RPC " + action + " failed", t);
                result = BridgeException.unknown("internal_error", String.valueOf(t)).toJson(true);
            }
        } finally {
            if (hold != null && overlayStarted) {
                if (result != null && BridgeException.SENT.equals(result.optString("outcome"))) {
                    hold.sent(ticket, leaseTtlMs);
                } else if (provisional || result == null || HOLD_CANCELLATIONS.contains(result.optString("error_code"))) {
                    hold.cancel();
                } else {
                    // Keep only the previous timeout, and only while the display is still eligible.
                    hold.checkWindow(null);
                }
            }
            busyWith = "";
            inputLock.unlock();
        }
        if (overlayStarted) finishOverlay(ax, result, leaseTtlMs);
        journalEnd(entry, result);
        return result;
    }

    /**
     * Shows the control indicator for an action, unless a protected app is on
     * screen. In that case an indicator still up from an earlier action comes
     * down at once rather than lingering over the protected app until its
     * lease runs out.
     */
    private static boolean startOverlay(PhoneAccessibilityService ax, String callerName, String action) {
        if (ax == null) return false;
        if (ax.sensitiveOnScreen() != null) {
            ax.screenHold.cancel();
            ax.hideOverlay();
            return false;
        }
        ax.overlayActionStart(callerName, action);
        return true;
    }

    private void finishOverlay(PhoneAccessibilityService ax, JSONObject result, long leaseTtlMs) {
        String code = result != null ? result.optString("error_code", "") : "";
        if ("blocked_app".equals(code) || "paused".equals(code) || ax.sensitiveOnScreen() != null) {
            ax.screenHold.cancel();
            ax.hideOverlay();
            return;
        }
        ax.overlayActionEnd(leaseTtlMs);
    }

    private JSONObject failure(BridgeException e, JSONObject p, boolean mutating) {
        JSONObject out = e.toJson(mutating);
        PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
        if (!p.optBoolean("return_tree", true) || isVirtualDisplayRequest(p)) {
            out.remove("screen");
        } else if (e.attachScreen && ax != null && !out.has("screen")) {
            try {
                out.put("screen", ax.captureAfterFailure(p));
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    private static JournalEntry journalBegin(String action, JSONObject p) {
        JournalEntry e = new JournalEntry();
        e.tool = "phone_" + action;
        e.ts = System.currentTimeMillis();
        e.summary = summarize(action, p);
        synchronized (journal) {
            journal.addLast(e);
            while (journal.size() > JOURNAL_SIZE) journal.removeFirst();
        }
        return e;
    }

    private static void journalEnd(JournalEntry e, JSONObject result) {
        synchronized (journal) {
            e.outcome = result.optString("outcome", BridgeException.UNKNOWN);
            e.errorCode = result.has("error_code") ? result.optString("error_code") : null;
            e.tookMs = System.currentTimeMillis() - e.ts;
            String pkg = result.optString("package", "");
            if (!pkg.isEmpty() && !e.summary.contains(pkg)) e.summary += " -> " + pkg;
        }
    }

    private static JSONArray journalJson() throws Exception {
        JSONArray arr = new JSONArray();
        synchronized (journal) {
            for (JournalEntry e : journal) {
                JSONObject o = new JSONObject();
                o.put("tool", e.tool);
                o.put("ts", e.ts);
                o.put("outcome", e.outcome);
                o.put("summary", e.summary);
                if (e.errorCode != null) o.put("error_code", e.errorCode);
                if (e.tookMs >= 0) o.put("took_ms", e.tookMs);
                arr.put(o);
            }
        }
        return arr;
    }

    private static String shorten(String s) {
        return s.length() > 40 ? s.substring(0, 40) + "…" : s;
    }

    /** What the input was, without its payload: typed text and reply bodies stay out of the journal. */
    private static String summarize(String action, JSONObject p) {
        switch (action) {
            case "click": {
                String how;
                if (p.has("node_id")) how = "node_id=" + p.optInt("node_id");
                else if (p.has("text")) how = "text=\"" + shorten(p.optString("text")) + "\"";
                else if (p.has("res_id")) how = "res_id=" + p.optString("res_id");
                else how = "(" + p.optInt("x") + "," + p.optInt("y") + ")";
                if (p.has("text") && p.has("res_id")) how += " res_id=" + p.optString("res_id");
                return (p.optBoolean("long_click") ? "long-click " : "click ") + how;
            }
            case "type": {
                String s = p.has("text") && !p.isNull("text")
                        ? (p.optBoolean("append") ? "append " : "set ") + p.optString("text").length() + " chars"
                        : "no text";
                if (p.has("node_id")) s += " node_id=" + p.optInt("node_id");
                if (p.optBoolean("submit")) s += " +submit";
                return s;
            }
            case "scroll":
                if (p.has("x1")) {
                    return "swipe (" + p.optInt("x1") + "," + p.optInt("y1") + ")->("
                            + p.optInt("x2") + "," + p.optInt("y2") + ")";
                }
                return p.optString("direction", "down")
                        + (p.has("until_text") ? " until \"" + shorten(p.optString("until_text")) + "\"" : "");
            case "global_action":
                return p.optString("action");
            case "open_app":
                return p.optString("app");
            case "open_url": {
                Uri u = Uri.parse(p.optString("url"));
                return String.valueOf(u.getScheme()) + "://" + (u.getHost() == null ? "" : u.getHost());
            }
            case "reply_notification":
                return p.optString("message").length() + " chars"
                        + (p.has("operation_id") ? " op=" + shorten(p.optString("operation_id")) : "");
            case "virtual_display_start": {
                String pkg = p.optString("package", "").trim();
                return pkg.isEmpty() ? "vd start" : "vd start " + shorten(pkg);
            }
            case "virtual_display_stop":
                return "vd stop";
            default:
                return action;
        }
    }

    private JSONObject dispatchInner(String action, JSONObject p, long deadline) throws Exception {
        // Only tsfunnel's consent handler asks for this; it is not an MCP tool.
        if ("pairing_code".equals(action)) {
            return new JSONObject().put("code", Prefs.getPairingCode(ctx));
        }

        PhoneAccessibilityService ax = PhoneAccessibilityService.instance;

        if ("status".equals(action)) {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            KeyguardManager km = (KeyguardManager) ctx.getSystemService(Context.KEYGUARD_SERVICE);
            BridgeService.refreshPowerAndDataState(ctx);
            boolean accessibilityEnabled = PhoneAccessibilityService.isConnected();
            if (BridgeState.get().accessibilityConnected != accessibilityEnabled) {
                final boolean connectedSnapshot = accessibilityEnabled;
                BridgeState.update(bs -> bs.accessibilityConnected = connectedSnapshot);
            }
            boolean notifListenerEnabled = NotificationBridgeService.instance != null;
            boolean batteryOptIgnored = pm != null && pm.isIgnoringBatteryOptimizations(ctx.getPackageName());
            boolean postNotifsGranted = postNotificationsGranted();

            BridgeState st = BridgeState.get();
            JSONObject out = new JSONObject();
            out.put("standalone_on_phone", true);
            out.put("funnel_ready", st.funnelReady);
            out.put("tailscale_online", st.tsOnline);
            out.put("tailscale_key_expired", st.tsKeyExpired);
            if (st.tsKeyExpiryAt > 0L) out.put("tailscale_key_expiry_at", st.tsKeyExpiryAt);
            if (st.tsKeyExpiringSoon) out.put("tailscale_key_expiring_soon", true);
            out.put("network_mode", Prefs.networkMode(ctx));
            out.put("mcp_url", st.mcpUrl);
            out.put("accessibility_enabled", accessibilityEnabled);
            out.put("accessibility_connected", accessibilityEnabled);
            if (!accessibilityEnabled && st.accessibilityDisconnectedAt > 0L) {
                out.put("accessibility_disconnected_at", st.accessibilityDisconnectedAt);
            }
            out.put("wake_lock_held", st.wakeLockHeld);
            out.put("notification_listener_enabled", notifListenerEnabled);
            out.put("battery_optimization_ignored", batteryOptIgnored);
            out.put("power_save_mode", st.powerSaveMode);
            out.put("background_data_restricted", st.backgroundDataRestricted);
            out.put("post_notifications_granted", postNotifsGranted);
            out.put("screen_on", pm != null && pm.isInteractive());
            out.put("is_locked", km != null && km.isKeyguardLocked());
            if (ax != null) {
                ax.fillStatus(out);
            } else {
                out.put("foreground_package", PhoneAccessibilityService.lastPackage);
            }
            boolean guard = Prefs.sensitiveGuardEnabled(ctx);
            out.put("sensitive_guard", guard);
            // Says only that a protected app is up, never what it shows.
            out.put("sensitive_app_active", ax != null
                    ? ax.sensitiveOnScreen() != null
                    : guard && SensitiveApps.isSensitive(PhoneAccessibilityService.lastPackage));
            if (inputLock.isLocked()) out.put("busy_with", "phone_" + busyWith);

            JSONArray issues = collectStatusIssues(
                    accessibilityEnabled, notifListenerEnabled, batteryOptIgnored, postNotifsGranted);
            if (issues.length() > 0) out.put("issues", issues);

            out.put("last_actions", journalJson());
            out.put("model", Build.MODEL);
            out.put("android", Build.VERSION.RELEASE);
            out.put("sdk", Build.VERSION.SDK_INT);
            return out;
        }

        if ("list_apps".equals(action)) {
            return listApps(p.optString("query", ""));
        }

        if ("open_app".equals(action)) {
            return openApp(p);
        }

        if ("open_url".equals(action)) {
            return openUrl(p);
        }

        if ("virtual_display_status".equals(action)) {
            return virtualDisplayStatus();
        }
        if ("virtual_display_start".equals(action)) {
            return virtualDisplayStart(p);
        }
        if ("virtual_display_stop".equals(action)) {
            return virtualDisplayStop();
        }

        if ("get_notifications".equals(action) || "reply_notification".equals(action)) {
            boolean reply = "reply_notification".equals(action);
            NotificationBridgeService ns = NotificationBridgeService.instance;
            if (ns == null) {
                String msg = "Notification access is not enabled for DroidPod on the phone.";
                throw reply ? BridgeException.notSent("notification_listener_disabled", msg)
                        : BridgeException.failed("notification_listener_disabled", msg);
            }
            if (reply) return ns.reply(p, p.optString(PARAM_CALLER_ID, ""));
            return ns.getNotifications(
                    p.optString("package_filter", ""),
                    p.optInt("limit", 30),
                    p.optBoolean("only_replyable", false));
        }

        // Virtual display routing for display_id != 0 (-1 = active VD, >0 = explicit VD id).
        // Omitted or 0 falls straight through to the untouched real-screen path below.
        if ("screenshot".equals(action) || "click".equals(action) || "scroll".equals(action)
                || "global_action".equals(action) || "get_tree".equals(action)) {
            int displayId = parseDisplayId(p, MUTATING.contains(action));
            if (displayId != 0) {
                if ("screenshot".equals(action)) return vdScreenshot(p, displayId);
                if ("click".equals(action)) return vdClick(p, displayId);
                if ("scroll".equals(action)) return vdScroll(p, displayId);
                if ("global_action".equals(action)) return vdGlobalAction(p, displayId);
                return vdGetTree(p, displayId);
            }
        }

        if (ax == null) {
            throw BridgeException.notSent("accessibility_disabled",
                    "The DroidPod accessibility service is not enabled on the phone.");
        }

        // Reading the tree of DroidPod's own screen is allowed (the pairing code
        // is redacted); capturing its pixels or operating it is not.
        boolean readsTree = "get_tree".equals(action) || "wait".equals(action);
        if (readsTree || SCREEN_INPUTS.contains(action)) {
            ax.guardScreen(!readsTree);
        }

        if ("get_tree".equals(action)) {
            return ax.getTree(p);
        }
        if ("screenshot".equals(action)) {
            ax.guardPixels();
            return ax.takeScreenshotBase64(p.optInt("max_width", 540), p.optInt("quality", 75));
        }
        if ("wait".equals(action)) {
            return ax.waitFor(p, deadline);
        }
        if ("click".equals(action)) {
            return ax.click(p);
        }
        if ("type".equals(action)) {
            return ax.typeText(p);
        }
        if ("scroll".equals(action)) {
            return ax.scroll(p, deadline);
        }
        if ("global_action".equals(action)) {
            return ax.performGlobal(p);
        }

        throw BridgeException.notSent("unknown_action", "Unknown action: " + action);
    }

    private JSONObject listApps(String query) throws Exception {
        PackageManager pm = ctx.getPackageManager();
        Intent mainIntent = new Intent(Intent.ACTION_MAIN, null);
        mainIntent.addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> apps = pm.queryIntentActivities(mainIntent, 0);
        String q = query == null ? "" : query.trim().toLowerCase();
        JSONArray arr = new JSONArray();
        for (ResolveInfo ri : apps) {
            String label = ri.loadLabel(pm).toString();
            String pkg = ri.activityInfo.packageName;
            if (!q.isEmpty() && !label.toLowerCase().contains(q) && !pkg.toLowerCase().contains(q)) {
                continue;
            }
            JSONObject item = new JSONObject();
            item.put("name", label);
            item.put("package", pkg);
            arr.put(item);
        }
        JSONObject out = new JSONObject();
        out.put("count", arr.length());
        out.put("apps", arr);
        return out;
    }

    /** Launching into a dark or locked screen does nothing an agent could use. */
    private void requireUsableScreen() throws BridgeException {
        if (!PhoneAccessibilityService.wakeScreen(ctx)) {
            throw BridgeException.notSent("wake_failed",
                    "The screen is off and this device does not let a background service wake it.");
        }
        KeyguardManager km = (KeyguardManager) ctx.getSystemService(Context.KEYGUARD_SERVICE);
        if (km != null && km.isKeyguardLocked()) {
            throw BridgeException.notSent("device_locked", "The phone is locked.");
        }
    }

    /** Resolves a package name or display name to one launchable package, never guessing between several. */
    private String resolveApp(String appQuery) throws Exception {
        PackageManager pm = ctx.getPackageManager();
        String query = appQuery.trim();
        if (pm.getLaunchIntentForPackage(query) != null) return query;

        Intent mainIntent = new Intent(Intent.ACTION_MAIN, null);
        mainIntent.addCategory(Intent.CATEGORY_LAUNCHER);
        String q = query.toLowerCase();
        Map<String, String> exact = new LinkedHashMap<>();
        Map<String, String> partial = new LinkedHashMap<>();
        for (ResolveInfo ri : pm.queryIntentActivities(mainIntent, 0)) {
            String label = ri.loadLabel(pm).toString();
            String pkg = ri.activityInfo.packageName;
            String l = label.toLowerCase();
            String k = pkg.toLowerCase();
            if (l.equals(q) || k.equals(q)) exact.put(pkg, label);
            else if (l.contains(q) || k.contains(q)) partial.put(pkg, label);
        }
        Map<String, String> pool = !exact.isEmpty() ? exact : partial;
        if (pool.isEmpty()) {
            throw BridgeException.notSent("app_not_found", "No launchable app matches \"" + appQuery + "\".");
        }
        if (pool.size() > 1) {
            JSONArray candidates = new JSONArray();
            for (Map.Entry<String, String> e : pool.entrySet()) {
                if (candidates.length() >= 8) break;
                candidates.put(new JSONObject().put("name", e.getValue()).put("package", e.getKey()));
            }
            throw BridgeException.notSent("ambiguous_app", pool.size() + " apps match \"" + appQuery + "\".")
                    .put("candidates", candidates);
        }
        return pool.keySet().iterator().next();
    }

    private JSONObject openApp(JSONObject p) throws Exception {
        String appQuery = p.optString("app", "");
        if (appQuery.trim().isEmpty()) throw BridgeException.notSent("invalid_args", "app is required.");
        boolean guard = Prefs.sensitiveGuardEnabled(ctx);
        // Checked on the request as well, so a protected package is refused
        // the same way whether or not it is installed.
        if (guard && SensitiveApps.isSensitive(appQuery.trim())) {
            throw BridgeException.blockedApp(appQuery.trim());
        }
        String targetPkg = resolveApp(appQuery);
        if (guard && SensitiveApps.isSensitive(targetPkg)) {
            throw BridgeException.blockedApp(targetPkg);
        }
        Intent launch = ctx.getPackageManager().getLaunchIntentForPackage(targetPkg);
        if (launch == null) {
            throw BridgeException.notSent("app_not_found", "No launchable app matches \"" + appQuery + "\".");
        }
        requireUsableScreen();

        PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
        PhoneAccessibilityService.Snapshot before = ax != null ? ax.snapshot() : null;
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        try {
            ctx.startActivity(launch);
        } catch (RuntimeException e) {
            throw BridgeException.notSent("launch_failed", String.valueOf(e.getMessage()));
        }

        JSONObject out = new JSONObject();
        out.put("outcome", BridgeException.SENT);
        out.put("package", targetPkg);
        if (ax != null) {
            // startActivity only queues the launch; say whether the app really came up.
            out.put("launched", ax.waitForForeground(targetPkg, 4000));
            ax.finishAction(out, before, SystemClock.uptimeMillis(), p);
        }
        return out;
    }

    private JSONObject openUrl(JSONObject p) throws Exception {
        String url = p.optString("url", "").trim();
        if (url.isEmpty()) throw BridgeException.notSent("invalid_args", "url is required.");
        // Uri.parse, never Intent.parseUri: an intent: URL could name any
        // component and carry arbitrary extras.
        Uri uri = Uri.parse(url).normalizeScheme();
        String scheme = uri.getScheme();
        if (scheme == null || scheme.isEmpty()) {
            throw BridgeException.notSent("invalid_url", "The URL needs a scheme, such as https://.");
        }
        if (BLOCKED_SCHEMES.contains(scheme)) {
            throw BridgeException.notSent("blocked_scheme", "The " + scheme + ": scheme is never opened.");
        }
        boolean web = "http".equals(scheme) || "https".equals(scheme);
        if (web && (uri.getHost() == null || uri.getHost().isEmpty())) {
            throw BridgeException.notSent("invalid_url", "The URL has no host.");
        }
        if (!web && !p.optBoolean("allow_deep_link", false)) {
            throw BridgeException.notSent("deep_link_not_allowed",
                    "Only http and https open by default; " + scheme + ": needs allow_deep_link.");
        }
        Intent view = new Intent(Intent.ACTION_VIEW, uri);
        view.addCategory(Intent.CATEGORY_BROWSABLE);
        view.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (Prefs.sensitiveGuardEnabled(ctx)) {
            // A link can be a side door into a protected app.
            ResolveInfo handler = ctx.getPackageManager().resolveActivity(view, PackageManager.MATCH_DEFAULT_ONLY);
            if (handler != null && handler.activityInfo != null
                    && SensitiveApps.isSensitive(handler.activityInfo.packageName)) {
                throw BridgeException.blockedApp(handler.activityInfo.packageName);
            }
        }
        requireUsableScreen();

        PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
        PhoneAccessibilityService.Snapshot before = ax != null ? ax.snapshot() : null;
        try {
            ctx.startActivity(view);
        } catch (ActivityNotFoundException e) {
            throw BridgeException.notSent("no_handler", "No app on the phone opens " + scheme + ": links.");
        } catch (RuntimeException e) {
            throw BridgeException.notSent("launch_failed", String.valueOf(e.getMessage()));
        }

        JSONObject out = new JSONObject();
        out.put("outcome", BridgeException.SENT);
        if (ax != null) {
            ax.waitForChange(before, 2500);
            ax.finishAction(out, before, SystemClock.uptimeMillis(), p);
        }
        return out;
    }

    private boolean postNotificationsGranted() {
        if (Build.VERSION.SDK_INT >= 33
                && ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        return nm == null || nm.areNotificationsEnabled();
    }

    private static JSONArray collectStatusIssues(
            boolean accessibilityEnabled,
            boolean notifListenerEnabled,
            boolean batteryOptIgnored,
            boolean postNotifsGranted) throws Exception {
        JSONArray issues = new JSONArray();
        for (StatusIssues.Issue issue : StatusIssues.collect(BridgeState.get(), accessibilityEnabled,
                notifListenerEnabled, batteryOptIgnored, postNotifsGranted, System.currentTimeMillis() / 1000L)) {
            issues.put(new JSONObject().put("code", issue.code).put("user_action", issue.userAction));
        }
        return issues;
    }

    // ---------------------------------------------------------------- virtual display RPCs

    private static boolean isVirtualDisplayRequest(JSONObject p) {
        if (p == null || !p.has("display_id") || p.isNull("display_id")) return false;
        Object raw = p.opt("display_id");
        if (raw instanceof Number) {
            return ((Number) raw).doubleValue() != 0.0;
        }
        return true;
    }

    private static boolean isOwnPackage(String pkg) {
        return BridgeService.PACKAGE.equals(pkg) || "me.hyunseob.droidpod".equals(pkg);
    }

    private static int parseDisplayId(JSONObject p, boolean mutating) throws BridgeException {
        if (p == null || !p.has("display_id") || p.isNull("display_id")) {
            return 0;
        }
        Object raw = p.opt("display_id");
        if (!(raw instanceof Number)) {
            String msg = "display_id must be an integer (0=real screen, -1=active virtual display, or positive display_id).";
            throw mutating ? BridgeException.notSent("invalid_args", msg) : BridgeException.failed("invalid_args", msg);
        }
        double d = ((Number) raw).doubleValue();
        int v = ((Number) raw).intValue();
        if (d != (double) v || v < -1) {
            String msg = "display_id must be 0 (real screen), -1 (active virtual display), or a positive display_id.";
            throw mutating ? BridgeException.notSent("invalid_args", msg) : BridgeException.failed("invalid_args", msg);
        }
        return v;
    }

    private static Integer optIntStrict(JSONObject p, String key) {
        if (p == null || !p.has(key) || p.isNull(key)) return null;
        Object raw = p.opt(key);
        if (raw instanceof Number) return ((Number) raw).intValue();
        return null;
    }

    private static String optStringTrim(JSONObject p, String key) {
        if (p == null || !p.has(key) || p.isNull(key)) return null;
        String s = p.optString(key, "").trim();
        return s.isEmpty() ? null : s;
    }

    private BridgeException shizukuFailureException(ShizukuBridge.State st, boolean mutating) {
        ShizukuBridge.Status status = st == null ? ShizukuBridge.Status.NOT_RUNNING : st.status;
        String detail = st == null ? "" : st.detail;
        String code;
        String msg;
        switch (status) {
            case NOT_RUNNING:
                code = "shizuku_not_running";
                msg = "Shizuku service is not running on the phone.";
                break;
            case UNSUPPORTED_VERSION:
                code = "shizuku_unsupported";
                msg = detail.isEmpty() ? "Shizuku v11 or newer is required." : detail;
                break;
            case UNAUTHORIZED:
                code = "shizuku_unauthorized";
                msg = "DroidPod is not authorized in Shizuku. Grant Shizuku permission in DroidPod or Shizuku.";
                break;
            case ERROR:
                code = "shizuku_error";
                msg = detail.isEmpty() ? "Shizuku UserService failed to connect." : "Shizuku UserService error: " + detail;
                break;
            default:
                code = "shizuku_not_bound";
                msg = "Shizuku UserService is not connected.";
                break;
        }
        return mutating ? BridgeException.notSent(code, msg) : BridgeException.failed(code, msg);
    }

    private boolean isRealScreenLocked() {
        KeyguardManager km = (KeyguardManager) ctx.getSystemService(Context.KEYGUARD_SERVICE);
        return km != null && km.isKeyguardLocked();
    }

    private void requireUnlockedForVd(boolean mutating, String actionDesc) throws BridgeException {
        if (isRealScreenLocked()) {
            String msg = "The phone is locked. Unlock the phone before " + actionDesc + ".";
            BridgeException ex = mutating
                    ? BridgeException.notSent("device_locked", msg)
                    : BridgeException.failed("device_locked", msg);
            ex.put("real_screen_locked", true);
            throw ex;
        }
    }

    private void checkVirtualDisplayPackageGuard(ShizukuBridge.VdState vd, boolean alsoOwnUi) throws BridgeException {
        if (vd == null) return;
        String blocked = VdPolicy.blockedSensitivePackage(
                Prefs.sensitiveGuardEnabled(ctx), vd.topPackage, vd.launchedPackage);
        if (blocked != null) {
            throw BridgeException.blockedApp(blocked);
        }
        String pkg = VdPolicy.effectivePackage(vd.topPackage, vd.launchedPackage);
        if (alsoOwnUi && !pkg.isEmpty() && isOwnPackage(pkg)) {
            throw BridgeException.guarded("protected_ui",
                    "DroidPod's own UI cannot be captured or operated on a virtual display.");
        }
        PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
        if (ax != null && vd.displayId > 0) {
            ax.guardVirtualDisplayWindows(vd.displayId, alsoOwnUi);
        }
    }

    private ShizukuBridge.VdState requireActiveGuardedVd(
            int requestedDisplayId, boolean mutating, boolean alsoOwnUi, String lockActionDesc) throws BridgeException {
        requireUnlockedForVd(mutating, lockActionDesc);
        ShizukuBridge.SyncResult st = ShizukuBridge.getInstance().queryStatusSync(ctx);
        if (!st.shizukuState.isBound()) {
            throw shizukuFailureException(st.shizukuState, mutating);
        }
        ShizukuBridge.VdState vd = st.vdState;
        if (!vd.active || vd.displayId <= 0) {
            String msg = "No virtual display is active. Call phone_virtual_display_start first.";
            throw mutating
                    ? BridgeException.notSent("virtual_display_not_active", msg)
                    : BridgeException.failed("virtual_display_not_active", msg);
        }
        if (requestedDisplayId > 0 && requestedDisplayId != vd.displayId) {
            String msg = "Requested display_id=" + requestedDisplayId
                    + " does not match active virtual display #" + vd.displayId + ".";
            BridgeException ex = mutating
                    ? BridgeException.notSent("display_id_mismatch", msg)
                    : BridgeException.failed("display_id_mismatch", msg);
            ex.put("requested_display_id", requestedDisplayId);
            ex.put("active_display_id", vd.displayId);
            throw ex;
        }
        checkVirtualDisplayPackageGuard(vd, alsoOwnUi);
        ShizukuBridge.getInstance().recordVdActivity();
        return vd;
    }

    private JSONObject buildVdStatusJson(ShizukuBridge.State st, ShizukuBridge.VdState vd) throws Exception {
        ShizukuBridge bridge = ShizukuBridge.getInstance();
        boolean guard = Prefs.sensitiveGuardEnabled(ctx);
        boolean sensitive = vd.active
                && VdPolicy.blockedSensitivePackage(guard, vd.topPackage, vd.launchedPackage) != null;
        if (!sensitive && vd.active && guard && vd.displayId > 0) {
            PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
            if (ax != null && ax.sensitiveOnVirtualDisplay(vd.displayId) != null) {
                sensitive = true;
            }
        }

        boolean accessibilityConnected = PhoneAccessibilityService.isConnected();
        if (BridgeState.get().accessibilityConnected != accessibilityConnected) {
            final boolean connectedSnapshot = accessibilityConnected;
            BridgeState.update(bs -> bs.accessibilityConnected = connectedSnapshot);
        }
        BridgeState bridgeState = BridgeState.get();

        JSONObject out = new JSONObject();
        out.put("shizuku_status", ShizukuBridge.statusCodeName(st.status));
        out.put("shizuku_connected", st.isBound());
        out.put("shizuku_uid", st.uid);
        out.put("accessibility_connected", accessibilityConnected);
        out.put("wake_lock_held", bridgeState.wakeLockHeld);
        out.put("real_screen_locked", isRealScreenLocked());
        out.put("active", vd.active);
        out.put("display_id", vd.displayId);
        out.put("width", vd.width);
        out.put("height", vd.height);
        out.put("dpi", vd.dpi);
        out.put("top_package", vd.topPackage);
        out.put("top_activity", sensitive ? "" : vd.topActivity);
        out.put("launched_package", vd.launchedPackage);
        out.put("has_frame", vd.hasFrame);
        out.put("frames", vd.frames);
        out.put("sensitive_app_active", sensitive);
        out.put("idle_timeout_minutes", bridge.getIdleTimeoutMinutes());
        out.put("idle_remaining_seconds", bridge.getIdleRemainingSeconds());
        String stopReason = vd.active ? "" : bridge.getStopReason();
        out.put("stop_reason", stopReason);
        String lastErr = !vd.error.isEmpty()
                ? vd.error
                : (!st.isBound() ? st.detail : (vd.active ? "" : bridge.getStopReasonMessage()));
        out.put("last_error", lastErr);
        return out;
    }

    private JSONObject virtualDisplayStatus() throws Exception {
        ShizukuBridge bridge = ShizukuBridge.getInstance();
        ShizukuBridge.SyncResult res = bridge.queryStatusSync(ctx);
        if (res.vdState != null && res.vdState.active) {
            bridge.recordVdActivity();
        }
        return buildVdStatusJson(res.shizukuState, res.vdState);
    }

    private JSONObject virtualDisplayStart(JSONObject p) throws Exception {
        int width = p.optInt("width", VdUserService.DEFAULT_WIDTH);
        int height = p.optInt("height", VdUserService.DEFAULT_HEIGHT);
        int dpi = p.optInt("dpi", VdUserService.DEFAULT_DPI);
        if (width <= 0) width = VdUserService.DEFAULT_WIDTH;
        if (height <= 0) height = VdUserService.DEFAULT_HEIGHT;
        if (dpi <= 0) dpi = VdUserService.DEFAULT_DPI;
        String geomErr = VdPolicy.validateGeometry(width, height, dpi);
        if (geomErr != null) {
            throw BridgeException.notSent("invalid_args", geomErr);
        }

        int idleTimeoutMinutes;
        try {
            Object rawIdle = (p != null && p.has("idle_timeout_minutes") && !p.isNull("idle_timeout_minutes"))
                    ? p.opt("idle_timeout_minutes")
                    : null;
            idleTimeoutMinutes = VdPolicy.parseIdleTimeoutMinutes(rawIdle);
        } catch (IllegalArgumentException e) {
            throw BridgeException.notSent("invalid_args", e.getMessage());
        }

        String pkg = p.optString("package", "").trim();
        if (!pkg.isEmpty()) {
            if (isOwnPackage(pkg)) {
                throw BridgeException.guarded("protected_ui",
                        "DroidPod's own app cannot be launched on a virtual display.");
            }
            if (Prefs.sensitiveGuardEnabled(ctx) && SensitiveApps.isSensitive(pkg)) {
                throw BridgeException.blockedApp(pkg);
            }
        }

        requireUnlockedForVd(true, "starting a virtual display");

        ShizukuBridge.SyncResult res = ShizukuBridge.getInstance()
                .startVirtualDisplaySync(ctx, width, height, dpi, pkg, idleTimeoutMinutes);
        if (!res.ok) {
            throw BridgeException.notSent(res.errorCode, res.errorMessage);
        }
        try {
            checkVirtualDisplayPackageGuard(res.vdState, true);
        } catch (BridgeException guardEx) {
            ShizukuBridge.getInstance().stopVirtualDisplayBestEffort("blocked_app");
            throw guardEx;
        }
        JSONObject out = buildVdStatusJson(res.shizukuState, res.vdState);
        out.put("outcome", BridgeException.SENT);
        return out;
    }

    private JSONObject virtualDisplayStop() throws Exception {
        ShizukuBridge.SyncResult res = ShizukuBridge.getInstance().stopVirtualDisplaySync(ctx);
        if (!res.ok) {
            throw BridgeException.notSent(res.errorCode, res.errorMessage);
        }
        JSONObject out = buildVdStatusJson(res.shizukuState, res.vdState);
        out.put("outcome", BridgeException.SENT);
        out.put("stopped", true);
        out.put("was_active", res.wasActive);
        out.put("previous_display_id", res.previousDisplayId);
        return out;
    }

    private JSONObject vdScreenshot(JSONObject p, int requestedDisplayId) throws Exception {
        ShizukuBridge.VdState vd = requireActiveGuardedVd(
                requestedDisplayId, false, true, "capturing the virtual display");
        int targetMaxW = Math.max(240, Math.min(p.optInt("max_width", 540), 1080));
        int jpegQuality = Math.max(30, Math.min(p.optInt("quality", 75), 95));

        ShizukuBridge.SyncResult frame = ShizukuBridge.getInstance().captureFrameSync(ctx, 600L);
        if (!frame.ok) {
            throw BridgeException.failed(frame.errorCode, frame.errorMessage);
        }
        // Re-verify lock and guard against the freshest post-capture state before returning pixels.
        requireUnlockedForVd(false, "capturing the virtual display");
        checkVirtualDisplayPackageGuard(frame.vdState, true);

        byte[] rawJpeg = frame.frameJpeg;
        Bitmap decoded = BitmapFactory.decodeByteArray(rawJpeg, 0, rawJpeg.length);
        if (decoded == null) {
            throw BridgeException.failed("screenshot_failed", "Failed to decode virtual display frame JPEG.");
        }
        try {
            int origW = decoded.getWidth();
            int origH = decoded.getHeight();
            Bitmap finalBmp = decoded;
            if (origW > targetMaxW) {
                int scaledH = Math.max(1, (int) Math.round((double) origH * targetMaxW / origW));
                finalBmp = Bitmap.createScaledBitmap(decoded, targetMaxW, scaledH, true);
            }
            try {
                int imgW = finalBmp.getWidth();
                int imgH = finalBmp.getHeight();
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                finalBmp.compress(Bitmap.CompressFormat.JPEG, jpegQuality, baos);
                String b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);

                ShizukuBridge.getInstance().recordShotDimensions(vd.displayId, origW, origH, imgW, imgH);
                JSONObject out = new JSONObject();
                out.put("mime_type", "image/jpeg");
                out.put("base64", b64);
                out.put("screen_width", origW);
                out.put("screen_height", origH);
                out.put("image_width", imgW);
                out.put("image_height", imgH);
                out.put("display_id", vd.displayId);
                return out;
            } finally {
                if (finalBmp != decoded) finalBmp.recycle();
            }
        } finally {
            decoded.recycle();
        }
    }

    private JSONObject vdClick(JSONObject p, int requestedDisplayId) throws Exception {
        ShizukuBridge.VdState vd = requireActiveGuardedVd(
                requestedDisplayId, true, true, "sending input to the virtual display");
        boolean longClick = p.optBoolean("long_click", false);
        Integer nodeId = optIntStrict(p, "node_id");
        String text = optStringTrim(p, "text");
        String resId = optStringTrim(p, "res_id");
        Integer x = optIntStrict(p, "x");
        Integer y = optIntStrict(p, "y");
        boolean byNode = nodeId != null || text != null || resId != null;

        int tx;
        int ty;
        if (byNode) {
            PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
            if (ax == null) {
                throw BridgeException.notSent("accessibility_disabled",
                        "AccessibilityService is not enabled; pass x and y coordinates for virtual display clicks.");
            }
            Rect bounds = ax.resolveVirtualDisplayTargetBounds(vd.displayId, nodeId, text, resId, longClick);
            tx = Math.max(0, Math.min(bounds.centerX(), vd.width - 1));
            ty = Math.max(0, Math.min(bounds.centerY(), vd.height - 1));
        } else {
            if (x == null || y == null) {
                throw BridgeException.notSent("invalid_args",
                        "Provide x and y (in virtual display pixels), or node_id/text/res_id.");
            }
            tx = x;
            ty = y;
            if ("screenshot".equals(p.optString("coord_space", "screen"))) {
                ShizukuBridge.ShotDimensions dims = ShizukuBridge.getInstance().getShotDimensions(vd.displayId);
                if (dims == null) {
                    throw BridgeException.notSent("no_screenshot",
                            "coord_space \"screenshot\" needs a phone_screenshot taken on this virtual display first.");
                }
                tx = (int) Math.round((double) x * dims.screenWidth / dims.imageWidth);
                ty = (int) Math.round((double) y * dims.screenHeight / dims.imageHeight);
            }
        }

        if (tx < 0 || ty < 0 || tx >= vd.width || ty >= vd.height) {
            throw BridgeException.notSent("out_of_bounds",
                    "(" + tx + "," + ty + ") is outside the " + vd.width + "x" + vd.height
                            + " virtual display #" + vd.displayId + ".");
        }

        ShizukuBridge.SyncResult res = longClick
                ? ShizukuBridge.getInstance().swipeSync(ctx, tx, ty, tx, ty, 600)
                : ShizukuBridge.getInstance().tapSync(ctx, tx, ty);
        if (!res.ok) {
            throw BridgeException.notSent(res.errorCode, res.errorMessage);
        }

        JSONObject out = new JSONObject();
        out.put("outcome", BridgeException.SENT);
        out.put("display_id", vd.displayId);
        out.put("method", longClick ? "vd_long_press" : "vd_tap");
        out.put("x", tx);
        out.put("y", ty);
        attachOptionalVdTree(out, p, res.vdState);
        return out;
    }

    private JSONObject vdScroll(JSONObject p, int requestedDisplayId) throws Exception {
        ShizukuBridge.VdState vd = requireActiveGuardedVd(
                requestedDisplayId, true, true, "sending input to the virtual display");
        if (optStringTrim(p, "until_text") != null) {
            throw BridgeException.notSent("virtual_display_tree_unavailable",
                    "until_text scrolling is not supported on virtual display; use direction or x1/y1/x2/y2 swipe with phone_screenshot.");
        }
        int duration = Math.max(50, Math.min(p.optInt("duration_ms", 300), 3000));
        int x1, y1, x2, y2;
        if (p.has("x1") || p.has("y1") || p.has("x2") || p.has("y2")) {
            Integer ox1 = optIntStrict(p, "x1");
            Integer oy1 = optIntStrict(p, "y1");
            Integer ox2 = optIntStrict(p, "x2");
            Integer oy2 = optIntStrict(p, "y2");
            if (ox1 == null || oy1 == null || ox2 == null || oy2 == null) {
                throw BridgeException.notSent("invalid_args", "A coordinate swipe needs x1, y1, x2 and y2.");
            }
            x1 = ox1;
            y1 = oy1;
            x2 = ox2;
            y2 = oy2;
        } else {
            String dir = p.optString("direction", "down").toLowerCase(Locale.ROOT);
            switch (dir) {
                case "down":
                    x1 = vd.width / 2;
                    y1 = (vd.height * 3) / 4;
                    x2 = vd.width / 2;
                    y2 = vd.height / 4;
                    break;
                case "up":
                    x1 = vd.width / 2;
                    y1 = vd.height / 4;
                    x2 = vd.width / 2;
                    y2 = (vd.height * 3) / 4;
                    break;
                case "left":
                    x1 = vd.width / 5;
                    y1 = vd.height / 2;
                    x2 = (vd.width * 4) / 5;
                    y2 = vd.height / 2;
                    break;
                case "right":
                    x1 = (vd.width * 4) / 5;
                    y1 = vd.height / 2;
                    x2 = vd.width / 5;
                    y2 = vd.height / 2;
                    break;
                default:
                    throw BridgeException.notSent("invalid_args", "Unsupported scroll direction: " + dir);
            }
        }

        if (x1 < 0 || y1 < 0 || x1 >= vd.width || y1 >= vd.height
                || x2 < 0 || y2 < 0 || x2 >= vd.width || y2 >= vd.height) {
            throw BridgeException.notSent("out_of_bounds",
                    "(" + x1 + "," + y1 + ")->(" + x2 + "," + y2 + ") is outside the "
                            + vd.width + "x" + vd.height + " virtual display #" + vd.displayId + ".");
        }

        ShizukuBridge.SyncResult res = ShizukuBridge.getInstance().swipeSync(ctx, x1, y1, x2, y2, duration);
        if (!res.ok) {
            throw BridgeException.notSent(res.errorCode, res.errorMessage);
        }

        JSONObject out = new JSONObject();
        out.put("outcome", BridgeException.SENT);
        out.put("display_id", vd.displayId);
        out.put("method", "vd_swipe");
        out.put("x1", x1);
        out.put("y1", y1);
        out.put("x2", x2);
        out.put("y2", y2);
        out.put("duration_ms", duration);
        attachOptionalVdTree(out, p, res.vdState);
        return out;
    }

    private JSONObject vdGlobalAction(JSONObject p, int requestedDisplayId) throws Exception {
        ShizukuBridge.VdState vd = requireActiveGuardedVd(
                requestedDisplayId, true, true, "sending input to the virtual display");
        String action = p.optString("action", "").toLowerCase(Locale.ROOT);
        Integer explicitKeyCode = optIntStrict(p, "key_code");
        int keyCode;
        if (explicitKeyCode != null) {
            if (explicitKeyCode <= 0 || explicitKeyCode > KeyEvent.getMaxKeyCode()) {
                throw BridgeException.notSent("invalid_args", "Invalid key_code: " + explicitKeyCode);
            }
            keyCode = explicitKeyCode;
        } else {
            switch (action) {
                case "back":
                    keyCode = KeyEvent.KEYCODE_BACK;
                    break;
                case "home":
                    keyCode = KeyEvent.KEYCODE_HOME;
                    break;
                case "recents":
                    keyCode = KeyEvent.KEYCODE_APP_SWITCH;
                    break;
                default:
                    throw BridgeException.notSent("invalid_args",
                            "Action \"" + action + "\" is not supported on a virtual display; use back, home, recents, or key_code.");
            }
        }

        ShizukuBridge.SyncResult res = ShizukuBridge.getInstance().keyEventSync(ctx, keyCode);
        if (!res.ok) {
            throw BridgeException.notSent(res.errorCode, res.errorMessage);
        }

        JSONObject out = new JSONObject();
        out.put("outcome", BridgeException.SENT);
        out.put("display_id", vd.displayId);
        out.put("action", action);
        out.put("key_code", keyCode);
        out.put("method", "vd_key_event");
        attachOptionalVdTree(out, p, res.vdState);
        return out;
    }

    private JSONObject vdGetTree(JSONObject p, int requestedDisplayId) throws Exception {
        ShizukuBridge.VdState vd = requireActiveGuardedVd(
                requestedDisplayId, false, false, "reading the virtual display tree");
        PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
        if (ax == null) {
            throw BridgeException.failed("accessibility_disabled",
                    "The DroidPod accessibility service is not enabled on the phone.");
        }
        String fallbackPkg = VdPolicy.effectivePackage(vd.topPackage, vd.launchedPackage);
        return ax.getVirtualDisplayTree(p, vd.displayId, vd.height, fallbackPkg);
    }

    private void attachOptionalVdTree(JSONObject out, JSONObject p, ShizukuBridge.VdState vd) {
        if (!p.optBoolean("return_tree", true) || vd == null || !vd.active || vd.displayId <= 0) {
            return;
        }
        if (isRealScreenLocked()) return;
        PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
        if (ax == null) return;
        try {
            Thread.sleep(200L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (isRealScreenLocked()) return;
        // Re-check fresh top package after input settled so navigating into a sensitive app never leaks a tree.
        ShizukuBridge.SyncResult fresh = ShizukuBridge.getInstance().queryStatusSync(ctx);
        ShizukuBridge.VdState cur = (fresh != null && fresh.vdState != null && fresh.vdState.active) ? fresh.vdState : vd;
        if (VdPolicy.blockedSensitivePackage(Prefs.sensitiveGuardEnabled(ctx), cur.topPackage, cur.launchedPackage) != null) {
            return;
        }
        String fallbackPkg = VdPolicy.effectivePackage(cur.topPackage, cur.launchedPackage);
        JSONObject screen = ax.tryCaptureVirtualDisplayScreen(p, cur.displayId, cur.height, fallbackPkg);
        if (screen != null) {
            try {
                out.put("screen", screen);
            } catch (Exception ignored) {
            }
        }
    }
}
