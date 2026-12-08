#!/usr/bin/env bash
# Pinned test models for the on-device tests: small real GGUF files, one per KV-cache type,
# each fixed to a Hugging Face commit and checked against its size and SHA-256.
#
#   tools/fetch-test-fixtures.sh [dir]          # download into dir, keeping files that already match
#   tools/fetch-test-fixtures.sh --push [dir]   # push the files in dir to an emulator
#
# dir defaults to $TEST_FIXTURE_DIR, else ~/.cache/axon-test-fixtures. --push checks every file
# against its pin again, then puts it at /data/local/tmp/axon-fixtures/<id>.<extension> on the
# device, and the dense model also at /data/local/tmp/llamacpp-test.gguf, the path the
# :llama-cpp androidTests read. It downloads nothing: run the plain form first.
#
# --push goes to ANDROID_SERIAL (default emulator-5554) and refuses any serial that does not
# start with emulator-: test files, and the connected tests that use them, never go to a phone.
#
# Exit status: 0 when every fixture is in place; 1 when any is missing, failed to download or
# does not match its pin (the others are still fetched or pushed); 2 for a usage error or a
# refused or absent device.
set -euo pipefail

# One fixture per line: id, Hugging Face repo, commit, file, size in bytes, SHA-256. This table
# is the only copy of the pins. What each id exercises:
#   dense      attention only (Qwen3)
#   swa        sliding-window attention layers between global ones (Gemma 3)
#   recurrent  Mamba-2 state layers next to attention (Granite 4.0 H)
#   conv       short-convolution layers next to attention (LFM2.5)
#   qwen35     gated DeltaNet layers next to attention (Qwen3.5)
FIXTURES=(
    "dense     ggml-org/Qwen3-0.6B-GGUF            afe8ad3577aa22500b3cd1c880f153b3b0e1cae8 Qwen3-0.6B-Q4_0.gguf           428970080 da2572f16c06133561ce56accaa822216f2391ef4d37fba427801cd6736417d4"
    "swa       ggml-org/gemma-3-270m-it-GGUF       e7647be17ae1108f2f605ed061ca0608b171afff gemma-3-270m-it-Q8_0.gguf      291545600 0ef57d2c838458a1952664260dcba38e5bdda37494f3af732f06e4add24068e3"
    "recurrent ibm-granite/granite-4.0-h-350m-GGUF ddc201ef6faff3b04a26f28055fe61cba9a8f9e7 granite-4.0-h-350m-Q4_K_M.gguf 222662560 0a8d6a7373602fadfba274a640ba784b86cc6847f1c67f1b0a90fa2ec266b7fb"
    "conv      LiquidAI/LFM2.5-350M-GGUF           657e078c94084481950a2d555a941481f715536b LFM2.5-350M-Q4_0.gguf          219309792 85e32858daafad55b7bcd6b97a1343ee0661188e8036f9862d14d6b563142f50"
    "qwen35    unsloth/Qwen3.5-0.8B-GGUF           6ab461498e2023f6e3c1baea90a8f0fe38ab64d0 Qwen3.5-0.8B-Q4_0.gguf         507154688 444406ddd926550c724ec18d5120a9d40ded44908a063b0e66e9a7e5464c652c"
)
DEVICE_DIR=/data/local/tmp/axon-fixtures
LLAMA_CPP_FIXTURE=/data/local/tmp/llamacpp-test.gguf

usage() {
    echo "usage: tools/fetch-test-fixtures.sh [--push] [dir]" >&2
    exit 2
}

PUSH=0
if [ "${1:-}" = "--push" ]; then
    PUSH=1
    shift
fi
[ $# -le 1 ] || usage
case "${1:-}" in -*) usage ;; esac
DIR="${1:-${TEST_FIXTURE_DIR:-$HOME/.cache/axon-test-fixtures}}"

if [ "$PUSH" -eq 1 ]; then
    SERIAL="${ANDROID_SERIAL:-emulator-5554}"
    case "$SERIAL" in
        emulator-*) ;;
        *) echo "fetch-test-fixtures: refusing to push to $SERIAL (emulators only)" >&2; exit 2 ;;
    esac
    # Git Bash rewrites every argument that looks like a POSIX path, /data/local/tmp/...
    # included, into a Windows path before adb.exe sees it. Rewriting is off for adb, so local
    # files are pushed by bare name from inside $DIR, which needs none.
    device_adb() { MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL='*' "${ADB:-adb}" -s "$SERIAL" "$@"; }
    if [ "$(device_adb get-state 2>/dev/null | tr -d '\r')" != "device" ]; then
        echo "fetch-test-fixtures: $SERIAL is not connected" >&2
        exit 2
    fi
    if [ ! -d "$DIR" ]; then
        echo "fetch-test-fixtures: no $DIR - run tools/fetch-test-fixtures.sh first" >&2
        exit 1
    fi
