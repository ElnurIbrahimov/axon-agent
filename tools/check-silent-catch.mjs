#!/usr/bin/env node
// audit-2026-10-23 6.5 - a ratchet for SILENT failure handling.
//
// The app has a lot of `runCatching` (best-effort is the right pattern in many of those places),
// but most sites neither log nor hand the failure to a caller: in the field nothing can be
// diagnosed, and a failing DAO write looks identical to a successful one. The fix is not to log
// everywhere - many of these are expected - but to stop the number from growing while the
// high-value sites (DAO writes, provider calls, backup/restore, migration, purge) get a log.
//
// The metric is a PROXY, deliberately crude and stable enough to ratchet:
//   a site counts as SILENT when `runCatching` appears and no log call appears within the next
//   three lines and none appears on the same line.
//
// Usage:
//   node tools/check-silent-catch.mjs --write <ledger.json>   # record the current count
//   node tools/check-silent-catch.mjs --check <ledger.json>   # fail when the count grew

import { readdirSync, readFileSync, writeFileSync, existsSync } from "node:fs";
import { join, dirname } from "node:path";

const MODULES = [
  "app", "ai", "common", "search", "web", "local-llm", "oauth", "speech",
  "videogen", "workspace", "document", "highlight", "material3", "llama-cpp",
];

const LOOKAHEAD = 3;
const LOG_PATTERN = /\bLog\.[a-z]\(|\bLogging\.log\(|\.onFailure\s*\{|\.onFailure\s*\n/;

function repoRoot() {
  let dir = process.cwd();
  for (let i = 0; i < 12; i++) {
    if (existsSync(join(dir, "settings.gradle.kts"))) return dir;
    const parent = dirname(dir);
    if (parent === dir) break;
    dir = parent;
  }
  return process.cwd();
}

function kotlinFiles(root) {
  const out = [];
  const walk = (dir) => {
    let entries;
    try {
      entries = readdirSync(dir, { withFileTypes: true });
    } catch {
      return;
    }
    for (const entry of entries) {
      const path = join(dir, entry.name);
      if (entry.isDirectory()) walk(path);
      else if (entry.name.endsWith(".kt")) out.push(path);
    }
  };
  for (const module of MODULES) walk(join(root, module, "src", "main"));
  return out;
}

function measure(root) {
  const files = kotlinFiles(root);
  let total = 0;
  let silent = 0;
  for (const file of files) {
    const lines = readFileSync(file, "utf8").split("\n");
    for (let i = 0; i < lines.length; i++) {
      if (!lines[i].includes("runCatching")) continue;
      total += 1;
      const window = lines.slice(i, i + 1 + LOOKAHEAD).join("\n");
      if (!LOG_PATTERN.test(window)) silent += 1;
    }
  }
  return { files: files.length, total, silent };
}

const [mode, path] = process.argv.slice(2);
if (mode !== "--check" && mode !== "--write") {
  console.error("usage: node tools/check-silent-catch.mjs --check|--write <ledger.json>");
  process.exit(2);
}

const root = repoRoot();
const { files, total, silent } = measure(root);

if (mode === "--write") {
  writeFileSync(
    path,
    `${JSON.stringify(
      {
        measuredAt: new Date().toISOString().slice(0, 10),
        lookaheadLines: LOOKAHEAD,
        note:
          "Silent = a runCatching with no Log./Logging./onFailure within 3 following lines. " +
          "A PROXY metric: it may count an expected best-effort catch, so only the total is " +
          "ratcheted. May only go DOWN.",
        runCatchingSites: total,
        silentSites: silent,
        sourceFiles: files,
      },
      null,
      2,
    )}\n`,
  );
  console.log(`silent-catch ledger written: ${path} (${silent}/${total} silent sites, ${files} files)`);
  process.exit(0);
}

if (!existsSync(path)) {
  console.error(`silent-catch ledger missing: ${path}`);
  process.exit(1);
}

const ledger = JSON.parse(readFileSync(path, "utf8"));
const baseline = ledger.silentSites;
if (typeof baseline !== "number") {
  console.error(`silent-catch ledger has no silentSites: ${path}`);
  process.exit(1);
}

if (silent > baseline) {
  console.error(
    `silent-catch check failed:\n - silent failure sites grew: ${silent} > ${baseline}\n` +
      `   Add a Log.w/onFailure to the new site (DAO writes, provider calls, backup/restore, ` +
      `migration, purge all deserve one), or lower the count by giving an existing silent site a log.`,
  );
  process.exit(1);
}

console.log(`silent-catch ok: silent=${silent}/${baseline} (runCatching ${total}/${ledger.runCatchingSites})`);
