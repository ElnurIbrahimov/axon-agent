#!/usr/bin/env node
// Android-regex guard: a regex literal with a bare `{` or `}` (outside a character class and not
// part of a {n,m} quantifier). Desktop Java accepts those as plain characters, so every JVM test
// and the research bench pass; Android's ICU engine rejects them with PatternSyntaxException.
// A top-level `val X = Regex(...)` then fails its whole file at class load: deep research died
// on the phone this way (2026-11-08), in the background, with no message.
//
//   node tools/check-android-regex.mjs              # exit 1 and list every offending literal
//   node tools/check-android-regex.mjs --self-test  # the matcher's own cases
import { readFileSync, readdirSync, statSync } from "node:fs";
import { join, relative } from "node:path";
import { fileURLToPath } from "node:url";

// fileURLToPath, not URL.pathname: the pathname stays percent-encoded (a checkout under
// "My Projects" reads as "My%20Projects", which does not exist), and it keeps a leading "/" before
// a Windows drive letter. fileURLToPath decodes both.
const ROOT = fileURLToPath(new URL("..", import.meta.url));

function* kotlinFiles(dir) {
  for (const name of readdirSync(dir)) {
    const p = join(dir, name);
    const s = statSync(p);
    if (s.isDirectory()) yield* kotlinFiles(p);
    else if (name.endsWith(".kt")) yield p;
  }
}

// Every Kotlin string literal in [src], found by a small scanner (comments, char literals and
// ${…} templates are skipped correctly), so a match can never run across two literals.
// Each entry: { start, end, triple: body or undefined, plain: body or undefined }.
export function stringLiterals(src) {
  const out = [];
  let i = 0;
  const skipTemplate = (j) => {
    // j points just after "${"; return the index after the matching "}".
    let depth = 1;
    while (j < src.length && depth > 0) {
      if (src[j] === "{") depth++;
      else if (src[j] === "}") depth--;
      j++;
    }
    return j;
  };
  while (i < src.length) {
    if (src.startsWith("//", i)) {
      const nl = src.indexOf("\n", i);
      i = nl < 0 ? src.length : nl + 1;
    } else if (src.startsWith("/*", i)) {
      const end = src.indexOf("*/", i + 2);
      i = end < 0 ? src.length : end + 2;
    } else if (src[i] === "'") {
      // char literal: 'x', '\n', '"', '\''
      i += src[i + 1] === "\\" ? 4 : 3;
      while (i < src.length && src[i - 1] !== "'") i++;
    } else if (src.startsWith('"""', i)) {
      const start = i;
      let j = i + 3;
      while (j < src.length) {
        if (src.startsWith("${", j)) j = skipTemplate(j + 2);
        else if (src.startsWith('"""', j)) {
          // a raw string may end with extra quotes: """a"""" ends at the last three
          while (src[j + 3] === '"') j++;
          break;
        } else j++;
      }
      out.push({ start, end: j + 3, triple: src.slice(start + 3, j), plain: undefined });
      i = j + 3;
    } else if (src[i] === '"') {
      const start = i;
      let j = i + 1;
      while (j < src.length && src[j] !== '"' && src[j] !== "\n") {
        if (src[j] === "\\") j += 2;
        else if (src.startsWith("${", j)) j = skipTemplate(j + 2);
        else j++;
      }
      out.push({ start, end: j + 1, triple: undefined, plain: src.slice(start + 1, j) });
      i = j + 1;
    } else i++;
  }
  return out;
}

