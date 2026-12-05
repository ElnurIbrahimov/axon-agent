#!/usr/bin/env python3
"""RikkaHub behavior evals - a small, opt-in scenario harness.

Runs a JSONL suite of chat scenarios against any OpenAI-compatible endpoint and checks
programmatic assertions (contains / not_contains / regex / max_lines / min_chars). Use
--dry-run to validate the pipeline with canned fixtures (no network, no keys).

Env fallbacks: EVAL_BASE_URL, EVAL_API_KEY, EVAL_MODEL.

Exit codes: 0 = all scenarios passed, 1 = at least one failed, 2 = usage/setup error.
Reports are written to tools/evals/reports/ (gitignored) as JSON + Markdown.
"""

import argparse
import json
import os
import re
import sys
import time
import urllib.request
from pathlib import Path

EVAL_DIR = Path(__file__).resolve().parent
DEFAULT_SCENARIOS = EVAL_DIR / "scenarios" / "smoke.jsonl"
DEFAULT_FIXTURES = EVAL_DIR / "fixtures" / "dry_run.json"


def load_scenarios(path: Path):
    rows = []
    for line in path.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if line and not line.startswith("#"):
            rows.append(json.loads(line))
    return rows


def run_checks(scenario, text):
    results = []
    for chk in scenario.get("checks", []):
        kind = chk["type"]
        value = chk.get("value")
        if kind == "contains":
            ok = value in text
        elif kind == "not_contains":
            ok = value not in text
        elif kind == "regex":
            ok = re.search(value, text, re.M | re.S) is not None
        elif kind == "max_lines":
            ok = len([l for l in text.splitlines() if l.strip()]) <= int(value)
        elif kind == "min_chars":
            ok = len(text.strip()) >= int(value)
        else:
            ok = False
        results.append({"type": kind, "value": value, "ok": ok})
    return results


def chat_completion(base_url, api_key, model, messages, max_tokens, temperature):
    body = json.dumps({
        "model": model,
        "messages": messages,
        "max_tokens": max_tokens,
        "temperature": temperature,
    }).encode("utf-8")
    req = urllib.request.Request(
        base_url.rstrip("/") + "/chat/completions",
        data=body,
        headers={
            "Content-Type": "application/json",
            "Authorization": "Bearer " + (api_key or "none"),
            "User-Agent": "rikkahub-evals/1.0",
        },
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=120) as resp:
        data = json.loads(resp.read().decode("utf-8"))
    return data["choices"][0]["message"].get("content") or ""


def main():
    ap = argparse.ArgumentParser(description="RikkaHub behavior evals")
    ap.add_argument("--scenarios", default=str(DEFAULT_SCENARIOS))
    ap.add_argument("--base-url", default=os.environ.get("EVAL_BASE_URL", ""))
    ap.add_argument("--api-key", default=os.environ.get("EVAL_API_KEY", ""))
    ap.add_argument("--model", default=os.environ.get("EVAL_MODEL", ""))
    ap.add_argument("--dry-run", action="store_true",
                    help="use canned fixtures instead of calling a model")
    ap.add_argument("--fixtures", default=str(DEFAULT_FIXTURES))
    ap.add_argument("--report-dir", default=str(EVAL_DIR / "reports"))
    args = ap.parse_args()

    scenarios = load_scenarios(Path(args.scenarios))
    if not scenarios:
        print("no scenarios found in", args.scenarios)
        return 2
    if not args.dry_run and not (args.base_url and args.model):
        print("live mode needs --base-url and --model (or EVAL_BASE_URL / EVAL_MODEL)")
        return 2

    fixtures = {}
    if args.dry_run:
        fixtures = json.loads(Path(args.fixtures).read_text(encoding="utf-8"))

    started = time.strftime("%Y-%m-%d %H:%M:%S")
    report = {
        "mode": "dry-run" if args.dry_run else "live",
        "model": args.model or "fixture",
        "startedAt": started,
        "results": [],
    }
    passed = 0
    for sc in scenarios:
        text = ""
        error = None
        if args.dry_run:
            text = fixtures.get(sc["id"], "")
        else:
            try:
                text = chat_completion(
                    args.base_url, args.api_key, args.model,
                    sc["messages"], sc.get("max_tokens", 400), sc.get("temperature", 0.2),
                )
            except Exception as exc:  # noqa: BLE001 - report, don't crash the suite
                error = f"{type(exc).__name__}: {exc}"
        checks = run_checks(sc, text)
        ok = bool(checks) and all(c["ok"] for c in checks) and error is None
        if ok:
            passed += 1
        report["results"].append({
            "id": sc["id"],
            "category": sc.get("category", ""),
            "ok": ok,
            "error": error,
            "checks": checks,
            "response": text[:2000],
        })
        status = "PASS" if ok else "FAIL"
        failed = [c["type"] + ":" + str(c["value"]) for c in checks if not c["ok"]]
        print(f"{status} {sc['id']}" + (f"  failed={failed}" if failed else "") + (f"  error={error}" if error else ""))

    report_dir = Path(args.report_dir)
    report_dir.mkdir(parents=True, exist_ok=True)
    stamp = time.strftime("%Y%m%d_%H%M%S")
    json_path = report_dir / f"eval_{stamp}.json"
    md_path = report_dir / f"eval_{stamp}.md"
    json_path.write_text(json.dumps(report, indent=2, ensure_ascii=False), encoding="utf-8")
    lines = [
        f"# RikkaHub evals - {report['mode']} - {report['model']}",
        "",
        f"Started: {started}  |  Passed: {passed}/{len(scenarios)}",
        "",
    ]
    for r in report["results"]:
        lines.append(f"## {'PASS' if r['ok'] else 'FAIL'} - {r['id']}")
        if r["error"]:
            lines.append(f"- error: {r['error']}")
        for c in r["checks"]:
            lines.append(f"- [{'x' if c['ok'] else ' '}] {c['type']}: {c['value']}")
        lines.append("")
    md_path.write_text("\n".join(lines), encoding="utf-8")

    print(f"\n{passed}/{len(scenarios)} passed - report: {json_path}")
    return 0 if passed == len(scenarios) else 1


if __name__ == "__main__":
    sys.exit(main())
