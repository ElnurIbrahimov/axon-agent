# Forge — the skill foundry

Where: **Skills page → Forge section**. Opt-in (nightly passes are OFF by default).

## What it does

One pass (nightly while enabled, or on demand via **Run now**):

1. **Mine** the last 30 days of the owner's own chats (`TrajectoryMiner`): each turn's request
   and the tools it used, grouped into repeated tool sequences. Only the chats the Journal also
   reads go in (`getRecentConversationsAll(ownOnly = true)`): incognito, locked and machine-made
   chats (scheduled jobs, sub-agents, external automations, drafts, skill tests) stay out.
   Tool results are not part of a turn's record.
2. **Draft** exactly one skill: a headless conversation on the active assistant receives
   the digest and must answer with a single JSON object (`name`, `title`, `description`,
   `body = SKILL.md text`, `rationale`, `evidence`). Strict validation: slug rules,
   collision check against installed skills, size caps, and a secret scan
   (`SecretRedactor`) — a credential-shaped draft is refused outright.
3. **Test** the draft through the existing skill sandbox (`SkillTestRunner`): the body is
   fed directly (no install needed) and the result is recorded on the proposal
   (`testPassed` / `testNotes`).
4. **Stage** it as a proposal under `files/forge/pending/<id>/`. A notification announces
   it.

Nothing is installed at any point. The Skills page lists pending proposals with the test
badge; **Approve & install** copies the bundle into the live skills directory through the
atomic multi-file writer and stamps `.forge-meta.json` provenance (model, evidence,
rationale, test outcome); **Reject** discards the staging copy. Decisions land in a
bounded (`50`) `forge/history.json`.

## Safety properties

- Propose-only: the engine contains no install path (pinned by source scan).
- Staging dirs and ids are path-validated; `proposal.json` is written last so a crash
  never leaves a half-valid proposal.
- Pending drafts are deliberately **not** part of backups (regenerable); approved skills
  live in `files/skills` which is backed up.
- One pass at a time (static mutex): "Run now" cannot race the nightly worker.
- The nightly schedule requires battery-not-low and is cancelled when the toggle is off.

## Files

- `data/forge/` — `ForgeModels`, `ForgeMiner` (pure), `ForgeDrafter` (pure), `ForgeStore`,
  `ForgeApplier`, `ForgeEngine`.
- `service/ForgeWorker.kt` — scheduling + notification.
- `ui/pages/extensions/skills/ForgeSection.kt` + `SkillsVM` forge state.
- Settings: `forgeEnabled`, `forgeLastRunAtMs`.

## Known limits (v1)

- One proposal per pass; a rejected draft waits for the next pass.
- Test "pass" means the harness conversation completed with a non-blank answer — a
  structural bar, not a guarantee of usefulness.
- Miner window and limits are constants (`MINING_WINDOW_DAYS = 30`, `MIN_RUNS_TO_FORGE = 5`).
