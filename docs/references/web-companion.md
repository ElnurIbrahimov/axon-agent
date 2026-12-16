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
  desktop without touching the phone. Every stream event carries its sequence number as the
  SSE `id`. The phone sends a heartbeat every second on the chat stream and every 5 s on the
  shared `/api/events` stream; a connection that brings nothing for 5 s (chat) or 20 s (events)
  counts as dropped, since a half-dead connection neither errors nor ends. A dropped stream
  reconnects with bounded exponential backoff (6 attempts in the conversation view, 500 ms
  doubling to 8 s; the events stream keeps trying, 1 s doubling to 30 s) while a
  **Reconnecting…** bar shows under the header; the server answers every (re)connect with a
  fresh `snapshot`, so nothing missed is lost (the last `id` goes back as `Last-Event-ID`, but
  the server does not replay from it). When the chat stream's retries run out, or the phone
  closes it, the bar says the connection is lost and offers **Retry**. A 401 is not retried:
  the bar says **Signed out**, the sign-in form opens, and the events stream waits until this
  browser signs in (in any tab).
- **Light streams.** The chat stream sends at most about ten updates a second, one `node_update`
  per node that changed: crew members replying side by side no longer resend the whole chat
  (a `snapshot` only when a node goes or the chat's own fields change). The events stream sends
  the settings whole once per connection, then only the sections that changed
  (`settings_patch`). Tabs share one events connection (Web Locks + BroadcastChannel; each tab
  used to hold two streams of the browser's six per host): one tab connects and passes the events
  to the others, and the next tab takes over when it closes, is frozen, or goes quiet in the
  background for 15 s (it sends a beat every 5 s; a visible tab steals the lock). A tab shows only
  events fetched with its own sign-in, and signing out in any tab stops the connection. The
  browser's own assistant pick is read before the first connection, so a page load connects once
  (a pick deleted on the phone falls back to the phone's assistant).
- **No silent failures.** Every action that fails says so in a toast; the phone's coded refusals
  read as sentences (`approve_in_app`: approve it in the app on the phone; `not_pending`: the
  tool call is no longer waiting; `generation_in_progress`: stop the reply first). A
  destructive action waiting for the phone shows **Approve on your phone…** with **Cancel**.
- **Works in a phone's browser.** Confirms and names (delete, rename, new folder, sign out
  everywhere) ask in the page's own dialogs, not `window.confirm` / `window.prompt`. On iOS the
  page keeps clear of the notch and the home indicator (`viewport-fit=cover` + safe-area
  padding). A file over 20 MB, or files over 64 MB in all (the phone's limits), are refused before
  they are sent, and an upload gets a timeout sized for it (a minute plus 10 s a megabyte) instead
  of the 30 s of other requests.
- **Full conversation surface**: list/search/rename/pin/move/folders, send, stop,
  regenerate, edit, fork, delete, node selection, tool approvals. As in the app, editing a
  question regenerates its answer, while editing a reply only corrects it.
- **The chat reads as it does on the phone.** A message the app wrote itself (a job's task, a
  helper's brief or results) is hidden by the phone's own rule, decided on the phone
  (`hiddenInChat` on each message; `data/model/ChatVisibility.kt`). Under a reply: the plan and
  reflection cards, "N memories used", the notes sent while it worked, its translation, the stop
  marker in the phone's words, and its cost (in the token line; the chat's total sits in the
  header from a cent, "~" when worked out from list prices, and counts what the chat's sub-agents
  spent, from `GET /api/conversations/{id}/child-cost`). Tapping "N memories used" lists those
  memories (`GET /api/conversations/{id}/messages/{messageId}/memories`; read-only here). Each
  Daily brief opens with "Daily brief · <day>" in place of its hidden turn. **More actions → Add
  favorite / Remove favorite** stars a message as the app's sheet does.
- **Typing while a reply runs.** The round button stays Stop. Typed text gets **Send into the
  running task** (steer: read at the reply's next step, or the answer "no, do this instead" to a
  step waiting for approval; with nothing running it is sent as a message) and **Send after this
  reply** (queued; Enter does the same). Either way the turn stays the browser's (no YOLO), also
  when the note lands after the reply's last step and goes out as a message of its own, and when he
  types on the phone while a queued browser message waits. What waits shows above the composer as
  on the phone, with **Remove** and **Resume sending**.
- **A chat's own model, a browser's own assistant.** The model picker sets the open chat's model
  only (`POST /api/conversations/{id}/model`), never the assistant's default; on a new chat the
  pick goes with its first message (a pick deleted or switched off meanwhile shows as gone, and
  the chat starts on the default). Picking an assistant in the browser is kept in that browser
  and no longer switches the phone's: lists, folders, search and the events stream take
  `?assistantId=`, and a new chat starts under it.
- **Allow in this chat.** An approval card offers the standing grant the phone's card offers for
  that call (this chat, this task, or one host for the task; none where the card has none). The
  phone confirms it; a grant the card would not offer is refused (`409 no_chat_grant`).
- **Crew chats** ([crew.md](crew.md)). The side panel lists them in their own **Crew** section,
  across assistants, as the phone does (`GET /api/conversations/crew`; the unfiled list leaves them
  out). Each member's message shows its name and face; his reply to one member, a whisper and who
  alone sees it, "Rex passed", "Vera agrees" (the folded near-copy opens from it, hidden by the
  phone's own rule, `foldedCopy`), a split, a changed mind and a crew task's proof row read as on
  the phone, and the crew-task card with its items sits above the composer (also in a 1:1 chat with
  a lead). `@` offers the crew chat's members and `@everyone` (a 1:1 chat: the lead's crew), and
  **To…** replies to one member, whispers to it, or asks to **Hear X out**. The phone's crew actions
  work here too: the task card's **Carry on** and **End task**, a split card's **Go with X** / **Let
  them settle it** (the card closes on the phone too), and **Run as crew task** under a proposal.
  Only members still in the chat are offered to go with or reply to, and the server refuses one who
  has left (`409`), as the phone offers its roster only. A crew member is a hidden assistant: the
  pickers leave it out, the server refuses it as a scope and in the assistant settings routes, and
  the browser gets its name and face only, never its prompt, model or lessons.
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
  included, sends the bearer header; mutations need it too, and a cross-site form cannot set it).
  The sign-out button opens **Devices**: the browsers signed in to the phone (this one marked),
  each of the others with its own **Sign out** (`POST /api/auth/sessions/{id}/revoke`).
  A live stream re-checks the sign-in it was opened with on every heartbeat: once a browser is
  signed out (alone or with every other one) or the password changes, its open streams get a
  `signed_out` event and end within a heartbeat, instead of streaming on until it reloads.
  **Sign out of this browser** calls `POST /api/auth/logout`, which ends only this browser's
  session and expires its cookie; every other browser stays signed in. A sign-in from before
  per-browser sessions names none, so the phone cannot end it alone: the answer says so
  (`sessionEnded: false`) and the page tells him it stays valid until it expires (said by the page
  that loads after the sign-out, so the reload does not take it away). **Sign out everywhere**
  calls `POST /api/auth/revoke`, which rotates the server's token salt (every outstanding JWT
  stops verifying; the salt is created at the first server start, so the signing key is never
  the password hash alone), drops every named session and expires the cookie. Either way the UI
  clears its local token even when the request fails or the phone does not answer within 5 s
  (offline logout).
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
- Request bodies are read with a cap (8 KB on the sign-in routes, 4 MB elsewhere; more is a
  `413`), and a body that is not valid JSON for its route is a `400`. Only the body decode
  turns a parse failure into a `400`; any other failure stays a logged `500`. The guard
  `tools/check-web-bounded-receive.mjs` fails on a route that reads a body with Ktor's own
  unbounded `call.receive…`.
- **Destructive actions need the phone.** Deleting a file or conversation, changing MCP
  reach, and any other route marked destructive answers `428` with a confirmation id: the
  phone posts an Approve/Deny notification, and only a replay carrying the single-use
  `X-Device-Confirmation` header (approved, within two minutes) executes. Denying is
  final; a browser cannot approve its own request. One exception: removing a draft attachment
  you just uploaded needs no tap when this browser's session uploaded it (since the server
  started), it is under 24 hours old and nothing uses it, by the same definition Files → Clean
  uses (chats, settings, drafts, kept queued messages; a scan that fails asks the phone). The
  composer drops the attachment at once, before the delete is answered, so a Send cannot carry
  it. `scope:"always"` tool approvals (a
  standing grant) are refused over the web entirely.
