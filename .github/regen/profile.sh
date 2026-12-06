#!/usr/bin/env bash
# Runs on the emulator runner: installs the benchmark build and the :benchmark test APK, runs
# BaselineProfileGenerator, and prints the generated profile (gzip + base64) between markers.
set -u
APP=app/build/outputs/apk/full/benchmark/app-full-x86_64-benchmark.apk
TEST=benchmark/build/outputs/apk/benchmark/benchmark-benchmark.apk
ls -l "$APP" "$TEST" || exit 1
adb install -r -t "$APP" || exit 1
adb install -r -t "$TEST" || exit 1
adb shell am instrument -w -r \
  -e class me.rerere.rikkahub.benchmark.BaselineProfileGenerator \
  -e androidx.benchmark.suppressErrors EMULATOR,LOW-BATTERY \
  me.rerere.rikkahub.benchmark/androidx.test.runner.AndroidJUnitRunner | tee instrument.log
grep -E "OK \(|FAILURES|INSTRUMENTATION_FAILED|Error" instrument.log | head -20
adb shell 'find /sdcard/ /storage/emulated/0/ -name "*baseline-prof*.txt" 2>/dev/null' | tr -d '\r' | sort -u | tee found.txt
f=$(grep -v startup found.txt | head -1)
[ -n "$f" ] || { echo "regen: no baseline profile was written"; exit 1; }
adb pull "$f" generated-baseline-prof.txt || exit 1
echo "regen: pulled $f ($(wc -l < generated-baseline-prof.txt) lines)"
echo "PROFILE-BEGIN"; gzip -9c generated-baseline-prof.txt | base64 -w 120; echo "PROFILE-END"
