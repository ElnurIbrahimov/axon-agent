# Releases (local fork)

This fork cuts its own releases on the `my-agent` branch. **Nothing here is pushed to
upstream** (`ExTV/rikkahub-agent`); the tags exist only in the local clone.

> **History re-root (documented deviation).** On 2026-12-06 (the committer date of the root
> commit `262ed23`) this repository was restarted from a single root commit. The commits and
> tags of every release in the history table below (v2.6.0 to v2.8.93, recorded 2026-09-29 to
> 2026-10-29) predate that root: they do not exist here, so they can be neither checked out nor
> tagged. `tools/audit-release-history.sh` therefore reports an untagged row as LEGACY when it
> is dated before the re-root and no object in the repository has its commit hash; LEGACY rows
> pass by default and fail under `--strict`. A tag that exists, and every release cut after the
> re-root, is checked exactly as before. **Revisit** when the pre-re-root history is published
> into this repository (its commits and tags fetched here) or when those rows move out of this
> table into an archive; then drop the exception (`RELEASE_AUDIT_REROOT` in the script).

## How a release is cut

1. Bump `versionName` in `app/build.gradle.kts` (and `versionCode` only when a release must refuse
   a downgrade: it stays put so the previous APK installs over the new one as a rollback that keeps
   the data) (current: `284` / `"2.9.1-myagent"`). `DocDriftTest` asserts this line matches the build
   file, so update both in the same commit.
2. Commit as `chore: release <versionName> (<versionCode>)`. That commit **is** the release
   identity: the tag, the history table and `check_app_updates` all point at it.
3. Append the history row (`| v<versionName> | `<commit>` | ... |`) and commit it. The row
   must exist before the gate: `ReleasesTablePinTest` compares the last row against
   `app/build.gradle.kts`.
4. Run `bash tools/verify.sh --from-scratch` (full lane, started cold: `clean` first and no
   build cache, so every task it grades executes in this run). Per-fix commits may use
   `--fast`; the full lane is what gates a tag. `--from-scratch` exists because a gate graded on
   an earlier run's outputs proves nothing about the tree.
5. Build the signed APK: `./gradlew :app:assembleFullRelease -Prikkahub.requireReleaseSigning=true`
   (missing signing config is then a build failure, not an unsigned APK), and check it with
   `tools/check-apk-signer.sh <apk>`: one signer, the release key (pinned certificate SHA-256). The signing config reads
   `local.properties` and the keystore at `~/.android/rikkahub-release.jks`
   (both outside the repo). Without the flag, a missing keystore degrades to an **unsigned**
   release build with a warning - it never leaks into git. Verify `output-metadata.json` before shipping.
6. Tag the **release commit** (not HEAD, which is the docs-row commit):
   `git tag -a v<versionName> <release-commit> -m "local fork release <versionName> (versionCode N)"`.
   Annotated or lightweight both work; the target must be the release commit.
7. Confirm the history row records that same commit (the script asserts both ends).

`tools/release.sh [patch|minor] [--bump-code]` automates 1-7. `--skip-gate` requires
`ALLOW_UNVERIFIED_RELEASE=1` and prints a warning: a release whose only check is a
two-file string compare is not a release.

Release tags are deliberately **not** pushed: `origin` is the upstream fork point and
upstream has its own release line. The public snapshot repository has neither the release commits
nor the tags, so its nightly runs the audit with `RELEASE_AUDIT_SNAPSHOT=1`, which reports such a
row as NOT HERE instead of failing; in this clone a missing tag still fails.

## Release history

