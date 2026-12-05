# Daily brief

Where: **Settings → Scheduled jobs → Daily brief → Set up**. One tap creates everything.

## What it does

Creates a stable-id scheduled job (`daily-brief`, mode `llm`) that fires at your chosen
time and composes a compact morning summary:

1. `calendar_query` with `range=today` — today's events (recurring events expanded,
   all-day handled).
2. `get_weather` for your city (optional field in the setup dialog; without one the
   prompt asks the model to look the city up via `memory_search` and skip weather when
   it can't).
3. `list_jobs` + `get_job_history` — which scheduled jobs ran since yesterday, and
   anything that failed or needs attention.

Then it replies with at most ~8 short lines: schedule, weather, overnight notes. If a
tool fails (permission not granted, network down), that section is skipped — the brief
is never failed wholesale. The reply is written in the user's language when it is clear
from context, otherwise in English.

## Setup dialog

- **Delivery time** — M3 time picker; cron string `M H * * *` (minute granularity).
- **City (optional)** — fills the weather line.
- **Enable the Calendar tool / Weather tool** — applied to the current assistant on
  create (idempotent; already-enabled tools are left alone).

Re-running setup updates the same job row and preserves its run history (mirrors the
companion check-in's stable-id semantics). The job appears in the normal Scheduled
jobs list afterwards and can be paused, re-timed, run-now'd or deleted like any other.

## Delivery

The existing cron machinery does everything: the run creates a conversation, and the
completion notification carries a preview, a deep link to the conversation, and an
inline **Reply** action — so "add one more thing to today" works without opening the
app. Controlled by the same **Notify when a job finishes** switch on the Scheduled
jobs page (default ON).

## Requirements & permissions

- The **Calendar** local tool enabled for the assistant (the dialog offers it) and the
  `READ_CALENDAR` runtime permission (prompted when toggling the tool on; also listed
  under Settings → Permissions → Read calendar).
- The **Weather** tool is keyless (Open-Meteo) — no account, no API key.

## Approval posture

`calendar_query` is a PII read: in interactive chats it carries the same approval gate
as contacts/SMS (per-call prompt, "Allow for this chat", "Always allow"). It is
**deliberately allowed in headless runs** — the brief fires with no approval channel
and needs the agenda. Headless network-egress tools stay blocked, so calendar content
cannot leave the device through an unattended path; it only reaches your own configured
model provider inside the brief prompt, the same channel as scheduled research.

## Files & tests

- `app/src/main/java/me/rerere/rikkahub/data/brief/DailyBriefJob.kt` — builder + prompt.
- `app/src/main/java/me/rerere/rikkahub/data/ai/tools/local/CalendarTool.kt` — restored
  `calendar_query` (upstream d677707d, adapted; renderer `CalendarQueryToolUI` was never
  removed so results render as a calendar card).
- `app/src/main/java/me/rerere/rikkahub/data/ai/tools/local/WeatherTool.kt` — keyless
  Open-Meteo lookup.
- Tests: `CalendarToolTest`, `WeatherToolTest`, `DailyBriefJobTest`,
  `DailyBriefWiringTest`, plus approval pins in `ToolApprovalDefaultsTest`.
