# Agent instructions (AGENTS.md)

This file is for coding agents working in this repository. Human contribution rules live in
[CONTRIBUTING.md](CONTRIBUTING.md); security reporting in [SECURITY.md](SECURITY.md).

## Contract

1. **Read before writing.** The repository and its gate output are authoritative; do not
   assume prior narration, stale plans or memory summaries are current.
2. **Verify every claim.** Run the matching gate command and quote its output. No "should
   work", no unverified environment blame, no completion without evidence.
3. **Small, reviewable changes.** One concern per commit, tagged with the audit item it
   closes. Build-config changes are their own batch.
4. **Do not fabricate capabilities.** If a provider/API cannot do something, document the
   deviation with revisit conditions; never invent checksums, dates or benchmark numbers.
5. **Default deny.** New tools require a policy classification, an approval test and a
   `docs/references/tool-surface.md` line.
6. **Comment markers.** Do not add `deep-\d+`, `Ten-lens` or `SOTA-\d` markers; link to the
   doc/issue instead. `CommentMarkerBudgetTest` enforces the baseline.
7. **Tests red?** Check for stale Gradle/Kotlin daemons and empty output before changing
   code; re-run once cleanly, then treat it as a real failure.
8. **Batch verification is allowed only when the human authorizes batching.** Group low-risk
   items, run the full suite once per batch, and report each item's evidence.
9. **The installed branch is never red.** Work lands on a batch branch, never straight on
   `my-agent`. `my-agent` moves only through `tools/ff-my-agent.sh <branch>`, which refuses
   unless a `tools/verify.sh` fast or full log graded exactly that branch tip on a clean tree
   and ended "all gates green", or (`--ci <run id>`) a green verify-fast run on the public repo
   graded exactly that tip's tree (see `docs/references/gates.md`, "Gate discipline").

## Useful entry points

- Plan and progress: a local, git-ignored notes folder (not in the repo).
- Verification: `tools/verify.sh`, `tools/verify-instrumented.sh`, `tools/release.sh`.
- Security/architecture docs: `docs/references/`.
