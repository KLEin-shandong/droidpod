<p align="center">
  <img src="docs/assets/droidpod-icon.png" width="96" alt="DroidPod app icon">
</p>

<h1 align="center">DroidPod</h1>

<p align="center"><strong>Give your AI agent a real phone.</strong><br>One APK. No PC. No root.</p>

<p align="center">
  <a href="https://github.com/HyunSeob/droidpod/actions/workflows/ci.yml"><img src="https://github.com/HyunSeob/droidpod/actions/workflows/ci.yml/badge.svg" alt="CI"></a>
  <a href="https://github.com/HyunSeob/droidpod/releases"><img src="https://img.shields.io/github/v/release/HyunSeob/droidpod?sort=semver" alt="Release"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT-blue.svg" alt="License: MIT"></a>
  <img src="https://img.shields.io/badge/Android-9%2B%20%C2%B7%20arm64-3DDC84" alt="Android 9+ arm64">
  <img src="https://img.shields.io/badge/MCP-Streamable%20HTTP%20%2B%20OAuth%202.0-8A2BE2" alt="MCP Streamable HTTP + OAuth 2.0">
</p>

Turn a spare Android phone into a remote MCP server. Your agent can open native apps,
read the screen and reply to notifications.

> **Virtual Display Fork (`0.7.2-vd7`)**: This fork of [HyunSeob/droidpod](https://github.com/HyunSeob/droidpod) (MIT) adds a Shizuku-backed **background virtual display mode** so AI agents can run and operate Android apps off-screen without taking over your physical display, while keeping all 13 upstream real-screen MCP tools (plus upstream v0.7.2 OAuth consent downscoping and keep-screen-on-while-controlling) intact. See [Virtual Display Fork (DroidPod-VD)](#virtual-display-fork-droidpod-vd) and [CHANGELOG.md](CHANGELOG.md).

<p align="center">
  <a href="https://hyunseob.github.io/droidpod/install.html"><strong>Install &amp; connect</strong></a> ·
  <a href="https://hyunseob.github.io/droidpod/?scene=apps#stage">Explore all three demos</a> ·
  <a href="#documentation">Documentation</a>
</p>

<p align="center">
  <a href="https://hyunseob.github.io/droidpod/?scene=apps#stage"><img src="docs/assets/booking-demo.gif" width="704" alt="Simulated demo of an agent finding a dinner reservation and sharing the time, address and map in a WhatsApp family chat"></a><br>
  <em>Simulated demo · An agent finds a dinner reservation and shares it in a WhatsApp family chat.</em>
</p>

## Virtual Display Fork (DroidPod-VD)

Built on upstream [DroidPod v0.7.2](https://github.com/HyunSeob/droidpod) (MIT, © 2026 HyunSeob), this fork adds a Shizuku-powered trusted virtual display alongside the original real-screen Accessibility flow.

### Coexistence with Upstream DroidPod
- **Package name:** `me.hyunseob.droidpod.vd` (upstream uses `me.hyunseob.droidpod`). Both APKs install side-by-side with isolated Tailscale state, OAuth tokens, pairing codes, and preferences.
- **Version:** `0.7.2-vd7` (`versionCode: 14`, MCP `serverInfo.version: "0.7.2-vd7"`).

### Prerequisites
- **Real-screen mode:** Same as upstream — no PC, no root, no Shizuku required.
- **Virtual display mode:** [Shizuku](https://shizuku.rikka.app/) v11+ (verified with Shizuku 13.6 in Wireless ADB mode on Honor WIN RT / Android 16). Grant Shizuku permission inside DroidPod-VD's Home card; DroidPod binds an isolated `shell`-uid `VdUserService` (`:vd` process) exposing only virtual display management, launcher-validated app start, frame capture, and input injection (no arbitrary shell execution). If Shizuku is stopped or unavailable, virtual display tools fail cleanly (`shizuku_not_running` / `shizuku_unauthorized` / `shizuku_not_bound`) without disrupting real-screen tools or the MCP server.
- **Building from source:** `android-app/build.sh` automatically downloads the Shizuku-API 13.1.5 AAR dependencies (`dev.rikka.shizuku:{api,provider,aidl,shared}`) from Maven Central into `third_party/shizuku/` and verifies their SHA-256 checksums if they are not already present.

### MCP Tool Inventory (16 Tools)
- **13 Upstream Real-Screen Tools (unchanged default behavior):** `phone_status`, `phone_get_tree`, `phone_screenshot`, `phone_click`, `phone_type`, `phone_scroll`, `phone_wait`, `phone_global_action`, `phone_list_apps`, `phone_open_app`, `phone_open_url`, `phone_notifications`, `phone_reply_notification`.
  - Five tools (`phone_get_tree`, `phone_screenshot`, `phone_click`, `phone_scroll`, `phone_global_action`) accept an optional `display_id` integer: omitted or `0` targets the real screen (identical to upstream); `-1` targets the active virtual display; a positive integer targets that specific virtual display ID.
  - `phone_status` additionally reports `accessibility_connected` and `wake_lock_held`.
- **3 Virtual Display Tools:**
  - `phone_virtual_display_start` (`phone:control`): Create/recreate a background virtual display (`width`, `height`, `dpi`, optional `package`, optional `idle_timeout_minutes` default `30`, `0`–`1440`).
  - `phone_virtual_display_stop` (`phone:control`): Release the active virtual display and frame buffer (allowed even while locked).
  - `phone_virtual_display_status` (`phone:read`): Report Shizuku state, `accessibility_connected`, `wake_lock_held`, `real_screen_locked`, idle timeout remaining seconds, and active virtual display metadata.

### Security & Keep-Alive Policies
- **Sensitive App Guard on virtual displays:** Reuses `SensitiveApps` and DroidPod's own-UI protection. Blocks launching sensitive apps (`blocked_app`) or DroidPod itself (`protected_ui`) on virtual displays, re-checks the live top package on every read/input/capture, omits sensitive `top_activity`, and auto-stops if a launch immediately redirects into a sensitive app.
- **Lock-screen gate:** While the real screen is locked (`KeyguardManager.isKeyguardLocked()`), `phone_virtual_display_start` and all virtual display read/input tools refuse with `error_code: "device_locked"` without waking or unlocking the screen. `phone_virtual_display_status` (reporting `real_screen_locked: true`) and `phone_virtual_display_stop` remain allowed.
- **Idle timeout & Pause/Revoke:** Virtual displays automatically stop after `idle_timeout_minutes` (default 30 min) of inactivity, and stop immediately on **Pause**, **Revoke All**, or service shutdown.
- **Accessibility keep-alive & visibility:** Tracks `onServiceConnected` / `onUnbind` / `onDestroy` in `BridgeState`, reports `accessibility_connected` in both `phone_status` and `phone_virtual_display_status`, fails explicitly with `accessibility_disabled` + Settings recovery hint, raises a heads-up notification on disconnect, and shows live status + a 1-tap **Accessibility Settings** button on the Home status card.
- **Screen-off reachability (conditional WakeLock):** `BridgeService` (`foregroundServiceType="specialUse"`) holds a `PARTIAL_WAKE_LOCK` (never `ACQUIRE_CAUSES_WAKEUP`) and low-latency `WifiLock` only while a virtual display is active, an MCP event stream is open, or authenticated MCP activity occurred within the last 10 minutes — releasing automatically when idle or paused to minimize standby battery drain. Power/Doze/screen-on receivers trigger `tsfunnel` magicsock rebinds, and `tsfunnel`'s watchdog polls every 15s / rebinds after 30s offline. Upstream's **Keep screen on while controlling** (`ControlScreenHold`, `SCREEN_BRIGHT_WAKE_LOCK` up to 30s on unlocked physical screens) remains enabled for real-screen inputs while off-screen virtual display requests never wake or hold the physical display.

### Fork-Specific Known Limitations
- **OEM background restrictions (screen-off keep-alive):** Even with `specialUse` foreground service and conditional `PARTIAL_WAKE_LOCK`, aggressive OEM power managers (such as Honor MagicOS / Huawei EMUI / MIUI / ColorOS) may freeze or throttle background processes unless you configure:
  1. Battery optimization -> **Unrestricted / Don't optimize** (`设置 > 应用 > 应用管理 > DroidPod > 耗电详情/应用启动管理 > 关闭自动管理，开启允许自启动、允许关联启动、允许后台活动`).
  2. Recent tasks lock (pull down DroidPod in Recents to lock it in memory).
- **Accessibility service rebind limit:** Android's SDK does not expose an `AccessibilityService.requestRebind()` API (only `AccessibilityManagerService` can bind it). If the OS unbinds the accessibility service, DroidPod detects it immediately and surfaces a 1-tap shortcut to `Settings > Accessibility` (toggle off and back on if Android still shows it enabled).
- **Shizuku restart after reboot / manual stop:** Shizuku in Wireless ADB mode does not survive a full phone reboot and must be restarted by the user in the Shizuku app. Once Shizuku is running again, DroidPod automatically rebinds `VdUserService` on the next virtual display call without restarting DroidPod.

## What can it do?

Try these prompts with a paired agent. The examples depend on the apps and accounts on your phone.

| Ask your agent | What happens on Android |
| --- | --- |
| “What did I miss while I was away?” | The agent reads recent notifications and summarizes them. |
| “Reply to Mina that I’ll be ten minutes late.” | It uses the notification’s inline reply if the app offers one. |
| “Find tonight’s reservation and send the address to Family.” | It reads the booking, switches to the chat app and sends the details. |
| “Compare the two coupons and show me the total before I order.” | It checks the cart and reports the discounted price. |
| “Which calendar apps are installed?” | It searches the list of launchable apps without opening them. |

For event-driven workflows, a [notification webhook](docs/webhook.md) can forward new alerts
from selected apps to your own endpoint.

## Why DroidPod?

DroidPod runs the MCP server on the phone itself. You can leave the phone on Wi-Fi
and turn off your computer.

| | Desktop agent using ADB over USB | DroidPod |
| --- | --- | --- |
| Where the phone connection runs | On a connected computer | Inside the Android app |
| Setup on the phone | Enable USB debugging and authorize the computer | Grant Accessibility and notification access |
| How the agent connects | Through the computer’s ADB tools | Over HTTPS with MCP and OAuth |
| How to stop access | Disconnect USB or revoke debugging authorization | Tap **Pause** or **Revoke All** |

## Quick start

Use a **spare arm64 phone running Android 9 or newer**, a [Tailscale account](https://tailscale.com)
and a client that supports remote MCP over Streamable HTTP with OAuth.

> **Early release.** So far, device testing covers one POCO X3 Pro running Android 17.
> Review [what an agent can access](#security-and-privacy) before pairing.

<p align="center">
  <a href="https://hyunseob.github.io/droidpod/install.html"><img src="docs/assets/install-qr.png" width="164" alt="Scan on Android to install DroidPod"></a><br>
  <strong>Scan on Android to install</strong> · <a href="https://github.com/HyunSeob/droidpod/releases/latest">GitHub Releases</a>
</p>

1. **Install the APK.** Scan the QR code or open [Install & connect](https://hyunseob.github.io/droidpod/install.html)
   on the phone. You can also [download the APK and checksums](https://github.com/HyunSeob/droidpod/releases/latest).
2. **Complete the in-app checks.** Allow notifications, Accessibility and notification access,
   then exempt DroidPod from battery optimization. On Android 13+, you may need
   **App info → ⋮ → Allow restricted settings** first.
3. **Sign in to Tailscale.** Enable MagicDNS and HTTPS certificates. For a cloud connector,
   also enable **Public Funnel** in your tailnet policy. If the client runs inside your tailnet,
   choose **Tailnet Only** to keep the endpoint private. Wait for **LIVE**.
4. **Pair your agent.** Add the phone’s **MCP URL** to your client as a remote connector.
   Review the requested permissions and enter the six-digit code only on the DroidPod
   consent page at the same HTTPS host as the MCP URL. **Never paste the pairing code into chat.**
5. **Check the connection.** Ask the agent to call `phone_status`. If you granted control,
   unlock the phone and try the following prompt.

> Open Calculator on my phone, calculate 123 × 456 and read back the result.

You should see **56,088**. For Tailscale policy examples, client-specific instructions
and help with blocked callbacks, see the [full setup guide](docs/setup.md).

<details>
<summary>Have your agent walk you through setup</summary>

Paste this into a chat that can read [the agent setup guide](docs/agent-setup.md).

```text
Read https://raw.githubusercontent.com/HyunSeob/droidpod/main/docs/agent-setup.md and guide me through DroidPod setup one step at a time. I’ll enter the pairing code only on the consent page. Verify the connection with phone_status.
```

</details>

**Already connected?** Install the optional [DroidPod skill](SKILL.md) in your agent’s skills directory as `droidpod/SKILL.md` for screen navigation, inline replies and recovery from interrupted actions.

## Screenshots

<p align="center">
  <img src="docs/screenshots/droidpod-live.png" width="240" alt="DroidPod Home: Live status banner, Pause control, 6-digit pairing code, Device and Tailnet labels, MCP URL, prompt buttons, connected clients, Sensitive App Guard and Control indicator">
  &nbsp;&nbsp;
  <img src="docs/screenshots/droidpod-settings.png" width="240" alt="DroidPod Settings: Public Funnel vs Tailnet Only switch, Tailscale hostname, and Notification webhook configuration">
  &nbsp;&nbsp;
  <img src="docs/screenshots/oauth-consent.png" width="240" alt="Browser OAuth consent page asking for the 6-digit pairing code">
</p>

## How it works

```text
Remote MCP client
       │  HTTPS · OAuth 2.0
       ▼
Public Funnel or Tailnet Only
       │
       ▼
Android phone
  ├── Embedded Go server     Tailscale, TLS, OAuth and MCP
  └── Android services       Screen reading, taps, typing and notifications
```

TLS terminates on the phone. The embedded server passes requests to Android over an
authenticated, encrypted local connection. The agent normally reads a compact text tree
and can request a screenshot when it needs visual context.

[See the architecture and build instructions](docs/development.md)

## Security and privacy

- **Use a dedicated phone.** An agent with control access can read messages, operate apps
  and send replies. Keep only accounts you are willing to share with the agent on that device.
  Text in apps and notifications can also mislead an agent.
- **Check the consent page.** Read-only access includes screens and notifications.
  Control access also allows actions such as tapping, typing and sending messages.
- **Choose who can connect.** Public Funnel is the default and exposes the endpoint to the
  internet. Tailnet Only limits connections to your tailnet. Both require OAuth for MCP access.
- **Keep screen on while controlling** is on by default in **Settings**. Each control action can
  hold an already unlocked display on for up to 30 seconds. Only a successful input renews
  the timer; reads and failed inputs do not. **Pause**, revoking access, screen-off, or a
  protected app appearing in any window releases the hold. This does not unlock the phone
  or change the system timeout.
- **Stop access from the phone.** **Pause** blocks requests across restarts.
  **Revoke All** removes paired clients and invalidates their tokens.
- **Know the guard’s limits.** Sensitive App Guard blocks known banking, authentication
  and password manager apps by default. It cannot identify a banking website in a browser.
- **Webhooks are optional.** Enabling one sends notification content to the destination you configure.

## Documentation

| Guide | Contents |
| --- | --- |
| [Setup and troubleshooting](docs/setup.md) | Permissions, Tailscale policy, client setup and Device Flow |
| [MCP tools](docs/tools.md) | All 13 tools, screen trees, action results and safety checks |
| [Notification webhook](docs/webhook.md) | App filters, payloads and signature verification |
| [Security and privacy](docs/security.md) | OAuth scopes, pairing, token lifetime and data protection |
| [Development](docs/development.md) | Architecture, tests, APK builds, signing and releases |
| [Agent setup guide](docs/agent-setup.md) | Walk a user through pairing and verify the connection |
| [DroidPod skill](SKILL.md) | Operate a connected phone, verify results and recover from errors |

## Known limitations

- DroidPod cannot unlock your phone. Waking the display depends on the device.
- Screenshots require Android 11 or newer. Android versions below 17 are untested.
- Some manufacturers restrict background services even after battery optimization is disabled.
- Webhook deliveries are not retried.

See [tested devices](docs/setup.md#tested-on) and [other limitations](docs/setup.md#known-limitations).

## Contributing

Reports from other phones are especially useful. [Open an issue](https://github.com/HyunSeob/droidpod/issues)
with the device model, Android version, network mode and steps to reproduce the problem.
Remove pairing codes, tokens and private notification content before sharing logs or screenshots.

Translations of the Android app UI, OAuth consent pages, and website are also welcome — see [TRANSLATING.md](TRANSLATING.md).

Please report vulnerabilities through a private GitHub security advisory, as described in [SECURITY.md](SECURITY.md).

MCP Registry: `io.github.HyunSeob/droidpod`

[![HyunSeob/droidpod MCP server](https://glama.ai/mcp/servers/HyunSeob/droidpod/badges/score.svg)](https://glama.ai/mcp/servers/HyunSeob/droidpod)

## License

[MIT](LICENSE) © 2026 HyunSeob

DroidPod embeds [Tailscale](https://github.com/tailscale/tailscale) (BSD-3-Clause) and uses [Shizuku-API 13.1.5](https://github.com/RikkaApps/Shizuku-API) ([MIT](third_party/shizuku/LICENSE)). It is not affiliated
with or endorsed by Tailscale Inc., Anthropic, OpenAI, Meta, xAI or Kakao. Product names mentioned in this
repository are trademarks of their respective owners.
