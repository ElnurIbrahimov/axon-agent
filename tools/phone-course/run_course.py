"""
W0.4 phone course: runs reversible phone tasks through Axon and records how each went.

    python tools/phone-course/run_course.py --serial emulator-5554 --token <owner token> \
        [--package excp.rikkahub.debug] [--only dnd-on,wifi-off] [--out results.json]

How a task runs:
  1. its setup commands run on the device (adb shell);
  2. the prompt goes in through the RUN_CHAT automation intent (it opens Quick ask prefilled and
     never sends on its own), and this script taps Send;
  3. while the turn runs, a plain "Allow" on an approval card is tapped (counted). A "Hold to
     allow" card (send, pay, delete) is never answered, so nothing sensitive happens;
  4. the turn ends on Axon's AxonTurnStats log line with pending=0 (or the timeout);
  5. the check runs (a shell command, the screen's text, or the reply), then the cleanup.

Set the owner token on Axon's Local tools page first, and use a "Course" assistant with memory and
recent chats off so runs do not feed each other.
"""
import argparse
import base64
import json
import os
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

HERE = os.path.dirname(os.path.abspath(__file__))
TURN_TAG = "AxonTurnStats"
SEND_WORDS = ("Send", "发送")


def adb(serial, *args, check=False, timeout=60):
    cmd = ["adb"] + (["-s", serial] if serial else []) + list(args)
    out = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=timeout)
    if check and out.returncode != 0:
        raise RuntimeError(f"{' '.join(cmd)} failed: {out.stderr.strip()}")
    return out.stdout


def shell(serial, command, timeout=60):
    return adb(serial, "shell", command, timeout=timeout)


def ui_nodes(serial):
    """The screen's nodes as dicts (text, desc, package, bounds centre); empty when the dump fails."""
    shell(serial, "uiautomator dump /sdcard/course-window.xml >/dev/null 2>&1")
    raw = shell(serial, "cat /sdcard/course-window.xml")
    # uiautomator writes plain XML with no DOCTYPE; anything declaring entities is not its dump.
    if "<!DOCTYPE" in raw or "<!ENTITY" in raw:
        return []
    try:
        root = ET.fromstring(raw)
    except ET.ParseError:
        return []
    nodes = []
    for n in root.iter("node"):
        m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", n.get("bounds", ""))
        if not m:
            continue
        x1, y1, x2, y2 = map(int, m.groups())
        nodes.append({
            "text": n.get("text", ""),
            "desc": n.get("content-desc", ""),
            "package": n.get("package", ""),
            "clickable": n.get("clickable") == "true",
            "x": (x1 + x2) // 2,
            "y": (y1 + y2) // 2,
        })
    return nodes


def tap(serial, node):
    shell(serial, f"input tap {node['x']} {node['y']}")


def has_package(serial, package):
    return f"package:{package}" in shell(serial, f"pm list packages {package}")


def turn_lines(serial):
    return [l for l in adb(serial, "logcat", "-d", "-s", f"{TURN_TAG}:W").splitlines() if TURN_TAG in l]


def parse_turn(line):
    return dict(re.findall(r"(\w+)=(\S+)", line.split(f"{TURN_TAG}:", 1)[-1]))


def run_task(serial, package, token, task, timeout_s, allow_offline=False):
    result = {"id": task["id"], "status": "fail"}
    if task.get("needs") and not has_package(serial, task["needs"]):
        result["status"] = "skipped"
        result["why"] = f"{task['needs']} is not installed"
        return result
    if task.get("cuts_network") and not allow_offline:
        result["status"] = "skipped"
        result["why"] = "switches the connection off (run with --allow-offline on the emulator)"
        return result
    # The device's own values come back after the task, whatever the task or its cleanup set.
    kept = {k: shell(serial, f"settings get {k}").strip() for k in task.get("keep", [])}
    try:
        return _run_task(serial, package, token, task, timeout_s, result)
    finally:
        for key, value in kept.items():
            if value and value != "null":
                shell(serial, f"settings put {key} {value}")


