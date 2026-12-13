# Local hardening notes (`my-agent` branch)

This local fork of `rikkahub-agent` carries a remediation pass on top of upstream
`2.5.1` (branch releases run `2.6.x`-`2.8.x-myagent`; the live pin is `versionName`/`versionCode` in `app/build.gradle.kts`). The notes below document behavior
that differs from upstream, so future merges do not silently revert it.

## Security defaults

- **Web server binds loopback by default.** With no stored preference the
  `webServerLocalhostOnly` read-path resolves to `true`; only an explicit stored
  `false` opens it to the LAN.
- **Web auth**: HttpOnly same-origin session cookie; 24 h TTL with revoke;
  login throttled (per-client token bucket); `?access_token=` URLs are dead;
  **no CORS grants at all** (the SPA is served same-origin; the vite dev server
  proxies `/api` server-side). **Auth is mandatory** (security round): every
  server-start path provisions a password (generated when blank) and forces the
  gate on; the legacy toggle no longer bypasses it, and the cookie is accepted
  for GET/HEAD reads of `/api/files/` and `/api/assets/` only (media); everything
  else presents the bearer header. LAN mode listens on the Wi-Fi address only.
- **Web files routes** (`/api/files/path`, `/api/files/id`) serve an allowlist
  only: every file under `upload/`, `images/` and `videos/`, plus pictures
  (png, jpg, jpeg, webp, gif, bmp) under `workspace/` and
  `workspaces/<root>/files/`. Both the path as asked and the path it resolves
  to (links followed) must pass; anything else, including a new internal
  folder, is a 404. The shared credential deny-list (`datastore/`,
  `shared_prefs/`, `databases/`, `backups/`, any `*.preferences_pb` /
  `skill_secrets*`; segment match, case-insensitive) still applies inside the
  allowed folders. Scriptable MIME types are neutralized on download.
- **Request log** masks credential-shaped headers and body values (shared
  `SecretRedaction` — which also matches hyphenated vendor header names like
  `X-Auth` / `X-Hub-Signature` — plus form-urlencoded pairs when the content
  type is known).
- **Outbound fetch guards**: `SsrfGuard` for web fetch tools; Telegram and SSH
  uploads refuse paths inside the credential stores (`egressPathRefusal`);
  `set_wallpaper` runs the same path guard; `workspace_shell` /
  `workspace_run_background` pass through the hardline command guard.
- **Payload logging** in providers is gated behind `Logging.isDebugLoggingEnabled()`
  (release builds log metadata only); the flagged content logs (JS skills, OCR)
  are gated the same way, and release builds strip `Log.v/d/i` calls entirely via
  `app/proguard-rules.pro` (`assumenosideeffects`).

## Unattended (headless) execution policy

Runs fired without a human present — cron/scheduled jobs, workflow engine,
sub-agent dispatch, Telegram — refuse a strict tier of tools
(`UNATTENDED_FORBIDDEN`): termux, shizuku, ssh, workspace shell (security
round), taps/text entry, SMS/email intents, keystore signing, `run_js`, telegram
sends, notification reads, `download_file`, media generation, subagent/workflow/
job tools, external automation. The refusal uses the standard envelope and is
pinned by tests. Tools may additionally sit in `NO_ALWAYS_ALLOW` (per-call
consent even interactively); both tiers can overlap.

## Memory v1

- `memoryentity` carries `created_at` / `updated_at` / `last_used_at` /
  `source_conversation_id` (schema v32, auto-migrated; reconciler backfills on
  file restore). Agent-written memories (memory tool, post-turn extraction)
  stamp provenance; the memory screen shows "learned X ago · chat: title".
- **Bounded injection**: empty store injects nothing; otherwise at most 50
  entries / ~8 KB with a "showing K of N" suffix and stable `{id, content}`
  bytes; usage tracking updates the DB only, never the prompt.
- **Post-turn extraction is OFF by default** (assistant memory tab). When on:
  one cheap-model call per turn over the last exchange, strict-JSON output,
  0–3 items, 8–400 chars, no secrets; never runs in headless conversations.
  The model follows the compress-model pattern (`memoryExtractionModelId`,
  auto sentinel resolved against configured providers — no hardcoded names).
- **Dedup on insert**: normalized duplicates return the existing record.

## Backup & sync

- **Secrets are split from the default export**: `settings.json` is always
  masked; `secrets.json` is only written when the credentials toggle
  (default OFF) is enabled — so remote syncs are credential-free unless
  deliberately opted in.
- Remote sync endpoints must be explicit `http(s)://`; both providers prune to
  the newest 5 remote archives; failed uploads leave no plaintext zip.
- Eight non-secret datastore files are archived/restored (browser prefs, termux
  prefs, notification listener, external automation, local runtime, companion,
  chat drafts, tool-approval stats); `tool_approval`, `telegram_bot` and
  `video_gen` ride the credentials toggle. `BackupManager.BACKED_UP_STORE_FILES`
  / `CREDENTIAL_STORE_FILES` are the source of truth - update this list from them.
