# Team — each assistant's own sub-agents

Every assistant can carry a roster of sub-agent teammates (a researcher, a writer, a critic, one of
his other assistants). The main agent hands them work, they run side by side in their own child
chats, and one joined answer comes back. He can also name one himself with `@Name`.

Design source: the sub-agents blueprint (report 07, section 2) of the 2026-11-23 premium review.
This page records the design as built in batch 4; the tool parameters are also listed under
"Parameter changes" in [tool-surface.md](tool-surface.md).

## Data model

A roster entry and a shared library entry are the **same record**, `SubAgentProfile`
(`subagent/SubAgentRun.kt`). Every field added for teams has a default, so JSON saved before them
decodes unchanged.

| Field | Meaning |
|---|---|
| `id`, `name`, `description` | identity; `description` ("what it's good at") is what the main agent routes on |
| `systemPrompt` | its persona; becomes the child chat's system prompt |
| `modelId` | null = the main agent's model |
| `enabled` | off = never offered |
| `linkedAssistantId` | run **as** that assistant (its instructions, model, tools, memory) instead of the fields here |
| `avatar`, `accent` | an emoji and an `AgentColors` kiln name for the roster row and the card |
| `tools` | its abilities; null = the safe narrow default. Only tools that can run unattended |
| `readsWeb` | his grant: plain GET web reads for this agent's runs |
| `memory` | `"none"` (default), `"shared"` (the main agent's scope) or `"own"` (a linked assistant's). A String, not an enum, so an unknown value can never break the decode |
| `maxTrips`, `timeoutSeconds`, `maxTokensPerRun` | per-run limits; null = the defaults below |
| `autoDelegate` | false = only when he `@mentions` it |
| `lessons` | "Teach": short lessons from his corrections, at most 10, part of its instructions |

Where they live:
- **An assistant's roster** is `Assistant.subAgents`, inside the assistants JSON list in DataStore.
  No Room table, no migration. It is edited in the side panel, whose roster section shows the
  current assistant's sub-agents with their live state (`ui/components/subagent/`).
- **The shared library** is `Settings.subAgents`, edited on Settings › Shared sub-agents
  (`SettingSubAgentsPage`). Every assistant can use it; the add sheet's "Shared ▸" copies one into a
  roster.
- **Resolution order:** the calling assistant's roster first, then the shared library. The roster
  wins on a name. The resolved profile is **snapshotted at dispatch**; editing the roster mid-run
  changes nothing for that run.

**Decode safety.** The settings store drops an assistant that does not decode
(`decodeListTolerant`). `Assistant.subAgents` therefore uses `LenientSubAgentListSerializer`: the
roster is read entry by entry, a broken entry is skipped and logged, the other entries and the
assistant stay, and a roster that is not a list reads as empty. Encoding is the plain list.