| Tag | Commit | Version | VersionCode | Date |
|-----|--------|---------|-------------|------|
| v2.6.0-myagent | `e1b32758` | 2.6.0-myagent | 189 | 2026-09-29 |
| v2.7.0-myagent | `bb499141` | 2.7.0-myagent | 190 | 2026-09-30 |
| v2.8.0-myagent | `a342e964` | 2.8.0-myagent | 191 | 2026-10-01 |
| v2.8.1-myagent | `7071ce46` | 2.8.1-myagent | 192 | 2026-10-01 |
| v2.8.2-myagent | `5b506759` | 2.8.2-myagent | 193 | 2026-10-01 |
| v2.8.3-myagent | `95b6d163` | 2.8.3-myagent | 194 | 2026-10-01 |
| v2.8.4-myagent | `fa7152d3` | 2.8.4-myagent | 195 | 2026-10-01 |
| v2.8.5-myagent | `b0f8553d` | 2.8.5-myagent | 196 | 2026-10-02 |
| v2.8.6-myagent | `ce3aea1f` | 2.8.6-myagent | 197 | 2026-10-02 |
| v2.8.7-myagent | `c3b118b3` | 2.8.7-myagent | 198 | 2026-10-02 |
| v2.8.8-myagent | `53f9c0ea` | 2.8.8-myagent | 199 | 2026-10-03 |
| v2.8.9-myagent | `bcd74b56` | 2.8.9-myagent | 200 | 2026-10-03 |
| v2.8.10-myagent | `eafd0d3d` | 2.8.10-myagent | 201 | 2026-10-03 |
| v2.8.11-myagent | `3f89ceaa` | 2.8.11-myagent | 202 | 2026-10-03 |
| v2.8.12-myagent | `c5e7047b` | 2.8.12-myagent | 203 | 2026-10-03 |
| v2.8.13-myagent | `98a379e8` | 2.8.13-myagent | 204 | 2026-10-03 |
| v2.8.14-myagent | `2bca000d` | 2.8.14-myagent | 205 | 2026-10-03 |
| v2.8.15-myagent | `73b23430` | 2.8.15-myagent | 206 | 2026-10-03 |
| v2.8.16-myagent | `020d3d9d` | 2.8.16-myagent | 207 | 2026-10-03 |
| v2.8.17-myagent | `1781d0e2` | 2.8.17-myagent | 208 | 2026-10-03 |
| v2.8.18-myagent | `ae74d100` | 2.8.18-myagent | 209 | 2026-10-03 |
| v2.8.19-myagent | `83f80a70` | 2.8.19-myagent | 210 | 2026-10-03 |
| v2.8.20-myagent | `e1cb2071` | 2.8.20-myagent | 211 | 2026-10-03 |
| v2.8.21-myagent | `f69df6a2` | 2.8.21-myagent | 212 | 2026-10-03 |
| v2.8.22-myagent | `ad78e4af` | 2.8.22-myagent | 213 | 2026-10-04 |
| v2.8.23-myagent | `47775dbf` | 2.8.23-myagent | 214 | 2026-10-04 |
| v2.8.24-myagent | `a406ffde` | 2.8.24-myagent | 215 | 2026-10-04 |
| v2.8.25-myagent | `94341903` | 2.8.25-myagent | 216 | 2026-10-05 |
| v2.8.26-myagent | `7ec0e7d4` | 2.8.26-myagent | 217 | 2026-10-05 |
| v2.8.27-myagent | `8e9c1cd2` | 2.8.27-myagent | 218 | 2026-10-06 |
| v2.8.28-myagent | `2ec714af` | 2.8.28-myagent | 219 | 2026-10-06 |
| v2.8.29-myagent | `860e0a2c` | 2.8.29-myagent | 220 | 2026-10-06 |
| v2.8.30-myagent | `3dd0731e` | 2.8.30-myagent | 221 | 2026-10-06 |
| v2.8.31-myagent | `e4d296aa` | 2.8.31-myagent | 222 | 2026-10-06 |
| v2.8.32-myagent | `f02cac19` | 2.8.32-myagent | 223 | 2026-10-06 |
| v2.8.33-myagent | `df283736` | 2.8.33-myagent | 224 | 2026-10-06 |
| v2.8.34-myagent | `71755118` | 2.8.34-myagent | 225 | 2026-10-06 |
| v2.8.35-myagent | `607b9922` | 2.8.35-myagent | 226 | 2026-10-06 |
| v2.8.36-myagent | `c83f4c3d` | 2.8.36-myagent | 227 | 2026-10-06 |
| v2.8.37-myagent | `fd5ecd2f` | 2.8.37-myagent | 228 | 2026-10-07 |
| v2.8.38-myagent | `d1d5c547` | 2.8.38-myagent | 229 | 2026-10-07 |
| v2.8.39-myagent | `6ef922a6` | 2.8.39-myagent | 230 | 2026-10-07 |
| v2.8.40-myagent | `1a12294e` | 2.8.40-myagent | 231 | 2026-10-07 |
| v2.8.41-myagent | `bebd0a48` | 2.8.41-myagent | 232 | 2026-10-07 |
| v2.8.42-myagent | `0a703af4` | 2.8.42-myagent | 233 | 2026-10-07 |
| v2.8.43-myagent | `89221eb4` | 2.8.43-myagent | 234 | 2026-10-07 |
| v2.8.44-myagent | `e512ced8` | 2.8.44-myagent | 235 | 2026-10-07 |
| v2.8.45-myagent | `57839edf` | 2.8.45-myagent | 236 | 2026-10-07 |
| v2.8.46-myagent | `c2427afd` | 2.8.46-myagent | 237 | 2026-10-07 |
| v2.8.47-myagent | `d4738eea` | 2.8.47-myagent | 238 | 2026-10-07 |
| v2.8.48-myagent | `05942617` | 2.8.48-myagent | 239 | 2026-10-07 |
| v2.8.49-myagent | `27dbf2f1` | 2.8.49-myagent | 240 | 2026-10-07 |
| v2.8.50-myagent | `ee1b68cd` | 2.8.50-myagent | 241 | 2026-10-07 |
| v2.8.51-myagent | `661a12cc` | 2.8.51-myagent | 242 | 2026-10-07 |
| v2.8.52-myagent | `a99539dc` | 2.8.52-myagent | 243 | 2026-10-08 |
| v2.8.53-myagent | `f1f39096` | 2.8.53-myagent | 244 | 2026-10-08 |
| v2.8.54-myagent | `585634e3` | 2.8.54-myagent | 245 | 2026-10-08 |
| v2.8.55-myagent | `32403053` | 2.8.55-myagent | 246 | 2026-10-08 |
| v2.8.56-myagent | `eede77f1` | 2.8.56-myagent | 247 | 2026-10-08 |
| v2.8.57-myagent | `08dc1215` | 2.8.57-myagent | 248 | 2026-10-08 |
| v2.8.58-myagent | `571a9b86` | 2.8.58-myagent | 249 | 2026-10-08 |
| v2.8.59-myagent | `3f901c9d` | 2.8.59-myagent | 250 | 2026-10-08 |
| v2.8.60-myagent | `b7233605` | 2.8.60-myagent | 251 | 2026-10-09 |
| v2.8.61-myagent | `ca3685e0` | 2.8.61-myagent | 252 | 2026-10-10 |
| v2.8.62-myagent | `d583f0de` | 2.8.62-myagent | 253 | 2026-10-10 |
| v2.8.63-myagent | `a67aaf91` | 2.8.63-myagent | 254 | 2026-10-10 |
| v2.8.64-myagent | `961230ab` | 2.8.64-myagent | 255 | 2026-10-10 |
| v2.8.65-myagent | `9f148e8f` | 2.8.65-myagent | 256 | 2026-10-10 |
| v2.8.66-myagent | `f314bf3a` | 2.8.66-myagent | 257 | 2026-10-10 |
| v2.8.67-myagent | `f2db379d` | 2.8.67-myagent | 258 | 2026-10-10 |
| v2.8.68-myagent | `46fd7cc7` | 2.8.68-myagent | 259 | 2026-10-10 |
| v2.8.69-myagent | `ecb5ddc8` | 2.8.69-myagent | 260 | 2026-10-10 |
| v2.8.70-myagent | `c8e8da05` | 2.8.70-myagent | 261 | 2026-10-11 |
| v2.8.71-myagent | `5b73d16c` | 2.8.71-myagent | 262 | 2026-10-11 |
| v2.8.72-myagent | `9c6bc99e` | 2.8.72-myagent | 263 | 2026-10-11 |
| v2.8.73-myagent | `9951ceac` | 2.8.73-myagent | 264 | 2026-10-12 |
| v2.8.74-myagent | `ce2c2785` | 2.8.74-myagent | 265 | 2026-10-12 |
| v2.8.75-myagent | `100cc054` | 2.8.75-myagent | 266 | 2026-10-12 |
| v2.8.76-myagent | `e3101ab4` | 2.8.76-myagent | 267 | 2026-10-13 |
| v2.8.77-myagent | `afb091eb` | 2.8.77-myagent | 268 | 2026-10-13 |
| v2.8.80-myagent | `51c900d7` | 2.8.80-myagent | 271 | 2026-10-13 |
| v2.8.81-myagent | `cc76dd4f` | 2.8.81-myagent | 272 | 2026-10-14 |
| v2.8.82-myagent | `13a73427` | 2.8.82-myagent | 273 | 2026-10-14 |
| v2.8.83-myagent | `657a31ac` | 2.8.83-myagent | 274 | 2026-10-14 |
| v2.8.84-myagent | `2d27a2a1` | 2.8.84-myagent | 275 | 2026-10-14 |
| v2.8.85-myagent | `6ad0f13e` | 2.8.85-myagent | 276 | 2026-10-15 |
| v2.8.86-myagent | `8fd08149` | 2.8.86-myagent | 277 | 2026-10-17 |
| v2.8.87-myagent | `2f9d1b41` | 2.8.87-myagent | 278 | 2026-10-17 |
| v2.8.88-myagent | `67438d4d` | 2.8.88-myagent | 279 | 2026-10-17 |
| v2.8.89-myagent | `1f07c76a` | 2.8.89-myagent | 280 | 2026-10-20 |
| v2.8.90-myagent | `fc27c7ce` | 2.8.90-myagent | 281 | 2026-10-22 |
| v2.8.91-myagent | `60c86b72` | 2.8.91-myagent | 282 | 2026-10-27 |
| v2.8.92-myagent | `98de95b4` | 2.8.92-myagent | 283 | 2026-10-28 |
| v2.8.93-myagent | `4ad02995` | 2.8.93-myagent | 284 | 2026-10-29 |
| v2.9.0-myagent | `467f02cd5` | 2.9.0-myagent | 284 | 2026-12-20 |
| v2.9.1-myagent | `2255db5e1` | 2.9.1-myagent | 284 | 2026-12-23 |