- A database-swapping restore writes a no-backup marker; the next start
  rebuilds the message search indexes.
- **Auto snapshots live under `noBackupFilesDir/backups/auto`** (security round;
  legacy `files/backups` copies are migrated best-effort and the `backups`
  segment is denied by the file tools, the egress tools and the web file server
  regardless). The archive carries a full Room-DB copy, which is why the
  location is guarded everywhere.
- **Untrusted archives are bounded**: stageRestore and BackupBrowser enforce
  100k entries / 1 GiB per entry / 2 GiB total and run `PRAGMA integrity_check`
  on a staged database before normalize/reconcile/Room open it.

## Security round (2026-09-30)

A deep review (three lens audits + verification) closed five findings; the
entries above carry the details. Also shipped in the round:

- `SecretRedaction` gained the hyphen-segmented matcher (`X-Auth` / `X-Key` /
  `X-Hub-Signature` / `PRIVATE-TOKEN`) so the backup payload, `/api/events` and
  the MCP header redactor can never disagree; bare structural keys (`auth`,
  `key`) are deliberately NOT segment-matched.
- The local-export checklist defaults to every item EXCEPT credentials.
- `android:allowBackup="false"` (the app has its own backup UI).
- Deferred / accepted (documented, not fixed): app-wide cleartext stays (LAN
  Ollama / LM Studio endpoints need it; a network-security-config cannot express
  arbitrary LAN IPs); `file_paths.xml` stays broad because `open_file` shares
  arbitrary sandbox paths by design; the general read-sensitive + write-network
  exfiltration rule remains future work.

## Prompt caching (Phase 11.4)

Prefix caching (DeepSeek context caching, OpenAI/Gemini automatic caching, Anthropic and
OpenRouter breakpoints) needs the longest byte-identical prefix across turns. Two layout
rules make that work:

- **The system message carries only the stable prefix** (assistant prompt + tool
  guidance). Everything volatile - memory, recent chats, per-call addendum, "Today is
  ..." - travels as a `<context>` block prepended to the **last user message**
  (`injectVolatileTail` in `GenerationLoop`). Each user message keeps the block it was
  sent with (`UIMessage.sentContext`) and a cloud chat sends it there again, so a new
  turn only appends to the previous request instead of rewriting it. The chat's first
  block carries everything; each later one only what is new (memories the chat has not
  seen, the date when the day changed, a section that changed).
- **Tool descriptions are byte-stable.** "Today is ..." no longer lives in the
  memory/web-search tool descriptions (it churned the tools payload once per day).
- **Multi-key providers keep one conversation on one account.** `KeyRoulette.next`
  accepts a cache-affinity token (the conversation id via `sessionId`); with several
  keys configured, one conversation stops rotating accounts, so its cache can
  accumulate. Single-key setups are unaffected.

Note: dynamic placeholders in the assistant prompt itself (`{battery_level}`,
`{cur_date}`) are still resolved per request and DO break the stable prefix - keep
per-request values out of the system prompt if you care about cache hits.

Measured 2026-11-09 (`PrefixCacheSimTest`, free, no model called): over a scripted
5-turn chat with 2-3 tool calls per turn, today's layout serves about 80-87% of each
request from cache. Moving the block to a synthetic message at the very end gains 3-8
points where tool outputs are large and loses about 4 where they are small. It does not
clear the switch bar (input cost down 20% and 15 more points cached) in any shape, so
the block stays on the last user message and no paid run was needed.

## Platform surfaces

- Telegram screenshot streaming is **OFF by default**; inbound messages are
  rate-limited per chat (20/min, first over-budget message gets one notice);
  global-setting commands (`/model`, `/ratelimit`) require an explicit
  `confirm`; `/doctor` AutoFix requires a confirm tap.
- Notification-list tools sit in the per-call approval tier (OTP/2FA content).
- Upstream update checks and community links are removed; sponsor prompts are
  gone; share/export strings carry this app's name.

## Scheduling accuracy

- **Cron/repeating jobs stay on WorkManager** (battery-friendly, inexact by design). Their
  time-of-day math is zoned (`CronExpressionParser.nextExecution` on a `ZonedDateTime` basis),
  so a recurring 07:30 job stays at 07:30 across DST changes; the boot receiver also re-arms
  everything after reboot and on time-zone/time changes.
- **One-shot "at time X" jobs additionally arm an exact alarm**
  (`AlarmManager.setExactAndAllowWhileIdle`, `SCHEDULE_EXACT_ALARM`): WorkManager alone is
  Doze-deferrable by hours, which is wrong for a user-requested reminder time. The
  WorkManager request stays armed as the fallback (the worker's replay guard suppresses a
  duplicate slot); if the permission is not granted, arming logs and degrades to the inexact
  request instead of failing. Alarms use absolute epoch millis, so they are unaffected by
  timezone changes; boot recovery restores them through `CronJobScheduler.schedule`.

## Local inference: memory, thermal and audio policy

