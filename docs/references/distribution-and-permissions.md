# Distribution and permissions

**Audit reference:** 2026-10-18 P1.5.8. This document states the fork's distribution posture
and why every sensitive Android capability is declared. It is the user-facing answer to
"what is this app allowed to do, and why".

## Distribution posture: sideload-only

RikkaHub Agent (this fork) is **sideload-only**:

- The only supported install channels are a signed APK from the project's release page and a
  locally-built APK. There is no Play Store, F-Droid, or other store listing.
- This is deliberate, not a temporary gap. The app's core value is *agentic control of the
  device*: reading SMS/notifications/call log, accessibility-driven screen reading, Termux /
  ADB-shell automation, all-files access for the file tools, and a LAN web companion. Those
  capabilities would require Play policy declarations, security-review cycles, and in several
  cases are outright ineligible for Play distribution. Shipping the same feature set through
  a store would mean deleting the features; we document the permissions instead of hiding
  them.
- Consequence for users: sideloaded apps must be updated manually, and the device will show
  "unknown source" install prompts. The release is signed with a stable keystore so updates
  can be verified against it.
- **`foss` product flavor (shipped as a build variant).** It drops the SMS / call-log /
  all-files permissions and removes the accessibility service from the merged manifest
  (`app/src/foss/AndroidManifest.xml`), so those capabilities fail closed at the runtime
  permission check instead of asking for grants the build cannot receive. The flavor uses
  its own `applicationId` suffix (`.foss`) so it can coexist with the full build.
  Build it with `:app:assembleFossDebug` / `:app:assembleFossRelease` (the default full
  variant is `Full`, e.g. `:app:assembleFullRelease`; CI and `tools/*.sh` use the Full
  names). Contacts, camera, microphone, location, calendar, notifications and the local web
  server stay — they are core chat/agent features.
- Without the foss variant, users who do not want those capabilities should not grant the
  runtime permissions (the tools fail closed when the permission is absent) and should
  leave the accessibility service disabled.

## Permission inventory (from `app/src/main/AndroidManifest.xml`)

Each entry: what the app manifests, which feature consumes it, and the user-visible control.
Runtime-grantable permissions are requested only when the user opens the corresponding
feature; denying one degrades that feature, it does not crash the app.

### Network & connectivity

- `INTERNET`, `ACCESS_NETWORK_STATE` — provider calls, search, downloads; network-change
  monitor. No runtime prompt.
- `ACCESS_WIFI_STATE`, `CHANGE_WIFI_MULTICAST_STATE`, `ACCESS_LOCAL_NETWORK` (Android 17 /
  API 37 local-network gate) — the LAN web companion server and LAN MCP servers. The web
  companion's LAN mode is **HTTPS** with a self-signed certificate made on the phone (its
  SHA-256 fingerprint is shown in Settings -> Web server, to compare with the browser's
  warning); loopback mode stays plain HTTP on the phone and the USB cable. See the
  web-companion security section.
- `NFC` — NFC read/write tool. Runtime prompt.
- `BLUETOOTH_CONNECT` — Bluetooth-connected/disconnected workflow triggers. Runtime prompt.

### Background execution

- `FOREGROUND_SERVICE` + `FOREGROUND_SERVICE_DATA_SYNC` — promotes long cron/workflow runs to
  a foreground worker (Android 12+ refuses background promotion otherwise). Persistent
  notification while running.
- `FOREGROUND_SERVICE_SPECIAL_USE` — web-server lifecycle service.
- `FOREGROUND_SERVICE_MEDIA_PLAYBACK`, `FOREGROUND_SERVICE_MICROPHONE` — media playback and
  voice input during an active session.
- `RECEIVE_BOOT_COMPLETED` — re-arms cron jobs after reboot. No runtime prompt.
- `SCHEDULE_EXACT_ALARM` — one-shot "at time X" scheduled jobs arm an exact alarm so Doze
  cannot slide a user-requested reminder by hours; periodic jobs stay on WorkManager.
  Controlled in Settings ("Alarms & reminders" system switch).
- `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` — optional prompt for reliable long cron runs.
- `WAKE_LOCK` — bounded partial wake locks for background runs.
- `POST_NOTIFICATIONS`, `POST_PROMOTED_NOTIFICATIONS` — run notifications, approval prompts,
  completion notices. Runtime prompt.
- `VIBRATE` — notification/approval feedback.

### Content access (the sensitive set)

- `READ_SMS` / `RECORD_AUDIO` / `CAMERA` / `READ_CONTACTS` / `READ_CALL_LOG` / `READ_CALENDAR`
  / `WRITE_CALENDAR` — SMS tools, voice input/STT, camera shortcut & vision, contacts tools,
  call-log tools, calendar tools. Each runtime-prompted at first use; each tool fails closed
  when its permission is denied.
