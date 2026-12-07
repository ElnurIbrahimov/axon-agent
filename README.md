<div align="center">

<img src="docs/icon.png" width="96" height="96" alt="Axon Agent" style="border-radius: 24px" />

# Axon Agent

**Your phone, automated.**

An on-device AI agent for Android: 59 device-tool groups, AI-authored workflows, scheduled jobs, an in-app browser the AI drives, keyless web search and deep research, a Linux workspace, SSH, screen automation, rooms where several assistants talk together, memory you can review, voice, downloadable on-device LLMs, and a remote Telegram bot. All opt-in.

An independent continuation of [Axon Agent by ExTV](https://github.com/ExTV/rikkahub-agent), which is built on [RikkaHub](https://github.com/rikkahub/rikkahub). AGPL-3.0.

<p>
  <a href="https://github.com/ElnurIbrahimov/axon-agent/stargazers"><img src="https://img.shields.io/github/stars/ElnurIbrahimov/axon-agent?style=flat-square&color=yellow" alt="Stars" /></a>
  <img src="https://img.shields.io/badge/platform-Android%208%2B-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android 8+" />
  <img src="https://img.shields.io/badge/license-AGPL--3.0-blue?style=flat-square" alt="AGPL-3.0" />
</p>

<a href="#features">Features</a> ·
<a href="#quick-start">Quick Start</a> ·
<a href="#building-from-source">Build</a>

</div>

---

## About this version

This repository branches from ExTV's Axon Agent at `2.5.1-agent.1` (September 2026) and carries
it on with about 3,200 further commits. The main changes:

- **A safer agent.** Text the agent reads on the web can't unlock risky tools for the rest of
  the turn; file tools can't rewrite the agent's own instructions; the web companion listens on
  loopback by default, with revocable per-browser sessions and capped request bodies; cloud
  restores never bring in credentials; other apps can't fire the quick actions.
- **Memory that never deletes on its own.** Duplicates are suggested for you to merge, and a
  *Recently deleted* bin restores anything removed.
- **A sturdier chat engine.** Editing or deleting mid-reply stops the reply cleanly; chats survive
  a stop or a provider switch; spending caps hold mid-task; a test rig runs the real engine on the
  JVM with a scripted model.
- **Rooms.** Several assistants in one chat, in turn or all at once, with whispers, a shared task
  board and a daily budget, also over Telegram.
- **Deep research** that pauses when you go offline, resumes where it was, and publishes only
  text checked against its sources.
- **A calmer UI.** One Activity page (Today, Timeline, Runs), a message box with a model chip, a
  warm default theme, and a dark mode built for reading.

Since the first public snapshot:

- **Teams.** Each assistant can keep its own sub-agents: a researcher, a writer, a critic, or
  another of your assistants. The main agent hands them work side by side, one approval covers
  the whole team, and one joined answer comes back. Call one yourself with `@Name`. Teammates and
  room members get sculpted faces, or a picture you upload.
- **Rooms that feel like a group chat.** A room is Chat or Work. Chat rooms greet back, take
  natural turns and answer to plain names; work rooms keep the board, votes, whispers and team
  tasks one tap away above the composer. Coming back to a room shows what was said while you were
  away.
- **Memory that knows how it knows.** A memory can carry where it came from, evidence for and
  against, and a confidence word. *How I know* shows it and *This is wrong* fixes it for good.
  Outdated facts are marked instead of lost, memories export as Markdown, and Axon learns from
  your corrections how you like things done; you can see and delete each lesson.
- **Documents.** The assistant makes real files offline: PDF or Word from Markdown, PowerPoint
  slides and Excel sheets, saved to Documents/Axon. Attached Excel files are read as tables.
- **Email, read-only.** Connect one IMAP account in Settings › Connections › Email. The assistant
  can list, search and read mail; nothing is marked read, attachments are never downloaded, and
  the app password stays sealed in the Keystore.
- **No secrets pasted into chat.** Settings › Keys keeps API keys sealed on the phone; `web_fetch`
  fills `{{key:NAME}}` at run time and masks the value everywhere. Settings › Network › My servers
  lists the home-network hosts the assistant may reach, and only in chats you are present for.
  SSH passwords and keys go in Settings › Connections › SSH hosts.
- **Jobs that run while you're away.** A scheduled job can be pre-approved for specific reads
  (notifications, SMS, email) under *Allowed while you're away*; changing what the job does
  cancels them. Without that, your email, messages, notifications, contacts, screen, location and
  calendar can't be read in a turn you aren't present for. The daily brief starts fresh each
  morning under its date and can list unread mail, and notifications stay on the phone for 3 days,
  so "what did I miss?" survives a restart.
- **Media.** Animate a photo into a video, share or save videos and songs to the phone's gallery,
  pick a dedicated image service (FLUX, Ideogram, Recraft, Stability, fal, Replicate), use
  MiniMax's and Alibaba Cloud's international sites, and set daily caps on paid images, videos
  and songs.
- **Phone and voice.** Real alarms, timers and calendar edits. Long-press the mic to pick its
  language (English, Azerbaijani, Russian or the phone's), remembered per assistant; voice mode
  keeps recording with the screen locked. Steer a running task with the arrow beside Stop.
- **Smaller things.** Deleted chats wait 30 days in *Recently deleted*; the composer chip sets the
  thinking level and the header picks the model; messages queued during a reply survive the app
  closing.

The details live in [docs/references](docs/references/) (start with
[local-hardening-notes.md](docs/references/local-hardening-notes.md); teams are in
[team.md](docs/references/team.md), memory in [memory-model.md](docs/references/memory-model.md)).

Not affiliated with ExTV, the RikkaHub maintainers, or any model provider.

---

## What can it do?

Tell it what to do in plain language. The phone runs it in the background while you live your life.

> *"Every weekday at 9am, summarize my unread WhatsApp into one Telegram message."*
> *"If my home server's disk fills up, ping me."*
> *"Watch my notifications. If anything from my boss comes in, forward it to Telegram."*
> *"Find the PDF on my phone that mentions 'invoice' and read me the first paragraph."*
> *"Take a screenshot every 30 minutes for the next 4 hours so I can see what I actually did all afternoon."*
> *"Use Termux to build me a webpage listing everything you can do, then open it in my browser."*
> *"When I plug in headphones at home WiFi after 7pm, start my evening playlist."*
> *"Open my router's admin page, sign in with the saved password, and tell me which devices are eating the most bandwidth right now."*
> *"Spin up two researches in parallel: one finds the cheapest one-way flight to Tokyo this month, the other lists hotels in Shibuya under $100."*

Each of those is a one-line setup.

---

## Features

### Device Control

Tap, swipe, scroll, type, take screenshots, open apps, adjust brightness/volume, post notifications, check battery/WiFi/signal/location/sensors, read contacts & SMS, send SMS, set wallpaper, read/write NFC tags, sign and encrypt data with the Android Keystore, access external storage and SD cards, and manage ZIP archives. **59 tool groups**, all built into Android. Each one stays off until you flip it on.

### Chat

When a reply ends in an error or comes back with no visible text, a continue chip appears among the suggestions so you can nudge it forward with one tap. Tap any tool call in a message to open its details and re-run it with the same arguments, without spending a new turn. Tap a composer attachment before sending to preview it: images open in a swipeable viewer, other files open through the system chooser. Voice mode lets you talk to the assistant instead of typing, with speech recognition on the way in and optional spoken replies on the way out. Messages you send while a reply is still generating are queued and delivered in order rather than interrupting it. Unsent composer text is kept per conversation, so a half-typed message survives switching chats, clearing the app from recents, or a kill.

Generate images and video from chat: `generate_image`, `edit_image` and `generate_video` run on the models you already configured, save through the shared gallery, and render as cards in the conversation (video jobs poll in the background and notify when done). If the model you picked is rate-limited or down, list **fallback models** in the assistant settings and the turn resumes on the next one - the reply tells you which model it switched to. And you can launch straight into a session without opening the app: a quick-ask home-screen widget, a Quick Settings tile for a voice session, and app shortcuts for new chat / ask clipboard.

The agent loop plans before it acts: task-shaped turns on non-reasoning models start with a short fast-model plan (a collapsible card on the reply), and a turn that force-ends on the step budget or a repeated-call loop gets one reflection pass - retry with a corrected approach, or stop and say why. Streaming voice reads sentences while the model is still writing (Display settings), and the voice bar gains a stop-speaking button that interrupts playback without ending the session. Regenerate any message from its actions row; the dialog's model selector lets that single retry run on a different model without changing the conversation default. HTML/SVG documents produced by JS skills, `eval_javascript`, or any finished ```html/```svg code block (bookmark icon in its action row) can be saved into the **Artifacts** gallery (drawer → Artifacts): searchable, pinned-first, revisions chained instead of duplicated (vN badge, version history with open/restore), tap to open full-screen - they run offline with JavaScript and localStorage, each app under its own storage origin - or share, pin, rename and delete from each row; the same share action lives on the preview sheet. The memory layer now keeps its own truth: every edit/merge/conflict/delete preserves the replaced text as a dated revision (memory detail sheet shows the timeline with per-version restore), extraction can declare a fact **conflict** and the old value stays in history, an on-demand **check for conflicts** surfaces same-subject pairs for keep-newer/keep-older, and a **Needs review** queue flags old never-used memories for keep/edit/forget. Compaction summaries distill durable facts instead of dying with the context (opt-in learning from tool results too), recall ranks by a fused vector+lexical score with usage reinforcement, and memories carry **entities** (people/places/projects) and **tags** with filter chips, a change digest, source-conversation links and delete undo. The chat header shows a live context meter (share of the model's window, color-linked to the auto-compaction threshold; tap for details and one-tap compression), and "Why this answer" opens a per-turn trace - model, timing, tokens (cached share), cost, tools, memory, plan/reflection and stop reason.

### Shizuku

Install [Shizuku](https://github.com/RikkaApps/Shizuku/releases/latest) and the assistant can run shell commands at a higher privilege level than a normal app, without root and without Termux. Useful for the things Android normally refuses: granting permissions, poking at system settings, inspecting other packages. Settings shows live status so you can tell whether Shizuku is installed, running, and authorized.

Off by default on every assistant, behind Local Tools, Privileged tools. Enabling it takes effect on new conversations, so start a fresh chat after switching it on. Commands still pass the HARDLINE floor below, so the genuinely destructive ones stay blocked no matter how they are invoked.

### Workflows & Schedules

**Workflows** — Describe a trigger and action in plain language: *"when I get home, turn the ringer off."* 20 triggers (WiFi, Bluetooth, headphones, geofence, app launch, notifications, time, charging, screen state, and more) and 14 conditions (battery thresholds, sunrise/sunset, day-of-week, foreground app, screen state) decide when each fires. Receivers register only when needed — battery drain stays minimal.

**Schedules** — Run tasks on any cadence: *"every Monday at 8am"*, *"every two hours"*, *"next Friday at 3pm."* Survives reboots and battery saver. Let the AI think at runtime, or pre-bake fixed actions that don't burn tokens.

### Telegram Bot

Talk to your assistant from anywhere. Send a question, photo, PDF, or voice note. Approval prompts use simple Yes/No buttons. When the AI needs input, it pops a tappable multiple-choice question right in the chat. Long messages arrive as downloadable files. Message bursts are paced to avoid Telegram rate limits. Where Telegram is blocked, point the bot at a SOCKS5 or HTTP proxy in its settings; the proxy covers the bot's own traffic only.

### In-App Browser

A real browser built into the app. The AI clicks through cookie banners, fills search boxes, scrolls, and reads pages back to you. A live action trail above the page shows each step and whether it succeeded or failed, with a Stop button to interrupt the run mid-task. Streams fresh screenshots to your chat after every step. Floating chat pill lets you keep talking to the AI without leaving the page. Built-in article extraction and diff-after-action keep token costs low.

### Web Search & Fetch

Search works with no API key out of the box: the **Built-in** engine (DuckDuckGo) is the default, and anti-bot blocks report an honest retryable error instead of a silent "no results" thanks to a circuit breaker. The engine picker lists 20 engines plus a custom-script engine (21 total) if you'd rather bring your own key: Tavily, Exa, Brave, Perplexity, Jina, Firecrawl, SearXNG, Bing, Serper, Ollama, and more.

When the selected provider is rate-limited, blocked, or down, search automatically falls
back to your other configured providers (in the order you arrange them) and reports which
one answered; repeated queries within a few minutes are served from an in-memory cache so
they don't spend rate limit. The keyless engines also take an optional recency filter:
day/week/month/year on Built-in, day/week/month on Bing.

Separately, the assistant can pull any page directly. **Web fetch and extract** is on by default (Settings → Search) and stays out of the per-assistant tool menu:

- `web_fetch` — retrieves a page, decodes it with the response charset, and paginates long documents instead of blowing the context window
- `web_extract` — jsoup-based readability pass that strips nav and boilerplate down to article text

Both are capped at 30 seconds, read bounded response bodies so a huge page can't OOM the app, and are blocked from private network targets at DNS resolution time.

### File Manager

Find files, read them, save new ones, copy, move, rename, delete. *"Find every PDF mentioning 'invoice' on my phone"* works in one sentence. System folders outside your app's sandbox are off-limits, even if you ask.

### Workspace

A real Linux environment on the phone. The AI runs shell commands, reads, writes, and patches files in it, creates folders, and browses the tree in a built-in file manager with a text editor, image thumbnails, video preview, and rendered previews of HTML and SVG files. Copy files in from anywhere on the device through the system file picker (up to 256 MiB), or export a whole folder back out to a location you pick. Backups can include your workspace files too (a **Workspace files** item in the backup selector; the Linux rootfs itself is never archived).

Long-running work survives across turns: `workspace_run_background` starts a dev server, install, or file watcher and hands back a task id, `workspace_background_status` polls its recent output, and `workspace_background_kill` stops it. Task ids are scoped to their workspace, and deleting a workspace kills everything it started.

### SSH

Save your servers once. Run commands, upload files, pull backups, check disk space, tail logs — all from chat. Pipe input into commands, write remote files, or launch long-running servers that return a PID instead of hanging. Works on WiFi or cell.

### Music & Media

Play music through Android's normal media controls: lock-screen art, headphone keys, the works. Pause, resume, adjust volume — all from chat or Telegram. Your queue survives force-stops via snapshot fallback.

### Skills

Drop a Markdown skill file and the AI gains a new playbook. A bundled catalog ships with a QR generator, Wikipedia query box, piano, interactive map, and more. Two skills are enabled on every assistant (an always-on agent playbook and an OpenClaw converter), and default assistants additionally ship with an agent-core helper. Add skills from a URL or by sharing a Markdown file into the app. The featured catalog can also read a remote JSON (point it at any https URL in the catalog sheet; blank keeps the bundled one) and badges installed skills with **Update** when the catalog moves on - one tap re-imports the newer revision.

### Sub-Agents

For long tasks, the main assistant dispatches focused sub-agents into clean side-contexts, optionally on smaller, cheaper models: name a model when you dispatch and that sub-agent runs on it, so cheap work does not have to share the main model. Run multiple in parallel. Each result comes back as a single summary. `/stop` cascades cancellation through every active child in one tick.

Define a sub-agent once and reuse it: a profile pairs a name with its own system prompt and model, and the assistant dispatches to it by name instead of respelling the setup every time. Manage profiles in Settings.

### Context Compaction

Long agent runs fill the context window and eventually fail. Compaction summarizes older turns automatically when usage crosses a threshold you set, keeping recent tool calls and their results so the assistant does not lose the thread. Summaries are written alongside the conversation rather than over it, so the original messages stay readable. Can also be triggered by hand.

### Doctor

A built-in health checkup. Runs a full audit of permissions, background services, database integrity, network, Termux, and diagnostics, plus Shizuku, MCP servers, sub-agent profiles, skills, the image gallery, workspaces, the Telegram proxy, and context compaction. A tool-groups overview shows, per backend-dependent group (screen automation, app launcher, agent keyboard, notification listener, Termux, Shizuku, files, browser), whether it's in use and whether its backend is ready. Tap auto-fix to grant permissions, restart services, or rebuild search indexes. Also available remotely via `/doctor` on Telegram.

### MCP Servers

Connect [Model Context Protocol](https://modelcontextprotocol.io) servers and the AI gains whatever tools they expose. The AI can add, update, and manage MCP connections itself — every change is approval-gated.

### Notifications & External Triggers

The AI can read, summarize, and forward incoming notifications from apps you choose. The whitelist starts empty. Notifications the agent posts deep-link back to the conversation that produced them, so a tap opens the full reply even from a cold start. Other apps (Tasker, automation tools, ADB) can hand the agent tasks through the External Automation Intent API.

### Safety & Privacy

Three layers of protection:

1. **Per-assistant toggles** — Every tool starts off. Flip on only what you want.
2. **Per-call approval** — Tools that change something ask before running.
3. **HARDLINE floor** — Genuinely dangerous commands (wipe, reboot, fork bombs, system file destruction) are blocked unconditionally.

Passwords and API keys never hit log files. Cloud backups skip saved credentials. The web server listens on loopback only by default; LAN mode is HTTPS with a certificate made on the phone (compare its fingerprint in Settings -> Web server with the browser's warning). The Telegram bot ignores everyone except your allowlist. Web fetches are refused at DNS resolution if they resolve to a private network address, so the assistant cannot be talked into probing your LAN or a cloud metadata endpoint.

---

## Quick Start

### 1. Install

There are no prebuilt releases in this repository yet: build the APK from source (see [Building from Source](#building-from-source)), allow install from unknown sources, then open.

> **Note:** If you have an old debug build installed, uninstall it first — the release build is signed differently.

> **Upgrading from before `2.3.1-agent.0`?** The app ID changed to `excp.rikkahub` so the fork installs alongside upstream RikkaHub. To migrate your data: open the old app → Settings → Backup → install this release → restore the backup.

### 2. Add an LLM Provider

**Settings → Providers → pick one → paste your API key.**

- **OpenRouter** — first-class support with auto-detected model capabilities, pricing, and routing, plus a fallback model list tried in order when your primary is down, rate-limited, or refuses
  - Image generation works with OpenRouter's image models (FLUX.2, Seedream, Recraft, Qwen Image, gpt-image, and more), including aspect ratio and reference images
- **Codex** — sign in with your ChatGPT account (OpenAI plan over OAuth)
- **Grok** — sign in with your xAI account (SuperGrok or X Premium+ over OAuth)
- **Local · LiteRT** — download a local model (Gemma, Qwen). No key, no network. Runs on-device with GPU acceleration where supported
- **AICore** — Pixel 8/9/10 users can enable Gemini Nano for on-device inference (currently requires the AICore Beta)

### 3. Turn On What You Want

**Settings → Assistants → tap your assistant → Local Tools** — flip the categories you want enabled.

If you don't turn anything on, the app behaves like a plain chat client. Can't find a toggle? Tap the search icon in Settings' top bar to search every page by name.

### 4. (Optional) Telegram Bot

1. Message [@BotFather](https://t.me/BotFather) with `/newbot` to get a token
2. Message [@userinfobot](https://t.me/userinfobot) with `/start` to get your numeric user ID
3. Tell the assistant: *"Set up the Telegram bot. Token is `<token>`. My user id is `<id>`. Set me as the default chat. Enable it."*

---

## Requirements

| | |
|---|---|
| **Architecture** | arm64 or x86_64 |
| **Android** | 8.0+ (API 26), targets API 37 |
| **Storage** | ~80 MB |
| **LLM Provider** | OpenAI, Google, Anthropic, OpenRouter, Codex, Grok, Ollama, or any OpenAI-compatible endpoint. OR a Google account sign-in instead of a Gemini API key. OR Gemini Nano via AICore on Pixel 8/9/10+ |

---

## Verification

The gate is a local one. `tools/verify.sh` compiles every module (debug + benchmark +
androidTest; release APKs are built by `tools/release.sh`), runs the full JVM test suite,
the `:ai` coverage ratchet, the guard checks, lint, and scans the JUnit XMLs for failures -
one exit code, per-stage status (printed on red runs too; the scan marks the run failed
instead of exiting past the summary), with a per-stage timing summary and a full log teed
to a local, git-ignored folder. Run
the full lane before cutting any release; the fast lane exists for the fix loop and
`--lint` for the lint fix loop alone. The CI mapping and every script's exact scope are in
[docs/references/gates.md](docs/references/gates.md).

| Script | Needs a device? | What it does |
|--------|-----------------|--------------|
| `tools/verify.sh` | no | The full gate (tests + coverage ratchet + guard checks + build + lint + benchmark + androidTest compile + XML scan) - required before tagging |
| `tools/verify.sh --fast` | no | Fast lane for per-fix commits: all module tests + coverage ratchet + guard checks + `:app` compile + the XML scan (skips lint/benchmark/androidTest-compile) |
| `tools/classify-source-pins.mjs --check ...` | no | Source-pin budget ratchet (291-file baseline, target <60); also run by `verify.sh --fast/--full` |
| `tools/coverage-check.mjs --check ...` | no | `:ai` JaCoCo line/branch ratchet; report generated by `:ai:jacocoTestReport` |
| `tools/check-skipped-tests.mjs --check ...` | no | Platform-aware skipped-test regression guard (windows vs posix baselines) |
| `tools/verify.sh --lint` | no | Lint-only lane (`:app:lintFullDebug`) for the lint fix loop; it runs no test suite, so no XML scan or skipped-test check |
| `tools/verify.sh --security` | no | Security lane: tool-policy matrix, approval defaults, AI-log redaction, incognito-scrub coverage, untrusted-content prompt, browser approval, fast-path policy, cancellation/budget tests |
| `tools/release.sh [patch\|minor] [--skip-gate]` | no | Automates the release cut: bump -> release commit -> table row commit -> full gate -> APK -> metadata assert -> annotated tag -> pin re-check |
| `tools/verify-instrumented.sh [--boot <avd>] [--extended]` | yes | Reconciler/migration suite on a device or emulator; skips cleanly when none is attached. `--extended` adds the other 14 classes, so all 20 `:app` instrumented classes run |
| `tools/macrobench.sh` | yes | Macrobenchmark startup/scroll runs (profileable release-like build) |
| `tools/startup_bench.sh` | yes | Ad-hoc startup timing helper |
| `tools/eval-smoke.sh` | no | Runs the offline agent eval smoke set |
| `tools/check-profile-liveness.sh` | yes (nightly, warn-only) | Verifies the shipped baseline profile still applies to the current APK after dexopt/artifact changes; `--strict` turns warnings into a failure |

---

## Security

Axon Agent is a sideloaded, local-first agent with broad device capabilities, and it treats
that surface as default-deny:

- [Threat model](docs/references/threat-model.md) — assets, adversaries, trust boundaries,
  and what is explicitly **not** defended.
- [Distribution & permissions](docs/references/distribution-and-permissions.md) — every
  sensitive permission and why, plus the Play/sideload posture.
- [Tool surface](docs/references/tool-surface.md) — policy classes, approval rules, naming
  and the registry budget.
- [Rooms](docs/references/rooms.md) — several assistants in one conversation: modes and their
  per-message cost, `@mention` parsing, why silence is recorded, and the prompt layout that keeps
  a room from poisoning the provider's cache.
- [Security policy](SECURITY.md) — how to report a vulnerability privately.
- [Contributing](CONTRIBUTING.md) — build/test commands, the verification gate, and the
  feature-budget rule.

The local web server requires token authentication, backups are encrypted, API keys live in
the Keystore-backed store, and no update is installed silently.

---

## Languages

The interface ships in **English, 简体中文, 繁體中文, 日本語, 한국어, Русский, and العربية**. The app follows your system language and falls back to English. RTL languages (Arabic, Persian, Urdu) render correctly in chat — code blocks stay LTR. Arabic covers the bulk of the interface; English is the default locale; every other locale falls back to English for keys it does not carry yet (new text is written in English first).

Screen readers are supported throughout: icon-only buttons, attachment chips, and the media and speech controls carry spoken labels, so the app is navigable with TalkBack.

---

## Building from Source

Requires Node.js and [pnpm](https://pnpm.io) on your PATH (the version `web-ui/package.json` declares) — the Gradle build runs `pnpm install --frozen-lockfile` and `pnpm run build` in `web-ui/` and packs the bundle into the APK.

llama.cpp and Material Color Utilities are git submodules and real build inputs, so clone recursively (in an existing clone, run `git submodule update --init --recursive` first).

```bash
git clone --recursive https://github.com/ElnurIbrahimov/axon-agent.git
cd axon-agent
./gradlew :app:installFullDebug
```

`:app:installFossDebug` installs the `foss` flavor instead. What each submodule pins, and how to bump it, is in [docs/references/native-deps.md](docs/references/native-deps.md).

---

## Credits

Stands on the shoulders of giants:

| Project | Role |
|---|---|
| [Axon Agent by ExTV](https://github.com/ExTV/rikkahub-agent) | The agent this repository continues |
| [RikkaHub](https://github.com/rikkahub/rikkahub) | The chat client both are built on |
| [cron-utils](https://github.com/jmrozanec/cron-utils) | Cron parser for the scheduler |
| [whisper.cpp](https://github.com/ggerganov/whisper.cpp) | On-device speech-to-text via Termux |
| [Termux](https://github.com/termux/termux-app) | Shell + package manager |
| [JSch (mwiede fork)](https://github.com/mwiede/jsch) | Native SSH client |
| [FlorisBoard](https://github.com/florisboard/florisboard) | Base for the companion [agent-keyboard](https://github.com/ExTV/agent-keyboard) |
| [llama.cpp and ggml](https://github.com/ggml-org/llama.cpp) | On-device GGUF inference (MIT; git submodule) |
| [nlohmann/json](https://github.com/nlohmann/json), [cpp-httplib](https://github.com/yhirose/cpp-httplib) | Vendored by llama.cpp's common library (MIT) |
| [Material Color Utilities](https://github.com/material-foundation/material-color-utilities) | Dynamic color schemes for the Material 3 theme (Apache-2.0; git submodule) |
| [PRoot](https://github.com/proot-me/proot) | The in-app Linux workspace (GPL-2.0-or-later; a prebuilt Termux build) |

The last four rows' licence notices ship in the APK under `assets/licenses/`: from `app/src/main/assets/licenses/`, plus llama.cpp's and Material Color Utilities' own LICENSE files, copied from the submodules at build time.

This repository is unaffiliated with ExTV and with the RikkaHub maintainers. Credit for the underlying chat client, provider abstraction and original UI goes to the RikkaHub team, and for the original agent to ExTV.

---

## License

GNU AGPL-3.0, inherited from [upstream](https://github.com/rikkahub/rikkahub). See [LICENSE](LICENSE).