- **Memory** is a hard gate, not a hint: `LiteRtRuntime.ensureLoaded` checks the real model
  file size against free RAM (~70% budget) before any accelerator work and refuses with a
  typed, actionable error. The only bypass is a persisted per-file "load anyway" that the
  catalog install dialog writes after an explicit confirmation; every load path (catalog,
  manual URL, SAF import) goes through the same gate.
- **Model downloads** refuse to resume unless the HuggingFace URL is pinned to an immutable
  commit ref; they precheck free space against `Content-Length` plus a 64 MB reserve; and
  they verify the catalog SHA-256 when one is present, deleting the partial on mismatch.
  (Curated digest values are still being filled in — verification is live but inert until an
  entry carries a `sha256`.)
- **Thermal**: while a generation foreground service is alive, the platform thermal status is
  watched; at `THERMAL_STATUS_SEVERE` in-flight generations are stopped through the normal
  cancellation path (`ThermalPauseGuard`) instead of letting the SoC throttle or abort native
  inference. The partial wake lock is bounded to a 10-minute hold so a stuck turn cannot
  drain the battery off-screen. Local inference is CPU/GPU-heavy: expect heat, battery use
  and slower turns on long contexts versus a cloud provider; the memory guard's "load
  anyway" choice makes that trade explicit.
- **TTS audio**: playback declares `USAGE_MEDIA` + `CONTENT_TYPE_SPEECH` and lets ExoPlayer
  handle audio focus, so speech ducks/pauses other audio and stops when another app takes
  over. While TTS speaks it activates its own MediaSession and pauses the music/audiobook
  player, so the lockscreen does not show two competing playback sessions.

## Lint policy

`:app:lintFullDebug` runs against a committed baseline (`app/lint-baseline.xml`); new issues
beyond the baseline fail the task. Its first Linux run with no error outside the baseline was
nightly 47576483516 (2026-12-05); [gates.md](gates.md) has the lane's current CI status. The
baseline was refreshed on Linux on 2026-12-06 (`:app:updateLintBaselineFullDebug`, then only the
entries that were already baselined kept): 604 entries with current line numbers, without the 78
that no longer matched anything. Refresh it the same way, on Linux, so its paths stay relative.
Deliberate suppressions:

- `MissingTranslation` is disabled: `values` (English) is the one maintained locale;
  zh/ja/ko/ru/ar/zh-rTW are carried as they are and intentionally partial (Android falls
  back at runtime). The en/zh key-for-key rule ended on 2026-12-06: new text is English only.
- `LocalContextGetResourceValueCall` is set to warning severity: it flags
  `context.getString()` on a hoisted `LocalContext.current` inside callbacks, where
  activity recreation makes the stale-config case a non-issue. The existing occurrences are
  in the baseline; `warningsAsErrors` still makes a NEW one fatal, so this documents the
  baseline rather than letting new ones through.
- `Aligned16KB` is ignored for one third-party artifact only,
  `com.termux.termux-app:terminal-emulator:0.118.0` (`app/lint.xml`, matched by message): its
  `libtermux.so` is not 16 KB aligned and no aligned release exists. It cannot live in the
  baseline: lint records it at an absolute Gradle-cache path (`C:/Users/<user>/.gradle/...`),
  so the entry only matched the machine that wrote it and failed on every other one, Linux CI
  included. Revisit when Termux ships an aligned `.so`: delete the rule, and the issue must
  then be gone (it is a real Play / 16 KB-page-device concern, not a false positive).

Real error-class fixes from the first full pass: StrongBox API-28 guards
(KeystoreTools), MediaMetadataRetriever AutoCloseable cast (API<29), PermissionInfo
protection fallback, AssistState `@RequiresApi`, notify() SecurityException catches.

## Verification

Every item above ships with a unit test or a source-scan contract in `app/src/test`
(or `ai/src/test` for provider behavior). The suite is fully green on this Windows
host (`./gradlew test --continue`); POSIX-only tests are Assume-mediated skips rather
than failures.

## `runBlocking` inventory (2026-10-21 refinement pass)

Eight `runBlocking` sites remain in main code. They are sync bridges, not test leftovers;
none is on a hot UI path today, but each is a main-thread stall risk if a caller changes:

| Site | Why it blocks | Caller risk |
|---|---|---|
| `browser/BrowserPreferences.kt:136` (`snapshotBlocking`) | DataStore snapshot for tool construction | called from `Dispatchers.IO` by the generation path; a new UI caller would stall |
| `data/provider/WorkspaceDocumentsProvider.kt:41` | SAF `query()` is synchronous; DAO is suspend | provider methods are called by the OS binder thread |
| `di/AppModule.kt:95,98` | Koin startup needs the Telegram token immediately | one-shot at startup; keep it short |
| `shizuku/ShizukuManager.kt:283,299,304,314` | Shizuku binder callbacks are synchronous | lifecycle callbacks; do not add more work here |

Rule for new code: no `runBlocking` on the main thread; prefer a suspend seam or hand the
work to `AppScope`/`Dispatchers.IO`. This table is the allow-list to review when one changes.
