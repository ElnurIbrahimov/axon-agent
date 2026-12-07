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
- **Transport is HTTPS in LAN mode.** `localhostOnly` + `adb forward` keeps traffic on the
  loopback/USB path (plain HTTP, which never leaves the phone and the cable). LAN mode listens
  on the phone's Wi-Fi (or hotspot, or Ethernet) IPv4 address only, never on mobile data or a
  VPN, restarts on the new address when Wi-Fi changes it, and refuses to start without Wi-Fi.
  Ktor's CIO engine cannot serve TLS, so in LAN mode the server itself listens on a loopback
  port and a TLS front (`app/.../web/WebTls.kt`) on the Wi-Fi address and the chosen port pipes
  each connection to it: TLS 1.2 or 1.3 only, a ten-second handshake limit, at most 64
  connections. Plain `http://` on the Wi-Fi port gets no answer. The front presents a
  self-signed EC P-256 certificate (CN=Axon Agent, ten years) made on the first LAN start and
  kept sealed with the device key in `no_backup/web_tls.enc`, so it is in no backup and no
  export; a keystore that cannot answer stops the start instead of minting a new certificate.
  The browser warns the first time: Settings -> Web server shows the certificate's SHA-256
  fingerprint (tap copies it), and the warning is safe to pass only when the browser's
  fingerprint is the same. The password, the bearer token and the session cookie (now also
  `Secure`) then travel encrypted, so someone listening on the network can no longer read and
  replay them. The front tells the server which real client each connection carries, so the
  login throttle still counts every browser separately. No HSTS is sent.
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
- PWA installability: browsers only offer installation in a secure context whose certificate
  they trust, and they refuse to register a service worker on a page with a certificate
  warning. So the manifest/service-worker install path works on `localhost` (the `adb forward`
  route); on the LAN `https://` address it works only on a computer where the phone's
  certificate has been installed as trusted. The service worker never caches a request - it
  exists for installability only.
- Files routes, folder routes and external automation stay behind the same auth wall
  as the rest of the API.
- **Content policy.** Every page of the web UI carries a strict `Content-Security-Policy`:
  scripts load only from the phone itself, plus the inline start-up scripts of `index.html`,
  allowed by their SHA-256 hashes (worked out from the built file when the server starts). There
  is no `'unsafe-inline'` and no CDN in `script-src`, so a script that slipped past the markdown
  sanitizer could not run and take the bearer token from `localStorage`. `'wasm-unsafe-eval'`
  lets the code highlighter compile its WebAssembly (it allows no eval and no inline script).
  Styles keep `'unsafe-inline'`.
- **Previews run in a sealed box.** The workbench shows AI-written HTML, SVG and Mermaid in an
  iframe of `/preview.html` (`web-ui/public/preview.html`), which receives the page by
  `postMessage` and writes it into itself. That path alone gets a looser policy (inline scripts,
  libraries from `https://esm.sh`), and the policy always starts with `sandbox allow-scripts`, so
  the page has an opaque origin even when opened on its own: it cannot read the web UI's token or
  cookies, its policy allows no `fetch`/XHR, it loads no images or fonts from the phone, and only
  the web UI may frame it. Mermaid comes from the copy the APK ships, at the ungated
  `/vendor/mermaid.min.js`.

## Building

The web client is React Router (v7) under `web-ui/`; the server is the `:web` Gradle
module (Ktor) with the built client landing in `web/src/main/resources/static`
(gitignored build output - it ships inside the APK).

```
cd web-ui
pnpm install
pnpm build     # react-router build && copies build/client -> :web static resources
```

You do not need to run these by hand before an APK build: every Gradle build of `:app` runs the
`:web` tasks `installWebUiDeps` (`pnpm install --frozen-lockfile`) and `buildWebUi`
(`pnpm run build`), so the APK always embeds the current client. pnpm is the only JavaScript
package manager the build uses: its version is the `packageManager` field of
`web-ui/package.json`, and `web-ui/pnpm-lock.yaml` is the lockfile. `pnpm typecheck` is the
type gate (the Vite build does not typecheck).

## Where things live

- Server module: `web/src/main/java/me/rerere/rikkahub/web/Entry.kt` (CIO engine, SPA
  serving, SSE install) + `app/.../web/` routes (auth, conversations, events, files).
- Client: `web-ui/app/routes/` (home, conversations), `web-ui/app/components/`
  (sidebar, chat input with stop, message parts), PWA assets in `web-ui/public/`.
