# Live updates (Android 16 ProgressStyle)

Android 16 promotes ongoing notifications into the status-bar chips (Live Updates / Now
Bar). This round wires the app's long-running work into that surface.

## What was already there

The chat-generation live update (`ChatService` → promoted ongoing notification with a
chip that reflects thinking / tool use / writing) shipped earlier; this round adds the
progress-centric style and extends the pattern to the other long-running jobs.

## What this round adds

- **`NotificationProgressSpec`** on `NotificationConfig` → `NotificationCompat.ProgressStyle`
  (androidx core 1.19): determinate percent or indeterminate, optional colored segments.
  SDK 36+ uses it; on older SDKs the existing chip path is unchanged.
- **Chat generation** — stage segments (thinking → tool → writing); reached stages are
  colored accent, current stage indicated by the determinate step. Stage mapping is a pure
  function (`liveUpdateStageIndex`) mirroring the notification text precedence
  (`LiveUpdateStagesTest`).
- **Video generation** — the in-progress notification refreshes on every poll with the
  provider percent (clamped; indeterminate when the provider hasn't reported one). It uses
  the same notification id as the terminal notification, so completion replaces it in
  place (`clampedVideoPercent` / `VideoProgressTest`).
- **Cron jobs** — a promoted-ongoing running indicator while a job executes; success
  cancels it, failure replaces it.

## Files

- `utils/NotificationUtil.kt` — `NotificationProgressSpec`, `ProgressStyle` wiring.
- `service/LiveUpdateStages.kt` — pure stage mapping.
- `service/ChatService.kt`, `videogen/VideoGenNotifier.kt`, `videogen/VideoGenPollWorker.kt`,
  `service/CronJobWorker.kt`.

## Verified API surface

`androidx.core.app.NotificationCompat.ProgressStyle` (core 1.19.0) provides
`setProgress`, `setProgressIndeterminate`, `setProgressSegments(Segment)` — checked
against the classes with `javap` before wiring (the framework
`android.app.Notification.ProgressStyle` exists too but is API 36-only).