- Incognito conversations are hidden from every web read surface, and conversation search
  is scoped to the active assistant (this browser's pick, else the phone's; the browser search
  box cannot reach other assistants' chats).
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
type gate (the Vite build does not typecheck). `pnpm test` runs the unit tests (vitest +
happy-dom + Testing Library, in `web-ui/tests/`): the SSE parser and reconnects, sign-in, the
phone-approval wait, action errors, Devices, the markdown sanitizer, and what B8b brought to
parity with the phone (hidden messages, cards and markers, queue and steer, the per-chat model
and per-browser assistant, Allow in this chat), and B8c's crew chats. The server's bodies are
zod schemas (`web-ui/app/types/schemas.ts`, the app's types are derived from them); the contract
fixtures in `web-ui/test/fixtures/contract/` are written by the Kotlin side from the real DTOs
(`WebContractFixturesTest`; run it with the environment variable `WEB_CONTRACT_WRITE=1` to rewrite
them) and parsed by the web's tests, and `WebRealServerTest` checks a real server's bodies against them.
`pnpm test:e2e` builds the app and runs the Playwright flows in `web-ui/e2e/` in Chromium against
`vite preview`, with `web-ui/e2e/mock-server.mjs` standing in for the phone (fixtures in
`web-ui/e2e/fixtures/`); run `pnpm exec playwright install chromium` once first. See `web-ui/README.md`.

## Where things live

- Server module: `web/src/main/java/me/rerere/rikkahub/web/Entry.kt` (CIO engine, SPA
  serving, SSE install) + `app/.../web/` routes (auth, conversations, events, files).
- Client: `web-ui/app/routes/` (home, conversations), `web-ui/app/components/`
  (sidebar, chat input with stop, message parts), PWA assets in `web-ui/public/`.