- `ACCESS_FINE_LOCATION` / `ACCESS_COARSE_LOCATION` / `ACCESS_BACKGROUND_LOCATION` — location
  tools and geofence workflow triggers (background location is required by geofences).
- `MANAGE_EXTERNAL_STORAGE` — `list_files` / `find_files` / `read_file` / `write_file` over
  user-visible storage. Granted through the system "All files access" settings screen.
- `QUERY_ALL_PACKAGES` — app-launching and app-info tools need to enumerate installed apps.
- `PACKAGE_USAGE_STATS` — app usage / "what am I looking at" tools; user grants in system
  usage-access settings.
- `READ_PHONE_STATE` — call-state awareness for call-related automation.
- `READ_MEDIA_IMAGES` / `READ_MEDIA_VISUAL_USER_SELECTED` (Android 14+ partial access) /
  `READ_EXTERNAL_STORAGE` (Android 12 and older only) — the recent-photos strip at the top of
  the composer's "+" sheet. Asked when he taps "Show recent photos"; without it the strip is a
  single tile and the system photo picker still works.

### Device control

- `SYSTEM_ALERT_WINDOW` — overlay during agent turns (visible indicator + quick return).
  Runtime prompt.
- `WRITE_SETTINGS` — settings tools (brightness, etc.). System settings screen grant.
- `ACCESS_NOTIFICATION_POLICY` — DND / ringer tools. System notification-access grant.
- `USE_BIOMETRIC` — approval of sensitive actions; no biometric data leaves the device.
- `SET_WALLPAPER` — wallpaper tool.
- `com.android.alarm.permission.SET_ALARM` — `set_alarm` / `set_timer` hand an alarm or a timer to
  the clock app (install-time, no prompt).
- `SEND_SMS` — SMS send tool (explicit per-call approval; never auto-approved).
- Accessibility service (`RikkaHubAccessibilityService`, declared separately) — screen
  reading/actions. Disabled by default; the user enables it in system Accessibility settings
  and must accept the OS warning. Screen-read `Always Allow` grants are scoped to the current
  foreground package and expire after 8 hours.

### Third-party keys / integrations (declared to interoperate, no data is collected by us)

- `com.termux.permission.RUN_COMMAND` — Termux command execution (the user installs Termux).
- `dev.patrickgold.florisboard.permission.AGENT_KEYBOARD_API` — Florisboard agent-keyboard API.
- `moe.shizuku.manager.permission.API_V23` — Shizuku shell automation (the user installs
  Shizuku and grants it).

## Play policy position

If the app were ever submitted to Play, the following would each require a declaration and
manual review, and some are ineligible: `READ_SMS`/`SEND_SMS`, `READ_CALL_LOG`,
`MANAGE_EXTERNAL_STORAGE`, accessibility-service use, `QUERY_ALL_PACKAGES`,
`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, and `POST_NOTIFICATIONS`/exact alarms. The app also
*ships* an MCP client and arbitrary-JS tooling, which Play's AI/agent policy does not yet
cover. The project therefore stays sideload-only and states this openly instead of
maintaining a store-facing feature subset.

## Supply chain notes (audit P1.5.7)

- **Mermaid**: the web workbench draws diagrams with the Mermaid build the APK already ships
  for the app's own diagram view (`app/src/main/assets/html/mermaid.min.js`), served by the
  phone at `/vendor/mermaid.min.js`; nothing is imported from a CDN for it any more. The web
  UI's own script policy has no `esm.sh` exception and no `'unsafe-inline'` (its inline
  start-up scripts are allowed by hash). Pages the AI writes may still load libraries from
  `esm.sh`, but only inside the preview page (`/preview.html`), which the server always serves
  as an origin-less sandbox: code there cannot read the sign-in token or cookies, and its policy
  allows it no requests to the phone's API. See the web-companion security section.
- **Conditional headers**: the `ktor-server-conditional-headers` dependency was declared but
  never installed; the web server now installs it (ETag/Last-Modified revalidation for static
  assets) instead of carrying a dead dependency.
- **mDNS**: the app does not advertise via mDNS/NsdManager at all (no service-discovery
  advertisement exists in the codebase); when the web companion gains discovery it must be
  opt-in, because an mDNS advertisement tells the whole LAN that the server exists.

## Reporting security issues

See `SECURITY.md` in the repository root for the disclosure process. This app can be given
far-reaching device control; treat any prompt-injection path, approval bypass, or unapproved
egress as a security bug.
