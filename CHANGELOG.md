# Changelog (DroidPod-VD Fork)

All notable changes in the **DroidPod-VD** (`me.hyunseob.droidpod.vd`) fork based on upstream [HyunSeob/droidpod](https://github.com/HyunSeob/droidpod) (merged through `v0.7.2`).

## [0.7.2-vd7] (versionCode 14) — M7: Merge Upstream v0.7.2
- **Upstream `v0.7.2` merged cleanly with all DroidPod-VD features preserved:**
  - **Keep screen on while controlling (`ControlScreenHold`):** Keeps an already unlocked physical display awake for up to 30s after successful real-screen control actions (configurable in Settings, on by default); released immediately on Pause, Revoke, screen-off, Accessibility interrupt/unbind/destroy, or sensitive window appearance. Off-screen virtual display requests (`display_id != 0`) bypass `ControlScreenHold` and never hold or wake the physical display.
  - **OAuth consent read-only downscoping & Device Flow prompts:** Owners can narrow a full (`phone:read phone:control`) Authorization Code or Device Flow request to `phone:read` directly on the consent page (fail-closed against widening or malformed `grant_scope`); downscoped tokens stay read-only across refreshes and block mutating tools including `phone_virtual_display_start` / `phone_virtual_display_stop` while keeping `phone_virtual_display_status` allowed. Setup prompts now request `phone:read phone:control` by default for Device Flow while server-side unspecified Device Flow still defaults safely to `phone:read`.
  - **Docs, CI & release tooling:** Merged upstream setup/troubleshooting docs (arm64 vs 32-bit ARM builds, Android 16 notes), automated release/MCP Registry workflow, `scripts/bump-version.py`, and Robolectric `ControlScreenHoldTest` + updated goldens.
  - **Keep-alive & conflict integration:** Combined `BridgeService` screen-off `releaseScreenHold()` with conditional `PARTIAL_WAKE_LOCK` + `WifiLock` refresh and `PhoneAccessibilityService` `onUnbind` / `onDestroy` / `onInterrupt` screen-hold cancellation; added zh-rCN and ko translations for `keep_screen_on_*`.
  - **Version sync:** Bumped to `versionCode: 14`, `versionName: "0.7.2-vd7"`, `serverVersion: "0.7.2-vd7"`, `contract/mcp-initialize.json`, and `server.json`.

## [0.7.1-vd6] (versionCode 13) — M6: Keep-Alive Fixes, Full Regression & Release Prep
- **Accessibility keep-alive & disconnect visibility:**
  - Track `PhoneAccessibilityService` lifecycle (`onServiceConnected`, `onUnbind`, `onDestroy`) in `BridgeState.accessibilityConnected` and `accessibilityDisconnectedAt`; clear stale references in `onUnbind` so tools never fail silently.
  - Report `accessibility_connected` and `wake_lock_held` in both `phone_status` and `phone_virtual_display_status`.
  - Strengthen `accessibility_disabled` MCP error hint to guide re-enabling under `Settings > Accessibility` (including toggling off/on if stuck).
  - Show live Accessibility connection status on the Home status card with a prominent disconnected alert and 1-tap **Accessibility Settings** button; raise a heads-up notification when Accessibility disconnects in the background.
- **Screen-off process/network keep-alive & Shizuku isolation:**
  - Add conditional `PARTIAL_WAKE_LOCK` (never waking the screen) + low-latency `WifiLock` in `BridgeService`, held only while a virtual display is active, an MCP event stream (`GET /mcp`) is open, or authenticated MCP activity occurred within the last 10 minutes, and released automatically when idle or paused (`VdPolicy.shouldHoldWakeLock`).
  - Export `mcp_active_streams` and `last_mcp_activity_ms` on `tsfunnel`'s sealed `/control/status` endpoint and sync them in `ControlClient`.
  - Register `ACTION_SCREEN_OFF`, `ACTION_SCREEN_ON`, and `ACTION_DEVICE_IDLE_MODE_CHANGED` receivers in `BridgeService` to preserve WakeLock on screen-off and trigger `tsfunnel` magicsock rebind on Doze/screen transitions.
  - Tune `tsfunnel` watchdog recovery (`watchdogPollInterval = 15s`, `watchdogRebindAfter = 30s`).
  - Isolate all `ShizukuBridge` callbacks (`binderReceived`, `binderDead`, `permissionResult`, `ServiceConnection`, `DeathRecipient`) and `BridgeService` RPC/init entry points against `Throwable` so stopping Shizuku never crashes or interrupts the MCP server.
- **Release preparation & verification:**
  - Add fork documentation in `README.md`, expand `.gitignore` for signing/APK artifacts, verify licenses (`LICENSE` + `third_party/shizuku/LICENSE`), and run full Go (`go vet` + `go test -race`), JVM (`303` checks), i18n, and upstream tool compatibility regression checks.

## [0.7.1-vd5] (versionCode 12) — M5: Security & Robustness
- Enforce `SensitiveApps` and DroidPod own-UI protection across virtual display start, live top-package checks, pixel capture, and optional post-input tree attachment.
- Enforce real-screen lock gate (`device_locked`) for virtual display start/read/input without waking the screen; expose `real_screen_locked` in virtual display status and keep `status`/`stop` available while locked.
- Add `IBinder.linkToDeath` + `OnBinderDeadListener` cleanup and automatic `VdUserService` rebind after Shizuku restart.
- Add configurable virtual display idle auto-stop (`idle_timeout_minutes`, default 30, range `0`–`1440`), foreground notification `· VD #<id>` indicator, and Pause/Revoke/onDestroy teardown.

## [0.7.1-vd4] (versionCode 11) — M4: MCP Virtual Display Tools & `display_id` Routing
- Add 3 MCP tools: `phone_virtual_display_start`, `phone_virtual_display_stop`, `phone_virtual_display_status`.
- Add optional `display_id` routing (`0`/omitted = real screen, `-1` = active VD, `>0` = explicit VD) to `phone_get_tree`, `phone_screenshot`, `phone_click`, `phone_scroll`, and `phone_global_action` without occupying the real-screen lease.
- Add multi-display Accessibility tree capture on virtual displays and Pause/Revoke virtual display cleanup.

## [0.7.1-vd3] (versionCode 10) — M3: Frame Capture, Input Injection & Preview UI
- Add low-memory `ImageReader` JPEG frame capture, `IInputManager` tap/swipe/key injection targeting `displayId`, and an interactive virtual display preview panel inside the app.

## [0.7.1-vd2] (versionCode 9) — M2: Trusted Virtual Display & App Launch
- Implement trusted virtual display creation (`DisplayManager`) and validated `LAUNCHER` app startup inside `VdUserService` running as Shizuku `shell` uid.

## [0.7.1-vd1] (versionCode 8) — M1: Shizuku Integration & Package Coexistence
- Vendor `Shizuku-API 13.1.5` AARs with MIT license (`third_party/shizuku/`), register `ShizukuProvider`, define `IVdService.aidl`, and switch package ID to `me.hyunseob.droidpod.vd` for side-by-side installation with upstream DroidPod.
