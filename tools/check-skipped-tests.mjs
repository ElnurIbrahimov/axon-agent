#!/usr/bin/env node
/**
 * Audit 2026-10-18 P2.4.3 - skipped-test regression guard.
 *
 * `verify.sh` already fails on FAILED XML, but a merge could silently turn a test into a
 * skip (ignored assumption, missing device class, early return) and the gate would stay
 * green. The baseline records how many tests are skipped per platform; --check fails when
 * the current platform's number grows, so a new skip is a reviewed decision rather than an
 * accident.
 *
 * Platform split matters: several suites are POSIX-only (`Assume.assumeFalse` on Windows),
 * so a single global number would be 86 too lax on Linux CI and 86 too strict on Windows.
 *
 * Usage (from repo root, after a full suite run):
 *   node tools/check-skipped-tests.mjs --write docs/references/skipped-tests-baseline.json
 *   node tools/check-skipped-tests.mjs --check docs/references/skipped-tests-baseline.json
 *
 * --check exit codes (tools/verify.sh prints a different verdict for each):
 *   0  within the baseline (or, off CI, the platform's entry is still unverified: a warning)
 *   1  skipped tests GREW past the baseline - the regression this guard exists for
 *   3  cannot evaluate: baseline file missing, no entry for this platform, or no test-result XML
 *   4  the platform's entry is unverified and this is CI, where the ratchet is never skipped
 */
const EXIT_GREW = 1;
const EXIT_CANNOT_EVALUATE = 3;
const EXIT_UNVERIFIED_ON_CI = 4;
import { existsSync, mkdirSync, readdirSync, readFileSync, writeFileSync } from "node:fs";
import { dirname, join } from "node:path";

const ROOT = process.cwd();
const args = process.argv.slice(2);
// audit/2026-10-29 1.5 - the platform can be named so a maintainer can pin/verify the posix
// baseline from a CI artifact without being on Linux: `--platform=posix`. Without it the
// value is read from the host, exactly as before.
const platformArg = args.find((a) => a.startsWith("--platform="));
const PLATFORM = platformArg
  ? platformArg.slice("--platform=".length)
  : process.platform === "win32"
    ? "windows"
    : "posix";
const MODULES = [
  "app", "ai", "common", "search", "local-llm", "web", "document", "highlight",
  "material3", "speech", "videogen", "workspace", "oauth", "llama-cpp", "benchmark",
];

/** The variant directory each module's JVM tests write after the flavor split. */
function resultDir(module) {
  const variant = module === "app" ? "testFullDebugUnitTest" : "testDebugUnitTest";
  return join(ROOT, module, "build", "test-results", variant);
}

function suitesIn(dir) {
  if (!existsSync(dir)) return [];
  return readdirSync(dir)
    .filter((name) => name.startsWith("TEST-") && name.endsWith(".xml"))
    .map((name) => {
      const text = readFileSync(join(dir, name), "utf8");
      const tag = text.match(/<testsuite\b[^>]*>/);
      if (!tag) return null;
      const attr = (key) => {
        const match = tag[0].match(new RegExp(`${key}="(\\d+)"`));
        return match ? Number(match[1]) : 0;
      };
      const nameMatch = tag[0].match(/name="([^"]+)"/);
      return {
        suite: nameMatch ? nameMatch[1] : name,
        tests: attr("tests"),
        skipped: attr("skipped"),
      };
    })
    .filter(Boolean);
}

const suites = MODULES.flatMap((module) => suitesIn(resultDir(module)));
const totals = suites.reduce(
  (acc, suite) => ({
    tests: acc.tests + suite.tests,
    skipped: acc.skipped + suite.skipped,
  }),
  { tests: 0, skipped: 0 },
);

const entry = {
  tests: totals.tests,
  skipped: totals.skipped,
  skippedSuites: suites
    .filter((suite) => suite.skipped > 0)
    .sort((a, b) => b.skipped - a.skipped),
};

const notes =
  "P2.4.3 skipped-test baseline per platform. skipped may only go DOWN; a new skip needs a " +
  "reviewed baseline bump. tests is informational. Windows skips POSIX-only suites by design, " +
  "so windows and posix are tracked separately.";

const writeAt = args.indexOf("--write");
const checkAt = args.indexOf("--check");

if (writeAt >= 0 && args[writeAt + 1]) {
  const target = join(ROOT, args[writeAt + 1]);
  mkdirSync(dirname(target), { recursive: true });
  const existing = existsSync(target)
    ? JSON.parse(readFileSync(target, "utf8"))
    : { generatedBy: "tools/check-skipped-tests.mjs", notes };
  const next = { ...existing, notes, [PLATFORM]: entry };
  writeFileSync(target, `${JSON.stringify(next, null, 2)}\n`);
  console.log(
    `skipped-test baseline written: ${args[writeAt + 1]} ` +
      `(${PLATFORM}: tests=${entry.tests}, skipped=${entry.skipped})`,
  );
  process.exit(0);
}

if (checkAt >= 0 && args[checkAt + 1]) {
  const baselinePath = join(ROOT, args[checkAt + 1]);
  if (!existsSync(baselinePath)) {
    console.error(`skipped-test baseline missing: ${args[checkAt + 1]}`);
    process.exit(EXIT_CANNOT_EVALUATE);
  }
  const recorded = JSON.parse(readFileSync(baselinePath, "utf8"))[PLATFORM];
  if (!recorded) {
    console.error(`baseline has no ${PLATFORM} entry; run --write on this platform first`);
    process.exit(EXIT_CANNOT_EVALUATE);
  }
  if (entry.tests === 0) {
    console.error("no test-result XML found; run the suite before --check");
    process.exit(EXIT_CANNOT_EVALUATE);
  }
  // audit-2026-10-27 4.1 - a platform that has never run the suite carries `unverified: true`.
  // Failing the lane there would mean the gate cannot start at all (it never could on Linux:
  // the baseline only had a `windows` entry). Report loudly instead, and let the first real run
  // pin the number with --write; the strict comparison below still applies once it is pinned.
  if (recorded.unverified === true) {
    const message =
      `skipped-test budget UNVERIFIED (${PLATFORM}): skipped=${entry.skipped}, tests=${entry.tests}. ` +
      "Run `node tools/check-skipped-tests.mjs --write docs/references/skipped-tests-baseline.json` " +
      "on this platform to pin it.";
    // audit/2026-10-29 1.5 - "unverified" is a local convenience, never a CI state. Every
    // workflow runs ubuntu-latest, so warning-and-exiting-0 here meant the skip ratchet
    // enforced nothing on the only platform that gates merges. A first Linux run fails once
    // and prints the exact command that pins the observed numbers.
    if (process.env.CI) {
      console.error(message);
      console.error("refusing to skip the ratchet on CI (pin the baseline with --write on this platform)");
      process.exit(EXIT_UNVERIFIED_ON_CI);
    }
    console.log(message);
    process.exit(0);
  }
  if (entry.skipped > (recorded.skipped ?? 0)) {
    console.error(
      `skipped tests grew on ${PLATFORM}: ${entry.skipped} > ${recorded.skipped} (review the new skips)`,
    );
    for (const suite of entry.skippedSuites) {
      console.error(` - ${suite.suite}: ${suite.skipped}/${suite.tests}`);
    }
    process.exit(EXIT_GREW);
  }
  console.log(
    `skipped-test budget ok (${PLATFORM}): skipped=${entry.skipped}/${recorded.skipped}, tests=${entry.tests}`,
  );
  process.exit(0);
}

console.log(JSON.stringify({ platform: PLATFORM, ...entry }, null, 2));