else
    mkdir -p "$DIR"
fi
DIR="$(cd "$DIR" && pwd)"

size_of() { wc -c < "$1" | tr -d ' '; }

sha256_of() {
    if command -v sha256sum >/dev/null 2>&1; then
        sha256sum < "$1" | awk '{print $1}'
    else
        shasum -a 256 < "$1" | awk '{print $1}'
    fi
}

# True when file $1 has exactly size $2 and SHA-256 $3.
matches() { [ -f "$1" ] && [ "$(size_of "$1")" = "$2" ] && [ "$(sha256_of "$1")" = "$3" ]; }

summary() { printf '%-9s  %-30s  %s\n' "$1" "$2" "$3"; }

# A progress bar on a terminal; only errors in a CI log.
if [ -t 2 ]; then progress=(--progress-bar); else progress=(--silent --show-error); fi

fetch_fixture() {
    local id="$1" repo="$2" commit="$3" file="$4" bytes="$5" sha="$6"
    local dest="$DIR/$file" part="$DIR/$file.part" got_bytes got_sha
    local url="https://huggingface.co/$repo/resolve/$commit/$file"
    if matches "$dest" "$bytes" "$sha"; then
        summary "$id" "$file" "ok, already here"
        return 0
    fi
    rm -f "$dest"
    # curl -C - resumes a .part an earlier run left. One already at full size is checked as it
    # is (asking to resume past the end is an HTTP error), and one longer than the file starts over.
    if [ -f "$part" ] && [ "$(size_of "$part")" -gt "$bytes" ]; then
        rm -f "$part"
    fi
    if [ ! -f "$part" ] || [ "$(size_of "$part")" -lt "$bytes" ]; then
        echo "downloading $url ($bytes bytes)"
        if ! curl -L --fail --retry 5 -C - "${progress[@]}" -o "$part" "$url"; then
            summary "$id" "$file" "FAILED: could not download $url"
            return 1
        fi
    fi
    got_bytes="$(size_of "$part")"
    got_sha="$(sha256_of "$part")"
    if [ "$got_bytes" != "$bytes" ] || [ "$got_sha" != "$sha" ]; then
        # Removed, so the next run starts this file over instead of resuming a bad one.
        rm -f "$part"
        summary "$id" "$file" "FAILED: got $got_bytes bytes with SHA-256 $got_sha"
        return 1
    fi
    mv -f "$part" "$dest" || return 1
    summary "$id" "$file" "ok, downloaded"
}

push_fixture() {
    local id="$1" file="$2" bytes="$3" sha="$4" remote
    if ! matches "$DIR/$file" "$bytes" "$sha"; then
        summary "$id" "$file" "FAILED: not in $DIR or not the pinned file - run without --push first"
        return 1
    fi
    # Named by id with the file's own extension, so a fixture that is not a GGUF keeps its type.
    local remotes=("$DEVICE_DIR/$id.${file##*.}")
    if [ "$id" = dense ]; then
        remotes+=("$LLAMA_CPP_FIXTURE")
    fi
    for remote in "${remotes[@]}"; do
        if ! device_adb push "$file" "$remote" >/dev/null; then
            summary "$id" "$file" "FAILED: adb push to $SERIAL:$remote"
            return 1
        fi
    done
    summary "$id" "$file" "pushed to ${remotes[*]}"
}

if [ "$PUSH" -eq 1 ]; then
    cd "$DIR"
fi
failed=0
for entry in "${FIXTURES[@]}"; do
    read -r id repo commit file bytes sha <<<"$entry"
    if [ "$PUSH" -eq 1 ]; then
        push_fixture "$id" "$file" "$bytes" "$sha" || failed=1
    else
        fetch_fixture "$id" "$repo" "$commit" "$file" "$bytes" "$sha" || failed=1
    fi
done

if [ "$failed" -ne 0 ]; then
    echo "fetch-test-fixtures: FAILED - see the lines above" >&2
    exit 1
fi
if [ "$PUSH" -eq 1 ]; then
    echo "fetch-test-fixtures: every fixture is on $SERIAL"
else
    echo "fetch-test-fixtures: every fixture is in $DIR"
fi