A run (`SubAgentRun`) records `teamId` (the dispatch call's id), `agentId` (the roster entry),
`childConversationId` (its transcript) and `parentToolCallId` (the card that follows it). The ledger
row carries `team_id`, `agent_id` and `child_conversation_id` in its metadata, so a run can be found
again after process death.

## Runtime

**One tool, no new names.** `subagent_dispatch` gains `tasks: [{agent, task, label}]` (at most 6)
and `wait: "all" | "any"` (default `all`); `task` stays for a single dispatch. The tool count does
not change.

- **One approval.** The approval card lists every member with its brief, tools and limits. The tool
  keeps its `CHAT_SCOPE_ONLY` floor; "Allow in this chat" is the strongest grant.
- **Parallel lanes.** Each member is a normal run in its own child chat, started together. Admission
  uses the same mutex and caps as single runs: members over the cap wait as **Queued**, they are not
  rejected. A `local:` model gets one provider slot; remote models get the cap.
- **A single join.** Foreground: the call waits for the team (`awaitAll`) inside the 15-minute
  envelope and returns one envelope. Background: the call returns at once, and the **last** member
  to finish posts **one** parent message with one `SubAgentResult` part per member (an atomic
  latch, not a registry race). One wake instead of N.
- **The envelope.** `{team, status, members:[{id, agent, status, result, error, steps, tools_used,
  tokens, seconds}], note}`. Each `result` is capped at `min(6 KB, 28 KB / N)` with the in-band
  marker; the note points at `subagent_get(id)` for the full text. `tools_used` ("searched 3, read
  4") lets the main agent spot a member that claims sources it never read.
- **The child.** The persona goes into the child's system prompt (stable per agent, so its runs
  share a cache prefix), the model into `chatModelId`, memory per the `memory` field (default off).
  The main agent always writes the brief; the child does not see the parent chat.
- **Stop.** Stop on the parent takes the whole team. Each member row has its own Stop; the team
  carries on and the join reports `CANCELLED (stopped by you)`.

**Cache.** The roster appears only in the `subagent_dispatch` description and its `agent`
parameter, in roster order, with no live data: it changes only when he edits a roster. There is no
roster block in the system prompt and no injected cue. When an assistant has an enabled roster,
`subagent_dispatch` joins its core tools for every step (no `tool_search` first); the core set
itself does not change.

## Caps

| Scope | Cap |
|---|---|
| Members per call | `tasks` ≤ 6 |
| Running at once | per assistant `maxConcurrentSubAgents` (default 3, 1-8); all assistants 30 |
| Per member (lane) | `maxTrips` (default 12, max 30), `timeoutSeconds` (default 300, max 1800), `maxTokensPerRun` (force-stops like the assistant's hard cap) |
| Per team (message) | the sum of its members |
| Per day | 5M sub-agent tokens, plus $3 (`DAILY_USD_BUDGET`) on pay-per-token models; Codex, Grok and Gemini sign-ins and on-phone models count tokens only (`SubAgentBudget`). A live check from the running tallies stops a team mid-run, not only at the end. A run log that cannot be read refuses dispatch (`budget_unknown`). |
| Depth | 1: a child can never dispatch |

The tool description asks for a team only for independent sub-tasks, usually 2-3 members.

## Consent via @mention

`@Name` in **his latest message** is both a hint and **consent** for a dispatch to that agent,
modelled on `ownerAskedToRemember`. Only roster names count, only his own message counts (never
tool output or a web page), and outside text arriving in the same turn cancels it. Agents with
`autoDelegate = false` are listed in the description as "only when the owner names it". The composer
offers roster names after `@` in a one-to-one chat.

## The live card

`SubAgentLive` (`subagent/SubAgentLive.kt`) is a `StateFlow<Map<runId, MemberLive>>` the engine
publishes from each child chat (sampled), released in `finally`. The in-chat team card follows its
own `parentToolCallId`; the roster row follows `agentId`.

- **Placement.** Once approved, the card is a content block, never folded into "Worked through N
  steps". While approval is pending it stays in the steps, where the approval card is.
- **Header.** "Team · 2 working, 1 queued · 0:42 · 18k tokens · $0.004 · Stop all".
- **Rows.** Avatar and name, a state chip (`MemberState`: Queued, Thinking, "Searching the web",
  Writing, Done, Failed, Stopped, Needs you), plan progress or step count, a line or two of live
  text, elapsed time, Stop, and Open.
- **Done.** Each row folds to its first sentence plus Open; the footer reads "3 done · 1m 12s ·
  $0.006". A background team's join message renders as the same compact card.
- **Fallback.** After the live entry is gone (LRU, process death) the card reads the registry, then
  the ledger plus the child chat.

## Read-only transcripts

Open goes to the member's child chat, a normal chat, so all step and tool rendering is reused. A
sub-agent child opens in **log mode**: a bar ("<Agent>'s work for '<parent title>' · Back")
replaces the composer. Typing into a live headless child would race the engine's harvest and run
under the child's auto-approve, so there is no composer at all. Runs opens the child, not the
parent. `[Sub-agent] ` chats are hidden from the drawer's Recents; they are reached from the roster,
the card and Runs.

## Retention

A team leaves one child chat per member. The nightly maintenance worker (`DatabaseMaintenanceWorker`,
charging and idle) runs `pruneFinishedSubAgentChats` (`subagent/SubAgentChildRetention.kt`):

- **Candidates:** chats titled `[Sub-agent] …`, plus any chat the registry knows as a run's child.
- **Kept:** pinned and locked chats, rooms, and the chat of any run still pending or running, still
  generating, or still marked headless. Nothing runs before the locked-chat list has loaded.
- **Pruned:** the rest, once last touched 14 days ago or more (`RETENTION_MS`).
- **How:** each chat is re-checked right before it goes, then deleted through
  `ChatService.deleteConversation`, the same cancel-aware path as a delete by hand (its files wait
  in the chat trash for the undo window). One failure is logged and the rest carry on.

## Safety rules

- **Unattended-only tools.** Children are headless and unattended-only; they never ask for
  approval. The tool scope drops every `ALWAYS_ASK`, `NO_ALWAYS_ALLOW`, `UNATTENDED_FORBIDDEN` and
  `mcp__*` tool (`SubAgentToolScopes`), and the edit sheet offers only tools that can run
  unattended ("Runs on its own; tools that need your OK are not offered").
- **No screen tools.** `DeviceLock.SCREEN_TOOLS` are `UNATTENDED_FORBIDDEN` and never offered in the
  ability picker. A sub-agent cannot drive the phone.
- **Web reads are a grant.** `readsWeb` allows GET reads only, and never together with a
  `PRIVATE_READS` tool in the same child (private data plus the open web is an exfiltration path).
- **Resume re-applies scopes.** Headless, unattended-only, tool scope, trips and persona live in
  memory; only the headless mark persists. A resume after process death must re-apply all of them
  **before** sending "continue" into the child. Without them the child would run with the full tool
  surface and auto-approve.
- **No owner style from briefs.** Sub-agent briefs are app-origin turns; `StyleTracker` does not
  record them as his writing.
- **Linked assistant deleted.** A run linked to a deleted assistant fails loudly. Doctor's
  "Assistant teams" row names every roster entry whose model no longer exists or whose linked
  assistant was deleted (`subAgentRosterStatus`), next to the "Shared sub-agents" row for the
  library.
