#!/usr/bin/env bash
# 2026-10-12 (improvement I3.4) - dry-run eval smoke: proves the runner + fixture pipeline
# WITHOUT network or keys. Deliberately NOT part of tools/verify.sh (the gate must not
# depend on a Python interpreter resolving - see its header). Run this after touching any
# prompt, pipeline, tool description, or model-routing code.
set -euo pipefail
cd "$(dirname "$0")/.."

# A bare `python` exists on git-bash but not on a stock Debian/Ubuntu host, the nightly CI
# runner included (tools/release.sh hit the same thing). Resolve once; PYTHON overrides.
PY=""
for candidate in "${PYTHON:-}" python3 python; do
    if [ -n "$candidate" ] && command -v "$candidate" >/dev/null 2>&1; then
        PY="$candidate"
        break
    fi
done
if [ -z "$PY" ]; then
    echo "eval-smoke: no python3 or python on PATH (set PYTHON=/path/to/python)" >&2
    exit 1
fi

"$PY" tools/evals/self_test.py
"$PY" tools/evals/run_evals.py --dry-run
echo "eval-smoke: dry-run pipeline green (live suites: see tools/evals/README.md)"