const CALL_BEFORE = /(?:\bRegex\(|Pattern\.compile\()\s*$/;
const TO_REGEX_AFTER = /^\s*\.toRegex\(/;
const DECL_BEFORE = /\bval\s+([A-Za-z_][A-Za-z0-9_]*)\s*(?::\s*String\s*)?=\s*$/;
const BY_NAME = /(?:\bRegex\(|Pattern\.compile\()\s*([A-Za-z_][A-Za-z0-9_]*)\s*[,)]/g;

const QUANT = /^\{\d+(,\d*)?\}/;

export function bareBrace(pattern) {
  let inClass = false;
  for (let i = 0; i < pattern.length; i++) {
    const c = pattern[i];
    if (c === "\\") {
      i++;
      continue;
    }
    if (inClass) {
      if (c === "]") inClass = false;
      continue;
    }
    if (c === "[") {
      inClass = true;
      if (pattern[i + 1] === "]") i++;
    } else if (c === "{") {
      const q = QUANT.exec(pattern.slice(i));
      if (!q) return true;
      i += q[0].length - 1;
    } else if (c === "}") {
      return true;
    }
  }
  return false;
}

// The regex text a Kotlin literal produces. A "…" string writes one regex backslash as two.
// Template parts (${…} and $name) are only known at run time; each becomes a plain letter so a
// bare brace in the literal text around them is still caught.
export function patternOf(rawTriple, rawPlain) {
  const text = rawTriple !== undefined ? rawTriple : rawPlain.replace(/\\\\/g, "\\");
  return text.replace(/\$\{[^}]*\}/g, "x").replace(/\$[A-Za-z_][A-Za-z0-9_]*/g, "x");
}

export function offendingLiterals(src) {
  const found = [];
  const literals = stringLiterals(src);
  const add = (lit, index) => {
    if (bareBrace(patternOf(lit.triple, lit.plain))) {
      found.push({ index, text: (lit.triple ?? lit.plain).slice(0, 100) });
    }
  };
  // Constants a Regex(NAME) call may refer to: `val NAME = "…"` declared in this file.
  const constants = new Map();
  for (const lit of literals) {
    const before = src.slice(Math.max(0, lit.start - 120), lit.start);
    if (CALL_BEFORE.test(before)) add(lit, lit.start);
    else if (TO_REGEX_AFTER.test(src.slice(lit.end, lit.end + 40))) add(lit, lit.start);
    const decl = DECL_BEFORE.exec(before);
    if (decl && !constants.has(decl[1])) constants.set(decl[1], lit);
  }
  for (const m of src.matchAll(BY_NAME)) {
    const lit = constants.get(m[1]);
    if (lit) add(lit, m.index);
  }
  return found;
}

function selfTest() {
  // [Kotlin source, expected offender count]
  const cases = [
    [String.raw`Regex("a{b")`, 1],
    [String.raw`Regex("a\\{b")`, 0],
    [String.raw`Regex("a{2,3}")`, 0],
    ['Regex("""x}""")', 1],
    ['"}".toRegex()', 1],
    ['"[}]".toRegex()', 0],
    ['const val P = "{x"\nval r = Regex(P)', 1],
    ['private val P: String = """ok"""\nval r = Regex(P, RegexOption.IGNORE_CASE)', 0],
    ['Regex("${a}}")', 1],
    ['Regex("\\\\{${a}\\\\}")', 0],
    ['Pattern.compile("{")', 1],
  ];
  let bad = 0;
  for (const [src, want] of cases) {
    const got = offendingLiterals(src).length;
    if (got !== want) {
      console.error(`self-test failed: ${JSON.stringify(src)} -> ${got}, want ${want}`);
      bad++;
    }
  }
  if (bad > 0) process.exit(1);
  console.log(`android-regex self-test ok (${cases.length} cases)`);
}

if (process.argv.includes("--self-test")) {
  selfTest();
  process.exit(0);
}

const MODULES = readdirSync(ROOT).filter((d) => {
  try {
    return statSync(join(ROOT, d, "src", "main", "java")).isDirectory();
  } catch {
    return false;
  }
});

const offenders = [];
for (const module of MODULES) {
  for (const file of kotlinFiles(join(ROOT, module, "src", "main", "java"))) {
    const src = readFileSync(file, "utf8");
    for (const o of offendingLiterals(src)) {
      const line = src.slice(0, o.index).split("\n").length;
      offenders.push(`${relative(ROOT, file)}:${line}: ${o.text}`);
    }
  }
}

if (offenders.length > 0) {
  console.error("android-regex check failed: escape `{` and `}` in these patterns (ICU rejects bare braces):");
  for (const o of offenders) console.error(` - ${o}`);
  process.exit(1);
}
console.log("android-regex ok: no bare braces in regex literals");
