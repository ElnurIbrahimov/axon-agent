"""
W0.4 phone course: runs reversible phone tasks through Axon and records how each went.

    AXON_AUTOMATION_TOKEN=<owner token> python3 tools/phone-course/run_course.py \
        --serial emulator-5554 [--package excp.rikkahub.debug] [--only dnd-on,wifi-off] [--out results.json]

How a task runs:
  1. its setup commands run on the device (adb shell);
  2. the prompt goes in through the RUN_CHAT automation intent (it opens Quick ask prefilled and
     never sends on its own), and this script taps Send;
  3. while the turn runs, a plain "Allow" on an approval card is tapped (counted) only when every
     tool the turn has called is on the allow-list: course.json's "approve" plus the task's own.
     The names come from the AxonTurnStats line a turn logs when it stops for an approval. Any
     other approval stops the task unanswered ("stopped"), and a "Hold to allow" card (send, pay,
     delete) is never answered;
  4. the turn ends on Axon's AxonTurnStats log line with pending=0 (or the timeout);
  5. the check runs (a shell command, the screen's text, or the reply), then the cleanup.

Emulators only unless --allow-real-device is given: the tasks change device settings, and the ones
marked "emulator_only" cannot give a device its own state back (they are skipped on a phone).

The owner token is read from AXON_AUTOMATION_TOKEN. --token still works but puts the token on this
host's process list; either way it is quoted for the device shell (where `am start` still shows it
in its arguments while it runs).

Set the owner token on Axon's Local tools page first, and use a "Course" assistant with memory and
recent chats off so runs do not feed each other.
"""
import argparse
import base64
import json
import os
import re
import shlex
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

HERE = os.path.dirname(os.path.abspath(__file__))
TURN_TAG = "AxonTurnStats"
SEND_WORDS = ("Send", "发送")
WINDOW_DUMP = "/sdcard/course-window.xml"
# AxonTurnStats names at most this many distinct tools (TurnStats.kt MAX_TOOL_NAMES): a full list
# may hide one, so it never approves anything.
MAX_TOOL_NAMES = 8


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
    shell(serial, f"uiautomator dump {WINDOW_DUMP} >/dev/null 2>&1")
    raw = shell(serial, f"cat {WINDOW_DUMP}")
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


def is_emulator(serial):
    """The test tools/verify-instrumented.sh uses: an emulator-* serial, or a qemu kernel."""
    if serial.startswith("emulator-"):
        return True
    return any(shell(serial, f"getprop {prop}").strip() == "1" for prop in ("ro.kernel.qemu", "ro.boot.qemu"))


def unapproved_tools(stats, allowed):
    """Why the approval a turn stopped for must not be given, or None when it may be.

    `stats` is the AxonTurnStats line the turn logged when it stopped (pending > 0); its tools= names
    every tool the turn has called, the waiting one included. Every one must be allow-listed."""
    tools = [t for t in stats.get("tools", "-").split(",") if t and t != "-"]
    if not tools:
        return ["(the stats line names no tool)"]
    if len(tools) >= MAX_TOOL_NAMES:
        return tools + ["(the list may be cut short)"]
    return [t for t in tools if t not in allowed] or None


def run_task(serial, package, token, task, timeout_s, allowed, allow_offline=False, on_emulator=True):
    result = {"id": task["id"], "status": "fail"}
    if task.get("needs") and not has_package(serial, task["needs"]):
        result["status"] = "skipped"
        result["why"] = f"{task['needs']} is not installed"
        return result
    if task.get("cuts_network") and not allow_offline:
        result["status"] = "skipped"
        result["why"] = "switches the connection off (run with --allow-offline on the emulator)"
        return result
    if task.get("emulator_only") and not on_emulator:
        result["status"] = "skipped"
        result["why"] = "cannot give a real device its own state back (emulator only)"
        return result
    # The device's own values come back after the task, whatever the task or its cleanup set.
    kept = {k: shell(serial, f"settings get {k}").strip() for k in task.get("keep", [])}
    try:
        return _run_task(serial, package, token, task, timeout_s, allowed, result)
    finally:
        for key, value in kept.items():
            if value and value != "null":
                shell(serial, f"settings put {key} {value}")


