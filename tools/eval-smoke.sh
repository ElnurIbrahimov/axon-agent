#!/usr/bin/env bash
# 2026-10-12 (improvement I3.4) - dry-run eval smoke: proves the runner + fixture pipeline
# WITHOUT network or keys. Deliberately NOT part of tools/verify.sh (the gate must not
# depend on a Python interpreter resolving - see its header). Run this after touching any
# prompt, pipeline, tool description, or model-routing code.
set -euo pipefail
cd "$(dirname "$0")/.."

python tools/evals/self_test.py
python tools/evals/run_evals.py --dry-run
echo "eval-smoke: dry-run pipeline green (live suites: see tools/evals/README.md)"