> v2.8.89 was tagged on **partial gate evidence** (owner time constraint), and says so here
> because the table is the release record. The `--from-scratch` full lane was attempted four
> times on 2026-10-20 and never finished green end to end: attempt 1 failed on 8 real lint
> errors (fixed in `1bad0e2d`), attempts 2-4 died on build infrastructure - Kotlin daemon
> `OutOfMemoryError`, then Kotlin plugin state corruption (`dirty-sources.txt` missing) caused
> by killing a build mid-compile. What was verified on this exact tree before the tag: `:app`
> + `:local-llm` compile green, `tools/verify.sh --lint` green (0 errors, 70 hints, baseline
> 668), and the 4,678-test suite green on its parent `672da033`.
>
> The release APK was cut on 2026-10-21: `:app:assembleFullRelease` BUILD SUCCESSFUL in 28m46s
> once the corrupted Kotlin incremental state was cleared, giving `app-full-arm64-v8a-release.apk`
> 59,369,334 B sha256 `3c21f5f326e0e9ba8c83faeb7a1b99d691530fd905e95d63423e47b40d92cad0`,
> apksigner-verified against `CN=RikkaHub Personal` - the same key every prior install uses, so
> `adb install -r` upgrades in place. The annotated tag `v2.8.89-myagent` points at the release
> commit `1f07c76a`, as this row records.
>
> **Still owed:** `tools/verify.sh --from-scratch` green before the next cut.
>
> Refinement pass 2026-10-21: the owed lane was attempted (local log). It
> failed in `coverage`
> (line 59.99% < 60.09% baseline - the AgentMemory/AILogging moves added uncovered `:ai`
> lines) and then in `compile`/`assemble+lint` (Gradle daemon disappeared; the host had
> ~1.3 GB free with two 4 GB daemons). The coverage regression is fixed by new `:ai` tests
> (`4afd799c`, now 61.02%); the gate itself now refuses to start below 3.5 GB free RAM
> (measured on the Windows host even under WSL) so the next attempt cannot masquerade as a
> product failure. On 2026-10-21 the host still measured < 1 GB free, so the green
> from-scratch run remains owed.

> versionCode 269/270 were burned mid-cycle without a release tag: 2.8.78 / 2.8.79 lived
> only in working commits (the last bump sits in `f382c85b`, a UI polish commit that never
> became a `chore: release`). The next tagged release was v2.8.80 (271).

## `check_app_updates` semantics

- The legacy in-app updater is **neutered, not removed**: `UPDATE_API_URL` is blanked in
  both build types (`app/build.gradle.kts`), and `UpdateChecker` returns a local stub
  without making any HTTP call. The settings toggle only controls that stub.
- An update check is **opt-in and manual** only: the `check_app_updates` LLM tool
  (Local Tools → Reliability, off by default like every tool). On an upstream-shaped build it
  performs a single GET to `https://api.github.com/repos/ExTV/rikkahub-agent/releases/latest`,
  compares the tag against `BuildConfig.VERSION_NAME`, and reports "up to date" or the newer
  version's details. **On this fork's builds it makes no request at all**: a `-myagent`
  version name means the upstream feed describes a different version line, so the tool answers
  `local_build` and says to sync from your own remote (audit-2026-10-23 6.6). It never
  downloads or installs anything.
- There are no background or scheduled update checks.
