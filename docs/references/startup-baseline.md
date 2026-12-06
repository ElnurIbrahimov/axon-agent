# Startup baseline (cold start to RouteActivity)

First recorded measurement for the fork (improvement I7.1, 2026-10-12). Reproduce with:

```bash
tools/startup_bench.sh            # picks any ready device; -n N for more runs
tools/startup_bench.sh --serial <serial>   # a test phone once USB debugging is authorized
```

The script force-stops the app between runs, calls `am start -W`, and reports
min / median / max over `TotalTime`.

## Recorded numbers

| Date | Device | Build | min | median | max | n |
|------|--------|-------|-----|--------|-----|---|
| 2026-10-12 | emulator `aura_test` (x86_64, API 30) | debug | 632 ms | **711 ms** | 1070 ms | 5 |
| 2026-11-09 | a test phone `<serial>` (arm64, Android 16) | release `full` arm64 (444d54d9), installed over existing data | 308 ms | **345 ms** | 420 ms | 10 |

Manual spot-check the same day: 1043 ms cold / 768 ms warm (`am start -W`).

The 2026-11-09 row is the first real-device number (review plan D29), taken right after the
install on the owner's phone with its real database, so it includes whatever `onCreate` does
with a full data set. It is not comparable with the emulator debug row. Not taken: the
macrobenchmark and a Perfetto trace of `AxonApp.onCreate`, because the macrobenchmark runs as
an instrumented test, which is not run on the owner's phone.

## Caveats

- Emulator x86_64 numbers are a *relative* signal only - a test phone (arm64, release build)
  will differ substantially. Re-run with `--serial` when the phone is attached, and prefer
  the future macrobenchmark module (improvement I7.2) for publishable numbers.
- Debug builds carry no R8/startup profile; the release build is the real product.
- `TotalTime` includes Activity record→first-frame; it is the adb-visible proxy for what
  a user perceives on tap.

## What changes startup (re-measure after these)

- New eager work in `AxonApp.onCreate` (startup init: DB maintenance, sweeps, worker
  scheduling, reconnects) - keep additions lazy or marker-gated.
- New screens/dependencies on the RouteActivity path.
- Baseline profile refresh (I7.2) - record before/after here.
- The ChatService decomposition (I8) - move-only refactors should be no-op, but verify.

## Macrobenchmark (I7.2)

Release-like, profileable measurements live in the `:benchmark` module (`com.android.test`)
and drive the `:app` **benchmark** build type (release-equivalent R8, non-debuggable,
`profileable`), installed as its own package `excp.rikkahub.benchmark` next to the release app
rather than over it. Debug-key-signed test APK; target app signed with the release key.

```bash
# cold + warm startup (5 iterations each)
./gradlew :benchmark:connectedBenchmarkAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=me.rerere.rikkahub.benchmark.StartupBenchmark \
  -Pandroid.testInstrumentationRunnerArguments.androidx.benchmark.suppressErrors=EMULATOR,LOW-BATTERY
```

Emulators trip macrobenchmark's EMULATOR/LOW-BATTERY guards - the suppress flag is
mandatory there, and numbers are a *relative* signal only.

### Recorded macrobenchmark numbers

