# Companionship (continuity)

Optional, per-assistant continuity: the assistant knows how long you have been
talking and how much you have talked. It is deliberately honest — counts and
earned milestones only, never invented shared history.

## State (`CompanionPreferences`)

One `CompanionRecord` per assistant, persisted in its own DataStore file
(`companion.preferences_pb`) so it never touches the settings store:

- `firstChatAtMs`, `turns` — from completed **interactive** generations.
- `conversationIds` (capped at 100) — the conversation count.
- `milestones` — `turns_100`, `turns_1000`, `days_30`, `days_100`, `days_365`;
  each stamped once when earned and never rewritten.

Recording happens in `ChatService` after each completed turn as a fire-and-forget
aux job (`AuxJobKind.COMPANION`); headless runs (cron, sub-agent, workflow,
Telegram, external automation) are skipped so they cannot grow the stats.

## The continuity block

Before each interactive generation the engine combines the runtime
`ConversationSystemAddendum` with a short `## Continuity` block:

```
## Continuity
You have been talking with this user for 3mo; 412 turns across 9 conversation(s).
Milestones so far: 100 turns exchanged, 1 month together.
Speak with earned, natural familiarity. Reference shared history only when it is
supported by memory or the current conversation — never fabricate shared experiences.
```

It is null until the first recorded turn, so a brand-new assistant is never told
it knows the user. The block reaches the system prompt through the same
`systemAddendum` channel as before — Telegram and other entry points keep working.

## Companion page

Assistant → **Companion**: days together / messages exchanged / conversations,
earned-milestone chips and **Reset continuity** (guarded; clears the record for that
assistant only).

## Daily check-in (removed)

The daily check-in (a scheduled companion message) was removed; nothing in the app arms it
any more. A scheduled job the owner creates can do the same. Its old job rows, including any
that a restored older backup brings back, are deleted at every app start
(`service/CompanionCheckInCleanup.kt`).

## Files & tests

- `data/companion/CompanionStore.kt`
- `ui/pages/assistant/detail/AssistantCompanionPage.kt` (+ route/detail-card wiring)
- `service/chat/turn/TurnFinish.kt` (record hook) and `TurnHistory.kt` (continuity snippet)
- Tests: `CompanionStoreTest` (turn/conv caps, milestone-once, snippet formats),
  `CompanionWiringTest` (route, detail card, controller wiring pins),
  `LeadingUserFillerTest` (wire-only assistant-first normalization),
  `CompletionSnippetTest` / `CronReplyReceiverTest` / `SuccessNotificationWiringTest`
  (result preview, reply sanitizer, notification wiring pins).