def _run_task(serial, package, token, task, timeout_s, allowed, result):
    for c in task.get("setup", []):
        shell(serial, c)
    adb(serial, "logcat", "-c")
    prompt = base64.b64encode(task["prompt"].encode("utf-8")).decode("ascii")
    # adb hands this line to the device's sh: every value is quoted, the token above all.
    activity = f"{package}/me.rerere.rikkahub.automation.ExternalAutomationActivity"
    shell(serial, f"am start -n {shlex.quote(activity)} -a me.rerere.rikkahub.RUN_CHAT "
                  f"--es chat_b64 {shlex.quote(prompt)} --es token {shlex.quote(token)}")
    started = time.time()
    sent = False
    approvals = 0
    answered = 0  # AxonTurnStats lines already used to answer a card
    held = False
    stopped_on = None
    turn = None
    while time.time() - started < timeout_s:
        time.sleep(2.5)
        stats = [parse_turn(l) for l in turn_lines(serial)]
        done = [s for s in stats if s.get("pending") == "0"]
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
            # Only a stats line logged since the last answer may approve, so one line never
            # answers two cards; until the card's own line is there, wait.
            asking = [s for s in stats[answered:] if s.get("pending", "0") != "0"]
            if not asking:
                continue
            stopped_on = unapproved_tools(asking[-1], allowed)
            if stopped_on:
                break
            tap(serial, allow)
            approvals += 1
            answered = len(stats)
            continue
        if any(n["text"] == "Hold to allow" for n in mine):
            held = True
    result["secs"] = round(time.time() - started, 1)
    result["approvals_tapped"] = approvals
    result["stopped_on_hold"] = held
    if stopped_on:
        result["stopped_on"] = stopped_on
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
        if stopped_on:
            result["status"] = "stopped"
        else:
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
    ap.add_argument("--token", default="",
                    help="the owner token; prefer AXON_AUTOMATION_TOKEN (argv is visible to every local user)")
    ap.add_argument("--only", default="")
    ap.add_argument("--timeout", type=int, default=240)
    ap.add_argument("--allow-offline", action="store_true", help="also run tasks that switch the connection off")
    ap.add_argument("--allow-real-device", action="store_true",
                    help="run on a device that is not an emulator (tasks marked emulator_only are skipped)")
    ap.add_argument("--out", default=os.path.join(HERE, "results.json"))
    args = ap.parse_args()
    token = args.token or os.environ.get("AXON_AUTOMATION_TOKEN", "")
    if not token:
        sys.exit("run_course: set AXON_AUTOMATION_TOKEN to the owner token (Axon: Local tools page)")
    if args.token:
        print("run_course: warning - --token puts the owner token on this host's process list; "
              "prefer AXON_AUTOMATION_TOKEN", file=sys.stderr)
    # Pin the run to one device, and refuse a real phone unless asked: the tasks change its settings.
    serial = args.serial or adb("", "get-serialno").strip()
    if not serial or serial == "unknown":
        sys.exit("run_course: no single device attached (pass --serial or set ANDROID_SERIAL)")
    on_emulator = is_emulator(serial)
    if not on_emulator and not args.allow_real_device:
        sys.exit(f"run_course: {serial} is not an emulator and the course changes device settings; "
                 "pass --allow-real-device to run it there (tasks marked emulator_only are skipped)")
    with open(os.path.join(HERE, "course.json"), encoding="utf-8") as f:
        course = json.load(f)
    wanted = set(filter(None, args.only.split(",")))
    results = []
    try:
        for task in course["tasks"]:
            if wanted and task["id"] not in wanted:
                continue
            print(f"-> {task['id']}", flush=True)
            allowed = set(course.get("approve", [])) | set(task.get("approve", []))
            r = run_task(serial, args.package, token, task, args.timeout, allowed, args.allow_offline, on_emulator)
            print(f"   {r['status']} in {r.get('secs')} s, approvals {r.get('approvals_tapped')}"
                  + (f", stopped on {', '.join(r['stopped_on'])}" if r.get("stopped_on") else ""), flush=True)
            results.append(r)
    finally:
        # The screen dumps went to shared storage on the device; leave none behind.
        shell(serial, f"rm -f {WINDOW_DUMP}")
    passed = sum(r["status"].startswith("pass") for r in results)
    ran = sum(r["status"] != "skipped" for r in results)
    turns = [r["turn"] for r in results if "turn" in r]
    summary = {
        "passed": passed,
        "ran": ran,
        "skipped": len(results) - ran,
        "stopped": sum(r["status"] == "stopped" for r in results),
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
