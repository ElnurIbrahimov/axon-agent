# Digital assistant (assist panel)

RikkaHub can take the phone's **digital-assistant role**: after selecting it in
Settings → Apps → Default apps → Digital assistant app, the assist gesture opens a
RikkaHub panel that can see what is on screen.

## What it does

- **Capture** — the system hands the focused app's structured view tree (visible text,
  window title, the focused editable field) and, best-effort, a screenshot. Secure screens
  (banking apps, FLAG_SECURE windows) provide neither — the panel shows "no screen context".
- **Panel** — quick chips (Summarize / What is this? / Translate / Draft a reply), free-text
  ask, a mic that transcribes via the configured ASR provider, a streaming answer, an
  optional "Speak replies" toggle, and **Open in chat** which continues the same
  conversation in the full chat UI (all tools, memory, history).
- **What is sent** — the instruction plus up to ~1800 chars of screen text; the screenshot
  (downscaled to ≤1024 px, JPEG) only when "Attach screenshot" is on and one was captured.
  Toggles live in **Settings → Digital assistant**.

## Setup

1. Settings → Digital assistant → **Open assistant settings** → pick RikkaHub under
   "Digital assistant app".
2. Trigger it:
   - gesture navigation: swipe from a bottom corner;
   - 3-button navigation: long-press Home.
3. No wake word. `CAPTURE_AUDIO_HOTWORD` is a system pre-grant reserved for preinstalled
   assistants; sideloaded apps cannot capture "Hey …" hotwords.

## Limitations

- Secure windows are excluded by the platform (no text, no screenshot) — by design.
- AssistStructure richness varies by app; WebViews and some apps block assist content.
- The panel launch is system-mediated (`startAssistantActivity`); if an OEM build rejects
  that path, the session falls back to a plain start (needs "display over other apps").
- Android 17 assistant privileges (dedicated volume stream, notification rules) are not
  available on Android 16 devices; this feature is the groundwork for them.

## For developers

- Registration: `RikkaAssistService` + `RikkaAssistSessionService` + `RikkaRecognitionService`
  + `res/xml/interaction_service.xml` (`sessionService`, `recognitionService`, `supportsAssist`,
  `supportsLaunchVoiceAssistFromKeyguard`). `recognitionService` is REQUIRED by the platform —
  without it the system logs "Bad voice interaction service: No recognitionService specified"
  and the app never appears as selectable. Pinned by
  `AssistManifestContractTest` — a rename that breaks these shows only as the app missing
  from the system picker.
- Capture → panel handoff is a process-local `StateFlow` (`AssistContextHolder`); the panel
  sends through the normal `ChatService.sendMessage` pipeline.
- Pure logic (text cleaning, dedupe/cap, render, parts building) lives in `AssistCapture.kt`
  and is pinned by `AssistCaptureTest`; `AssistSettingsDefaultsTest` pins the defaults.
