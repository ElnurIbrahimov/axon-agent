#!/usr/bin/env node
// Web-API body guard: every request body the web companion's server reads goes through the
// bounded readers in app/.../web/BodyLimit.kt (`receiveBoundedJson` / `receiveBoundedText`).
// Ktor's own `call.receive<T>()` / `receiveText()` / `receiveStream()` read a whole body into
// memory with no limit, so one signed-in browser could post a body that runs the app out of
// memory; a malformed body also surfaced as a 500. Multipart uploads (`receiveMultipart`) bound
// each part themselves and are allowed. BodyLimit.kt is the one file that may call the raw reader.
//
//   node tools/check-web-bounded-receive.mjs              # exit 1 and list every raw read
//   node tools/check-web-bounded-receive.mjs --self-test  # the matcher's own cases
import { existsSync, readFileSync, readdirSync, statSync } from "node:fs";
import { join, relative, sep } from "node:path";
import { fileURLToPath } from "node:url";

const ROOT = fileURLToPath(new URL("..", import.meta.url));
const SCANNED = [
  join("app", "src", "main", "java", "me", "rerere", "rikkahub", "web"),
  join("web", "src", "main", "java"),
];
const ALLOWED_FILES = new Set([
  ["app", "src", "main", "java", "me", "rerere", "rikkahub", "web", "BodyLimit.kt"].join(sep),
]);

// Ktor's unbounded body readers on the call, with or without a type argument.
const RAW_READ =
  /\bcall\s*\.\s*(?:receive|receiveText|receiveStream|receiveChannel|receiveNullable|receiveParameters)\s*(?:<[^()]*>)?\s*\(/;

/** Kotlin source without comments, so a KDoc that names `receive<T>()` is not a call. */
function stripComments(src) {
  return src.replace(/\/\*[\s\S]*?\*\//g, (block) => block.replace(/[^\n]/g, " ")).replace(/\/\/[^\n]*/g, "");
}

/** The 1-based line numbers in [src] that read a request body without a bound. */
export function rawReads(src) {
  const lines = stripComments(src).split("\n");
  const found = [];
  lines.forEach((line, index) => {
    const trimmed = line.trim();
    if (trimmed.startsWith("import ")) return;
    if (RAW_READ.test(trimmed)) found.push(index + 1);
  });
  return found;
}

function* kotlinFiles(dir) {
  if (!existsSync(dir)) return;
  for (const name of readdirSync(dir)) {
    const p = join(dir, name);
    if (statSync(p).isDirectory()) yield* kotlinFiles(p);
    else if (name.endsWith(".kt")) yield p;
  }
}

function selfTest() {
  const cases = [
    ["val r = call.receive<Rename>()", 1],
    ["val r = call.receive<Map<String, String>>()", 1],
    ["val body = call.receiveText()", 1],
    ["call.receiveStream().use { }", 1],
    ["val n = call.receiveNullable<Rename>()", 1],
    ["val r = call.receiveBoundedJson<Rename>(WEB_API_BODY_LIMIT_BYTES)", 0],
    ["val t = call.receiveBoundedText(WEB_API_BODY_LIMIT_BYTES)", 0],
    ["val parts = call.receiveMultipart()", 0],
    ["import io.ktor.server.request.receive", 0],
    ["// call.receive<Rename>() used to read the whole body", 0],
    ["/** Ktor's receive<T>() reads a whole body. */", 0],
    ["val received = channel.receive()", 0],
    ["val body = call .receiveText ()", 1],
  ];
  let failed = 0;
  for (const [source, expected] of cases) {
    const got = rawReads(source).length;
    if (got !== expected) {
      failed += 1;
      console.error(`self-test: expected ${expected} raw read(s) in: ${source} (got ${got})`);
    }
  }
  if (failed > 0) process.exit(1);
  console.log(`web-bounded-receive self-test ok (${cases.length} cases)`);
}

if (process.argv.includes("--self-test")) {
  selfTest();
  process.exit(0);
}

const problems = [];
for (const dir of SCANNED) {
  for (const file of kotlinFiles(join(ROOT, dir))) {
    const rel = relative(ROOT, file);
    if (ALLOWED_FILES.has(rel)) continue;
    for (const line of rawReads(readFileSync(file, "utf8"))) problems.push(`${rel.replaceAll(sep, "/")}:${line}`);
  }
}
if (problems.length > 0) {
  console.error("web-bounded-receive: request bodies read without a bound (use receiveBoundedJson/receiveBoundedText):");
  for (const problem of problems) console.error(` - ${problem}`);
  process.exit(1);
}
console.log("web-bounded-receive ok: every web request body is read through BodyLimit.kt");
