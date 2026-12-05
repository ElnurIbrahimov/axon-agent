#!/usr/bin/env node
/**
 * Audit 2026-10-18 P2.4.1 - source-pin classifier + budget baseline.
 *
 * The suite has hundreds of tests that read production source and assert on its text.
 * They are the right tool for a few architecture contracts (build config, manifests,
 * dependency direction) but a liability everywhere else: they re-find the repo root, match
 * text, and go stale silently. The audit asks for classification (contract / behavior
 * claim / noise) and a target of <60 pins.
 *
 * This tool does the mechanical part: it walks every module's test roots, classifies the
 * pin files by WHAT they read, and freezes the counts in a JSON baseline. `--check` fails
 * when a category grows, so the retirement work can only go down (or a reviewed diff must
 * raise the baseline deliberately).
 *
 * Usage (from repo root):
 *   node tools/classify-source-pins.mjs --write docs/references/source-pin-ledger.json
 *   node tools/classify-source-pins.mjs --check docs/references/source-pin-ledger.json
 */
import { existsSync, mkdirSync, readdirSync, readFileSync, statSync, writeFileSync } from "node:fs";
import { dirname, join, relative } from "node:path";

const ROOT = process.cwd();
const MODULES = [
  "app", "ai", "common", "search", "local-llm", "web", "document", "highlight",
  "material3", "speech", "videogen", "workspace", "oauth", "llama-cpp",
];

const BUILD_MARKERS = [
  "build.gradle.kts", "gradle.properties", "settings.gradle.kts", "AndroidManifest.xml",
  ".github/workflows", "tools/", "build-logic/", "proguard", "keepRules",
];

function walk(dir) {
  const out = [];
  if (!existsSync(dir)) return out;
  for (const entry of readdirSync(dir)) {
    const path = join(dir, entry);
    if (statSync(path).isDirectory()) out.push(...walk(path));
    else if (entry.endsWith(".kt")) out.push(path);
  }
  return out;
}

function read(path) {
  try {
    return readFileSync(path, "utf8");
  } catch {
    return "";
  }
}

function pinCategories(text) {
  // Which production inputs does this file read?
  const readsSourceMain = /src\/main|app\/src\/main/.test(text);
  const readsBuild = BUILD_MARKERS.some((marker) => text.includes(marker));
  const readsDocs = /docs\/|README\.md|CONTRIBUTING\.md|SECURITY\.md/.test(text);
  const hasTests = /@Test/.test(text);
  const pinLike = /readText\(\)/.test(text) && /File\(/.test(text);

  if (!hasTests) return "support";
  if (!pinLike) return "behavior";
  const categories = [];
  if (readsBuild) categories.push("build");
  if (readsSourceMain) categories.push("source");
  if (readsDocs) categories.push("docs");
  if (categories.length === 0) return "other-pin";
  return categories.length > 1 ? "mixed" : categories[0];
}

const rows = [];
for (const module of MODULES) {
  for (const file of walk(join(ROOT, module, "src", "test"))) {
    const text = read(file);
    if (!text.includes("@Test") && !text.includes("readText()")) continue;
    rows.push({
      module,
      path: relative(ROOT, file).replaceAll("\\", "/"),
      category: pinCategories(text),
    });
  }
}

const counts = {};
for (const row of rows) counts[row.category] = (counts[row.category] ?? 0) + 1;

const pinCategoriesSet = new Set(["build", "source", "docs", "mixed", "other-pin"]);
const pinFiles = rows.filter((row) => pinCategoriesSet.has(row.category));

const ledger = {
  generatedBy: "tools/classify-source-pins.mjs",
  notes:
    "Frozen baseline for P2.4.1. Counts may only go DOWN; raising one is a reviewed diff. Target: pinFiles < 60.",
  targetPinFiles: 60,
  totalTestFiles: rows.length,
  pinFiles: pinFiles.length,
  categories: counts,
  files: pinFiles
    .map((row) => ({ path: row.path, category: row.category }))
    .sort((a, b) => a.path.localeCompare(b.path)),
};

const args = process.argv.slice(2);
const writeAt = args.indexOf("--write");
const checkAt = args.indexOf("--check");

if (writeAt >= 0 && args[writeAt + 1]) {
  const target = join(ROOT, args[writeAt + 1]);
  mkdirSync(dirname(target), { recursive: true });
  writeFileSync(target, `${JSON.stringify(ledger, null, 2)}\n`);
  console.log(
    `source-pin ledger written: ${args[writeAt + 1]} ` +
      `(pinFiles=${ledger.pinFiles}/${ledger.targetPinFiles}, categories=${JSON.stringify(counts)})`,
  );
  process.exit(0);
}

if (checkAt >= 0 && args[checkAt + 1]) {
  const baselinePath = join(ROOT, args[checkAt + 1]);
  if (!existsSync(baselinePath)) {
    console.error(`source-pin ledger missing: ${args[checkAt + 1]} (run with --write)`);
    process.exit(1);
  }
  const baseline = JSON.parse(read(baselinePath));
  const problems = [];
  if (ledger.pinFiles > baseline.pinFiles) {
    problems.push(`pinFiles grew: ${ledger.pinFiles} > ${baseline.pinFiles}`);
  }
  // Only pin categories are ratcheted: behavior tests are SUPPOSED to grow (that is the
  // whole point), and support files are helpers, not pins.
  const ratcheted = new Set(["build", "docs", "source", "mixed", "other-pin"]);
  for (const [category, count] of Object.entries(counts)) {
    if (!ratcheted.has(category)) continue;
    const allowed = baseline.categories[category] ?? 0;
    if (count > allowed) problems.push(`${category} pins grew: ${count} > ${allowed}`);
  }
  if (problems.length > 0) {
    console.error("source-pin budget check failed:");
    for (const problem of problems) console.error(` - ${problem}`);
    process.exit(1);
  }
  console.log(
    `source-pin budget ok: pinFiles=${ledger.pinFiles}/${baseline.pinFiles}, ` +
      `categories=${JSON.stringify(counts)}`,
  );
  process.exit(0);
}

console.log(JSON.stringify(ledger, null, 2));