def _run_task(serial, package, token, task, timeout_s, result):
    for c in task.get("setup", []):
        shell(serial, c)
    adb(serial, "logcat", "-c")
    prompt = base64.b64encode(task["prompt"].encode("utf-8")).decode("ascii")
    shell(serial, f"am start -n {package}/me.rerere.rikkahub.automation.ExternalAutomationActivity "
                  f"-a me.rerere.rikkahub.RUN_CHAT --es chat_b64 {prompt} --es token {token}")
    started = time.time()
    sent = False
    approvals = 0
    held = False
    turn = None
    while time.time() - started < timeout_s:
        time.sleep(2.5)
        lines = turn_lines(serial)
        done = [parse_turn(l) for l in lines if "pending=0" in l]
        if done:
            turn = done[-1]
            break
        nodes = ui_nodes(serial)
        mine = [n for n in nodes if n["package"] == package]
        if not sent:
            send = next((n for n in mine if n["desc"] in SEND_WORDS or n["text"] in SEND_WORDS), None)
            if send:
                tap(serial, send)
                sent = True
            continue
        allow = next((n for n in mine if n["text"] == "Allow"), None)
        if allow:
            tap(serial, allow)
            approvals += 1
            continue
        if any(n["text"] == "Hold to allow" for n in mine):
            held = True
    result["secs"] = round(time.time() - started, 1)
    result["approvals_tapped"] = approvals
    result["stopped_on_hold"] = held
    if turn:
        result["turn"] = turn
    check = task["check"]
    try:
        if "cmd" in check:
            got = shell(serial, check["cmd"]).strip()
            result["observed"] = got[:200]
            ok = re.search(check["match"], got, re.M) is not None
        elif "ui" in check:
            nodes = ui_nodes(serial)
            texts = " ".join(n["text"] for n in nodes if n["package"] == check["package"])
            result["observed"] = texts[:200]
            ok = re.search(check["ui"], texts) is not None
        else:
            nodes = ui_nodes(serial)
            texts = " ".join(n["text"] for n in nodes if n["package"] == package)
            result["observed"] = texts[-200:]
            ok = re.search(check["reply"], texts) is not None
        result["status"] = "pass" if ok and turn else ("pass-no-stats" if ok else "fail")
    finally:
        for c in task.get("cleanup", []):
            shell(serial, c)
        shell(serial, f"am force-stop {package}")
    return result


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--serial", default=os.environ.get("ANDROID_SERIAL", ""))
    ap.add_argument("--package", default="excp.rikkahub.debug")
    ap.add_argument("--token", required=True)
    ap.add_argument("--only", default="")
    ap.add_argument("--timeout", type=int, default=240)
    ap.add_argument("--allow-offline", action="store_true", help="also run tasks that switch the connection off")
    ap.add_argument("--out", default=os.path.join(HERE, "results.json"))
    args = ap.parse_args()
    with open(os.path.join(HERE, "course.json"), encoding="utf-8") as f:
        course = json.load(f)
    wanted = set(filter(None, args.only.split(",")))
    results = []
    for task in course["tasks"]:
        if wanted and task["id"] not in wanted:
            continue
        print(f"-> {task['id']}", flush=True)
        r = run_task(args.serial, args.package, args.token, task, args.timeout, args.allow_offline)
        print(f"   {r['status']} in {r.get('secs')} s, approvals {r.get('approvals_tapped')}", flush=True)
        results.append(r)
    passed = sum(r["status"].startswith("pass") for r in results)
    ran = sum(r["status"] != "skipped" for r in results)
    turns = [r["turn"] for r in results if "turn" in r]
    summary = {
        "passed": passed,
        "ran": ran,
        "skipped": len(results) - ran,
        "avg_secs": round(sum(r.get("secs", 0) for r in results if r["status"] != "skipped") / max(ran, 1), 1),
        "avg_steps": round(sum(int(t.get("steps", 0)) for t in turns) / max(len(turns), 1), 1),
        "tokens_in": sum(int(t.get("in", 0)) for t in turns),
        "tokens_cached": sum(int(t.get("cached", 0)) for t in turns),
        "tokens_out": sum(int(t.get("out", 0)) for t in turns),
        "approvals": sum(r.get("approvals_tapped", 0) for r in results),
    }
    with open(args.out, "w", encoding="utf-8") as f:
        json.dump({"summary": summary, "results": results}, f, indent=2, ensure_ascii=False)
    print(json.dumps(summary, indent=2))


if __name__ == "__main__":
    sys.exit(main())
