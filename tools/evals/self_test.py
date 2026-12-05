#!/usr/bin/env python3
"""End-to-end self test for run_evals.py - proves the runner works without keys/network.

Spins a local fixture HTTP server, generates temporary scenarios whose prompts carry the
scenario id in brackets (so the server can pick the fixture), runs the runner against it,
and asserts exit codes and report files for both the pass and fail paths.
"""

import json
import subprocess
import sys
import tempfile
import threading
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path

HERE = Path(__file__).resolve().parent
RUNNER = HERE / "run_evals.py"
FIXTURES = json.loads((HERE / "fixtures" / "dry_run.json").read_text(encoding="utf-8"))


class Handler(BaseHTTPRequestHandler):
    def do_POST(self):
        length = int(self.headers.get("Content-Length", 0))
        body = json.loads(self.rfile.read(length).decode("utf-8"))
        text = body["messages"][-1]["content"]
        sid = None
        for key in FIXTURES:
            if f"[{key}]" in text:
                sid = key
                break
        content = FIXTURES.get(sid or "", "unknown")
        payload = json.dumps(
            {"choices": [{"message": {"role": "assistant", "content": content}}]}
        ).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def log_message(self, *args):
        pass


def write_scenarios(path: Path, failing: bool):
    rows = []
    for sid in FIXTURES:
        rows.append({
            "id": sid,
            "messages": [{"role": "user", "content": f"[{sid}] simulate"}],
            "checks": [{"type": "min_chars", "value": "1"}],
        })
    if failing:
        rows.append({
            "id": "must-fail",
            "messages": [{"role": "user", "content": "[must-fail] simulate"}],
            "checks": [{"type": "contains", "value": "IMPOSSIBLE_MARKER"}],
        })
    path.write_text("\n".join(json.dumps(r) for r in rows), encoding="utf-8")


def run(port, scenarios, report_dir):
    return subprocess.run(
        [
            sys.executable, str(RUNNER),
            "--base-url", f"http://127.0.0.1:{port}",
            "--model", "fixture-model",
            "--scenarios", str(scenarios),
            "--report-dir", str(report_dir),
        ],
        capture_output=True,
        text=True,
    )


def main():
    server = HTTPServer(("127.0.0.1", 0), Handler)
    port = server.server_address[1]
    threading.Thread(target=server.serve_forever, daemon=True).start()
    with tempfile.TemporaryDirectory() as tmp:
        tmp = Path(tmp)
        good = tmp / "good.jsonl"
        write_scenarios(good, failing=False)
        res = run(port, good, tmp / "reports_ok")
        print(res.stdout, end="")
        assert res.returncode == 0, f"expected pass, got {res.returncode}\n{res.stderr}"
        assert list((tmp / "reports_ok").glob("eval_*.json")), "report json missing"
        assert list((tmp / "reports_ok").glob("eval_*.md")), "report md missing"
        bad = tmp / "bad.jsonl"
        write_scenarios(bad, failing=True)
        res = run(port, bad, tmp / "reports_bad")
        assert res.returncode == 1, f"expected fail, got {res.returncode}\n{res.stdout}"
    print("self-test OK: pass path, fail path, reports written")
    return 0


if __name__ == "__main__":
    sys.exit(main())
