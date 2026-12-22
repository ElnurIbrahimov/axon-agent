# Run: python tools/browser-press-probe/run.py  (from anywhere; exit 0 when every page answers as pages.json expects)
# Needs desktop Chrome, Chromium or Edge (or its path in the CHROME variable); it starts one headless with a throwaway profile.
"""
What the built-in browser's press check reads off a page, on sample pages in a real engine.

The script under test is cut out of BrowserPressProbe.kt, so it is always the one the app runs. For
each page in pages.json it reports the control's labels, the focused field's hint and the marks that
are true, and it must leave the page as it was. A page without "selector" is a press of Enter in
"focus". The Kotlin side, which judges these answers, is BrowserPressProbeTest. This is desktop
Chrome, not the phone's WebView. `--print` shows every answer.
"""
import html
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
SOURCE = os.path.join(HERE, "..", "..", "app/src/main/java/me/rerere/rikkahub/data/ai/tools/local/BrowserPressProbe.kt")
BROWSERS = [
    r"C:\Program Files\Google\Chrome\Application\chrome.exe",
    r"C:\Program Files (x86)\Google\Chrome\Application\chrome.exe",
    r"C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe",
    "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome",
]


def browser():
    names = ("google-chrome", "google-chrome-stable", "chromium", "chromium-browser", "chrome", "msedge")
    found = [os.environ.get("CHROME"), *map(shutil.which, names), *BROWSERS]
    path = next((p for p in found if p and os.path.exists(p)), None)
    return path or sys.exit("no Chrome, Chromium or Edge found; set CHROME to its path")


def probe_script(source):
    """buildPressProbeScript's text with its constants filled in; the selector and submits stay open."""
    start = source.index('return """(function(){') + len('return """')
    script = source[start:source.index('"""', start)]
    for name, value in re.findall(r'const val ([A-Z_]+) = "((?:[^"\\]|\\.)*)"', source):
        script = script.replace("/$" + name + "/", "/" + json.loads('"' + value + '"') + "/")
    limit = re.search(r"const val PRESS_LABEL_CHARS = (\d+)", source).group(1)
    return script.replace("$PRESS_LABEL_CHARS", limit)


def script_for(script, page):
    filled = script.replace("$sel,", json.dumps(page.get("selector")) + ",", 1)
    filled = filled.replace("$submits", json.dumps(page.get("submits", False)), 1)
    left = re.search(r"\$[A-Za-z_]+", filled)
    return filled if not left else sys.exit(f"{left.group(0)} was not filled in: the script in BrowserPressProbe.kt changed its shape")


RUN_ALL = """
var out = CASES.map(function(c) {
    document.body.innerHTML = c.html;
    if (c.focus) document.querySelector(c.focus).focus();
    var before = document.body.innerHTML, said;
    try { said = JSON.parse((0, eval)(c.script)); } catch (e) { said = {threw: String(e)}; }
    if (document.body.innerHTML !== before) said.changed_the_page = true;
    return said;
});
document.body.textContent = '';
var pre = document.createElement('pre');
pre.textContent = JSON.stringify(out);
document.body.appendChild(pre);
"""


def answers(pages):
    with open(SOURCE, encoding="utf-8") as file:
        script = probe_script(file.read())
    cases = [{"html": p["html"], "focus": p.get("focus"), "script": script_for(script, p)} for p in pages]
    body = "var CASES = " + json.dumps(cases).replace("</", "<\\/") + ";" + RUN_ALL
    work = tempfile.mkdtemp(prefix="press-probe-")
    try:
        file = os.path.join(work, "pages.html")
        with open(file, "w", encoding="utf-8", newline="") as out:
            out.write("<!doctype html><meta charset=utf-8><body><script>" + body + "</script></body>")
        dom = subprocess.run(
            [browser(), "--headless=new", "--disable-gpu", "--no-first-run", "--user-data-dir=" + os.path.join(work, "profile"),
             "--dump-dom", "file:///" + file.replace("\\", "/").lstrip("/")],
            capture_output=True, timeout=120,
        ).stdout.decode("utf-8", "replace")
    finally:
        shutil.rmtree(work, ignore_errors=True)
    found = re.search(r"<pre>(.*)</pre>", dom, re.S)
    return json.loads(html.unescape(found.group(1))) if found else sys.exit("the browser gave no answer")


def short(said):
    """An answer as pages.json writes it: labels, hint, and the marks that are true."""
    brief = {key: said[key] for key in ("labels", "hint", "threw", "error") if said.get(key)}
    marks = [key for key, value in said.items() if value is True]
    return {**brief, "marks": marks} if marks else brief


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    with open(os.path.join(HERE, "pages.json"), encoding="utf-8") as file:
        pages = json.load(file)
    wrong = 0
    for page, said in zip(pages, map(short, answers(pages)), strict=True):
        ok = said == page["expect"]
        wrong += not ok
        if "--print" in sys.argv or not ok:
            print(("ok    " if ok else "WRONG ") + page["name"] + ": " + json.dumps(said, ensure_ascii=False))
        if not ok:
            print("      expected: " + json.dumps(page["expect"], ensure_ascii=False))
    print(f"browser-press-probe: {len(pages) - wrong} of {len(pages)} pages as expected")
    return 1 if wrong else 0


if __name__ == "__main__":
    sys.exit(main())