| Date | Device | Variant | test | min | median | max |
|------|--------|---------|------|-----|--------|-----|
| 2026-10-12 | emulator `aura_test` (x86_64, API 30) | benchmark (R8 + baseline profile shipped) | `startupCold` | 847.8 ms | **912.9 ms** | 2406.3 ms |
| 2026-10-12 | emulator `aura_test` | benchmark | `startupWarm` | 115.6 ms | **127.9 ms** | 132.5 ms |
| 2026-10-13 (post dig-remediation, profile regen'd) | emulator `aura_test` | benchmark | `startupCold` | 983.3 ms | **1,158.8 ms** | 2,173.2 ms |
| 2026-10-13 (post dig-remediation, profile regen'd) | emulator `aura_test` | benchmark | `startupWarm` | 121.3 ms | **148.9 ms** | 193.0 ms |

Cold iteration 0 carries the first-run profile-install/dexopt cost (the 2.4 s max); the
remaining iterations cluster ~850-950 ms. `timeToInitialDisplay` of the route shell.
The 2026-10-13 rows were measured on a loaded dev machine (emulator + concurrent builds);
the cold median also includes the first-boot re-dexopt of the regen'd profile. Treat the
absolute values as directional - re-measure on an idle machine before drawing conclusions.

## Baseline profile (I7.2)

- Shipped at `app/src/main/baselineProfiles/baseline-prof.txt` (HSPL text, ~25k rules), refreshed
  on 2026-12-06: `BaselineProfileGenerator` ran on a CI emulator (API 35, x86_64; temporary
  regen run 47619203474) against the benchmark build of `da83d8f`, covering cold start into
  `AxonApp` and `RouteActivity` (123 `AxonApp` rules; none left for the old `RikkaHubApp`), the
  drawer, Today and the drawer's chat list. That emulator had no long chat to scroll, so the
  previous profile's rules the run did not produce were kept where their classes and files still
  exist (3,187, mostly the chat screen), the 70 that name deleted classes or files were dropped,
  and where both had a rule the fresh run's flags were kept. `tools/check-profile-liveness.sh
  --strict` passes (697 app classes, 0 stale). For a complete refresh run the ritual below on an
  AVD seeded with a long chat (restore a backup, leave that chat open), or the chat journey
  scrolls an empty list. `androidx.profileinstaller` is an `:app` dependency so the packaged
  profile is applied on devices that don't compile it at install.
- Packaging is auto by AGP: the raw file merges with R8's generated profile
  (`app/build/intermediates/merged_art_profile/<variant>/`) and compiles to
  `assets/dexopt/baseline.prof` in the APK. Verify after any change:
  `unzip -l app/build/outputs/apk/full/benchmark/app-full-arm64-v8a-benchmark.apk | grep dexopt`.

### Refresh ritual (new startup-path screens, dependency bumps, nav changes)

```bash
# 1. Generate (emulator or device). The connected task's UTP pull is unreliable here;
#    the manual path below is the dependable one:
# The app has full/foss flavors and per-ABI splits: <abi> is x86_64 on the emulator,
# arm64-v8a on a phone (add -Prikkahub.universalApk=true for one fat APK instead).
./gradlew :app:assembleFullBenchmark :benchmark:assembleBenchmark
adb install -r -t app/build/outputs/apk/full/benchmark/app-full-<abi>-benchmark.apk
adb install -r -t benchmark/build/outputs/apk/benchmark/benchmark-benchmark.apk
adb shell rm -rf /sdcard/bpout && adb shell mkdir -p /sdcard/bpout
adb shell "am instrument -w -r \
  -e class me.rerere.rikkahub.benchmark.BaselineProfileGenerator \
  -e additionalTestOutputDir /sdcard/bpout \
  -e androidx.benchmark.suppressErrors EMULATOR,LOW-BATTERY \
  me.rerere.rikkahub.benchmark/androidx.test.runner.AndroidJUnitRunner"
adb pull /sdcard/bpout/BaselineProfileGenerator_generate-baseline-prof.txt \
  app/src/main/baselineProfiles/baseline-prof.txt
# 2. Rebuild, verify merge line count grew and dexopt assets exist, re-run StartupBenchmark
#    and add a before/after row to the tables above.
```

## Tooling (dig 10 F-11)

- `tools/macrobench.sh [--boot <avd>] [--class <fqcn>]` - one-command macrobenchmark run on
  an attached device/emulator; extracts the median lines and points at the raw JSON. Skips
  cleanly with no device.
- `tools/check-profile-liveness.sh [--strict]` - warn-only freshness guard: every class the
  shipped profile names is checked against all Kotlin sources (facades and generated names
  filtered). Run it after refactors that rename or delete classes; regenerate the profile
  with the ritual above when it reports stale entries.
