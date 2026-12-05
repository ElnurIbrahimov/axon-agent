# The web companion

Enable Settings -> Web server and open the printed address from any device on the same
network (or ditch the network entirely: `localhostOnly` binds loopback and pairs with
`adb forward tcp:8080 tcp:8080`). The web UI is the same chat client the phone app is,
served by the phone itself.

## What it does

- **Pair without typing the password.** Settings -> Web server -> **Pair a browser** shows a
  six-digit single-use code (valid two minutes; three wrong guesses cancel it). The browser
  sign-in screen has a matching *pairing code* mode and, on success, receives its own named,
  revocable session - no shared password on the client device.
- **Sees the phone live.** Every conversation row reports `isGenerating`, so the sidebar
  shows which chats are streaming right now; the per-conversation SSE stream carries
  `snapshot` / `node_update` / `error` events, so a generation started on the phone
  renders token by token in the browser - continue the same conversation from the
  desktop without touching the phone. A dropped stream reconnects with bounded exponential
  backoff (5 attempts by default in the helper, 6 in the conversation view, 500 ms → 8 s)
  and resumes with `Last-Event-ID`; a clean server close is treated as intentional and is
  not reconnected.
- **Full conversation surface**: list/search/rename/pin/move/folders, send, stop,
  regenerate, edit, fork, delete, node selection, tool approvals.
- **Installable (PWA).** Chrome/Edge: address bar -> Install app. iOS Safari: Share ->
  Add to Home Screen. The manifest carries name, icons (incl. maskable) and standalone
  display; the service worker exists for installability and **never caches a single
  request** - the app streams live phone state and a cache could only show stale lies.

## Security posture

- Same-origin only: the SPA is served by the same Ktor server that hosts `/api`, and no
  CORS grants are configured; the vite dev server proxies `/api` server-side.
- **Auth** is the web password -> 24h JWT (`POST /api/auth/token`), or the phone-displayed
  **pairing code** -> the same JWT (`POST /api/auth/pair`; single-use, two minutes, three
  guesses). Every login/pairing creates a named **session** (browser + OS derived from the
  User-Agent, created/last-seen times); the JWT carries its id, so Settings -> Web server
  lists the connected browsers and can revoke one without signing the others out. The bearer
  token lives in `localStorage`; the same JWT is also set as an `HttpOnly; SameSite=Strict`
  cookie that authorizes GET/HEAD requests under `/api/files/` and `/api/assets/` only - the
  images and downloads a browser loads without script (every other read, the event stream
  included, sends the bearer header; mutations need it too, and a cross-site form cannot set it). Signing out calls `POST /api/auth/revoke`, which
  rotates the server's token salt (every outstanding JWT stops verifying; the salt is created at
  the first server start, so the signing key is never the password hash alone), drops every named
  session and expires the cookie; the UI clears its local token even when the revoke request
  fails (offline logout).
- **Transport is cleartext HTTP in LAN mode.** The server binds loopback by default;
  `localhostOnly` + `adb forward` keeps traffic on the loopback/USB path. LAN mode listens on
  the phone's Wi-Fi (or hotspot, or Ethernet) IPv4 address only, never on mobile data or a VPN,
  restarts on the new address when Wi-Fi changes it, and refuses to start without Wi-Fi. It is
  plain HTTP, so the password and bearer token travel in the clear: anyone who can sniff
  the network (hostile Wi-Fi, a shared LAN) can read and replay them until the TTL
  expires. Use loopback mode on networks you do not control. A TLS listener with a pinned
  self-signed certificate is planned, not shipped.
- Auth is evaluated per request, so changing the password (or revoking) takes effect
  immediately; failed logins are throttled per-IP with a constant-time compare.
- **Destructive actions need the phone.** Deleting a file or conversation, changing MCP
  reach, and any other route marked destructive answers `428` with a confirmation id: the
  phone posts an Approve/Deny notification, and only a replay carrying the single-use
  `X-Device-Confirmation` header (approved, within two minutes) executes. Denying is
  final; a browser cannot approve its own request. `scope:"always"` tool approvals (a
  standing grant) are refused over the web entirely.
- Incognito conversations are hidden from every web read surface, and conversation search
  is scoped to the active assistant (the browser search box cannot reach other
  assistants' chats).
- PWA installability: browsers only offer installation in a secure context, so the
  manifest/service-worker install path works on `localhost` (the `adb forward` route) and
  not on a plain `http://192.168.x.x:8080` LAN address. The service worker never caches a
  request - it exists for installability only.
- Files routes, folder routes and external automation stay behind the same auth wall
  as the rest of the API.

## Building

The web client is React Router (v7) under `web-ui/`; the server is the `:web` Gradle
module (Ktor) with the built client landing in `web/src/main/resources/static`
(gitignored build output - it ships inside the APK).

```
cd web-ui
pnpm install
pnpm build     # react-router build && copies build/client -> :web static resources
```

Run `pnpm build` before `assembleFullRelease`/`assembleFullDebug` so the APK embeds the current
client. `pnpm typecheck` is the type gate.

## Where things live

- Server module: `web/src/main/java/me/rerere/rikkahub/web/Entry.kt` (CIO engine, SPA
  serving, SSE install) + `app/.../web/` routes (auth, conversations, events, files).
- Client: `web-ui/app/routes/` (home, conversations), `web-ui/app/components/`
  (sidebar, chat input with stop, message parts), PWA assets in `web-ui/public/`.
