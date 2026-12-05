#!/usr/bin/env node
/**
 * Audit 2026-10-18 P3 (web) - mechanical guard against silent mutation failures.
 *
 * Triage result (2026-10-19): every useMutation currently carries onError, and the API
 * layer always throws ApiError, so the old "silent mutation failures" finding is stale.
 * This script keeps it that way without a JS test framework:
 *
 *  1. every useMutation block must contain onError;
 *  2. no floating "void api.<mutation>(...)" without .catch(...);
 *  3. a mutation call must be awaited/returned (or be the implicit return of a
 *     "mutationFn: (...) => api.post(...)" arrow), and a .then chain must have .catch.
 *
 * Run from web-ui: `node scripts/check-mutation-errors.mjs` (also `pnpm verify:mutations`).
 */
import { readdirSync, readFileSync, statSync } from "node:fs";
import { join, relative } from "node:path";
import { fileURLToPath } from "node:url";

const APP_DIR = fileURLToPath(new URL("../app", import.meta.url));
const MUTATION_CALL = /\bapi\.(?:post|put|patch|delete|postMultipart)\b/;
const problems = [];

function walk(dir) {
  const out = [];
  for (const entry of readdirSync(dir)) {
    const path = join(dir, entry);
    if (statSync(path).isDirectory()) {
      out.push(...walk(path));
    } else if (/\.(ts|tsx)$/.test(entry)) {
      out.push(path);
    }
  }
  return out;
}

function blockAfter(text, startIndex) {
  const open = text.indexOf("{", startIndex);
  if (open < 0) return "";
  let depth = 0;
  for (let i = open; i < text.length; i += 1) {
    const ch = text[i];
    if (ch === "{") depth += 1;
    else if (ch === "}") {
      depth -= 1;
      if (depth === 0) return text.slice(open, i + 1);
    }
  }
  return text.slice(open);
}

for (const file of walk(APP_DIR)) {
  const text = readFileSync(file, "utf8");
  const rel = relative(APP_DIR, file);

  // 1. useMutation blocks carry onError.
  let searchFrom = 0;
  for (;;) {
    const at = text.indexOf("useMutation(", searchFrom);
    if (at < 0) break;
    const block = blockAfter(text, at + "useMutation(".length - 1);
    if (!block.includes("onError")) {
      problems.push(`${rel}: useMutation without onError near offset ${at}`);
    }
    searchFrom = at + "useMutation(".length;
  }

  // 2 and 3. Call-site handling.
  const lines = text.split("\n");
  lines.forEach((line, index) => {
    const trimmed = line.trim();
    if (!MUTATION_CALL.test(trimmed)) return;
    if (trimmed.startsWith("//") || trimmed.startsWith("*")) return;

    if (trimmed.startsWith("void ") && !trimmed.includes(".catch(")) {
      problems.push(`${rel}:${index + 1}: floating mutation without .catch()`);
      return;
    }
    if (trimmed.includes(".then(") && !trimmed.includes(".catch(")) {
      problems.push(`${rel}:${index + 1}: .then() without .catch()`);
      return;
    }
    if (/^(await|return)\b/.test(trimmed)) return;
    if (!trimmed.startsWith("api.")) return;

    let previous = "";
    for (let i = index - 1; i >= 0; i -= 1) {
      if (lines[i].trim()) {
        previous = lines[i].trim();
        break;
      }
    }
    if (previous.endsWith("=>")) return;
    problems.push(
      `${rel}:${index + 1}: mutation call is neither awaited/returned nor a mutationFn`,
    );
  });
}

if (problems.length > 0) {
  console.error("mutation-error guard failed:");
  for (const problem of problems) console.error(` - ${problem}`);
  process.exit(1);
}
console.log(
  "mutation-error guard: every mutation either handles errors or returns into useMutation",
);
