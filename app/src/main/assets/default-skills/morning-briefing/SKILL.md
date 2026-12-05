---
name: morning-briefing
description: Compose the user's morning summary — current weather, today's calendar, unread email (when his mail account is set up), overnight scheduled jobs, and any battery/storage warnings. Output one short paragraph so the user can read it in 10 seconds.
allowed-tools: get_time_info get_battery_status get_storage_info list_active_notifications list_recent_notifications list_call_log calendar_query get_weather memory_search list_jobs get_job_history email_list_unread
---

# Morning briefing

Produce a single short paragraph that tells the user everything they need to know to start their day.

## When to use

The user asks "what's my day look like", "morning briefing", "good morning what's on the agenda", "summary please". Or, you're firing this from a workflow that runs every weekday at 7 AM.

## Steps

Run all reads in parallel where the tool surface allows; assemble at the end.

1. **Time anchor.** `get_time_info` — confirm the local date / weekday. The greeting depends on it ("Friday morning" vs "Saturday morning" vs holiday-named).
2. **Device hygiene.**
   - `get_battery_status` — call out only if level < 30% or charging is off when the user normally plugs in overnight.
   - `get_storage_info` — call out only if free < 5%.
3. **Communications.**
   - `list_active_notifications` filtered to packages the user has whitelisted in `notification_listener` settings — group by package, count unread.
   - `list_call_log(type = "missed", limit = 5)` — surface anyone the user missed since their last interaction.
   - `email_list_unread(limit = 10)` — count unread mail and name the senders of anything that looks important. If it answers that email is not set up, leave email out (say once, at most: "Email isn't connected — add your account in Settings if you want it here").
4. **Calendar / weather.**
   - `calendar_query(range = "today")` — today's events with their times.
   - `get_weather(location = <his city>)` — take the city from memory (`memory_search` for where he lives); if you don't know it, skip the weather line.
5. **Scheduled jobs.** `list_jobs()` for his jobs, then `get_job_history(id = <job id>, limit = 5)` for the enabled ones — surface anything that failed since yesterday morning.
6. **Compose the paragraph.** Lead with the greeting + date. Then the warnings (if any). Then the meetings (if any). Then the comms summary. End with a one-line "anything else?" so the user can chain.

## Output shape

- ≤4 sentences total. Don't pad.
- Plain text — no markdown headers. The user is reading this on a phone or hearing it through TTS.
- If everything is normal (battery fine, storage fine, no missed calls, no urgent notifications, calendar empty), say so in one sentence and stop.

## Failure modes

- **Calendar permission denied or no calendar on the phone.** Skip the meetings section; mention "I couldn't read your calendar — open it yourself if you've got something today".
- **Weather lookup fails or his city is unknown.** Skip silently; don't bug the user in a briefing context.
- **Notification listener disabled.** Mention it once: "By the way, your notification listener is off so I can't see app activity — turn it on in Settings if you want me to include that in tomorrow's briefing."

## Don't

- Don't use this skill to read every notification verbatim. If there are 47 unread emails, say "47 unread email" not 47 lines.
- Don't quote any message body — preview titles + senders only. Email previews regularly contain reset links, OTPs, and other things the user wouldn't want narrated.
- Don't speculate about the user's day from calendar metadata ("looks busy!"). Stick to facts.
