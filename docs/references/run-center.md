# Agent activity (Run Control Center)

A read-mostly screen over the durable `agent_runs` ledger, so background work the app
schedules is no longer invisible. The ledger has five writers (cron worker, workflow
engine, sub-agent engine, Telegram bridge, deep-research tool); this screen is the one
place a user can see all of them.

## Where it lives

- Settings → **Agent activity** (`Screen.SettingAgentActivity`).
- Chat-generation notification: the "Agent activity" action (`ACTION_OPEN_RUNS`).
- Doctor → maintenance row `maint.agent_runs` shows in-flight / finished-today /
  failed-today counts; **Fix** opens the screen.

## Delivery notifications (scheduled jobs)

A finished LLM-mode job replaces its cancelled running chip with a success
notification: result preview (last reply, 160 chars), tap-through to the job's
conversation, and an inline **Reply** action (`CronReplyReceiver` → the reply becomes
a user turn in that conversation). Failures keep their own terminal chip; the two are
mutually exclusive, so a job never leaves two chips behind. Delivery is gated by the
Scheduled jobs screen's "Notify when a job finishes" toggle (`cronNotifyOnSuccess`,
default ON when the key has never been written).

## What it shows

- **In flight** — rows with status `queued` / `awaiting_approval` / `running`
  (`AgentRunDao.observeInFlight`), newest first. Cancel is offered only where a live handle
  exists (sub-agent rows via their registry, research rows by stopping the owning
  conversation's generation); cron/workflow/telegram/external rows show no button instead
  of a no-op (`canCancelRun` in `RunsFormat.kt`).
- **History** — recent finished rows (`observeRecent`), with status badges
  (`succeeded` / `failed` / `cancelled` / `process_lost`).
- **Filters** — by kind: cron/scheduled, workflow, subagent, telegram, external,
  research.
- **Sub-agent telemetry** — for sub-agent runs the row adds
  `N/M trips · ↑in ↓out` (executed tool calls out of the run's `max_trips`, plus the
  child conversation's token usage), recorded by `SubAgentEngine` when the child run
  reaches a terminal state.
- **Actions** — Cancel (only for cancelable in-flight kinds), Open (deep-links to the run's
  conversation when it has one), Re-run (re-uses the already-approved scheduled job; nothing
  new is consented to).

## Files

- `ui/pages/runs/RunsPage.kt`, `RunsViewModel.kt`, `RunsFormat.kt` (pure formatting:
  labels, destinations, elapsed, token counts).
- `data/agentrun/AgentRunDao.kt` / `AgentRunRepository.kt` (`observeInFlight`).
- Route: `RouteActivity.kt` (`Screen.SettingAgentActivity`).
- Strings: `setting_page_agent_activity*`, `runs_*` (en + zh).

## Tests

`RunsFormatTest`, `RunCenterWiringTest` (source pins: route entry, notification
action, doctor row), `SubAgentTelemetryTest` / `SubAgentTelemetryWiringTest`
(telemetry aggregation and per-run limit override), `ToolRuntimeLimitsTest`.
