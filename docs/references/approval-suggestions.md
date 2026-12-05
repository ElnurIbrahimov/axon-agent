# Approval suggestions

Where: **Settings → Tool approvals → "Based on your usage"** (appears only when a tool qualifies).

## The rule

While you use the assistant, every approval decision is tallied per tool: approved
once / approved for the chat / always / denied. A tool is suggested when **all** hold:

- it has been approved at least 5 times (once + per-chat count together),
- you have never denied it,
- it is not already in the always-allow set,
- it is eligible for Always-Allow at all — tools in the `NO_ALWAYS_ALLOW` set
  (secret-bearing, e.g. `run_js`) can **never** be suggested, and per-workspace tools
  (`workspace_*`) stay out of the global set by design,
- it is not inside a dismissal snooze.

At most three suggestions render, most-approved first.

## Hard guarantees

- **Nothing auto-applies.** A suggestion only renders a button; the grant happens on
  tap, and it writes the *same* always-allow set the in-chat "Always allow" writes —
  revocable on the same page, in one tap.
- **Not now** stamps a 30-day snooze on that tool; it can reappear afterwards (or
  immediately if the grant later lands by other means — the entry is then dropped).
- Denying a tool once is enough to keep it out, permanently, until it crosses the
  threshold again.

## Privacy

The store (`tool_approval_stats` DataStore) holds tool names, counts and timestamps —
no conversation content, no arguments, no results. It is included in the non-secret
backup tier so a device move doesn't silently reset the suggestions.

## Where decisions are recorded

`ChatService.handleToolApproval` is the single choke point every surface routes through
(in-app, Telegram, web), so the tally is complete by construction. The write rides the
same `NonCancellable` path as the grant write, so a rapid second tap cannot cancel it.

## Files & tests

- `app/src/main/java/me/rerere/rikkahub/data/preferences/ToolApprovalStatsStore.kt` —
  store + pure reducer/rules.
- `app/src/main/java/me/rerere/rikkahub/service/ChatService.kt` — recording at the
  choke point.
- `app/src/main/java/me/rerere/rikkahub/ui/pages/setting/SettingToolApprovalsPage.kt`
  — the suggestions section.
- Tests: `ToolApprovalStatsTest` (rules), `ApprovalStatsWiringTest` (recording),
  `ApprovalSuggestionsWiringTest` (UI contract).
