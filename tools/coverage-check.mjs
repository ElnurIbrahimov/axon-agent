#!/usr/bin/env node
/**
 * Audit 2026-10-18 P2.4.5 - line-coverage ratchet for :ai (the pilot module).
 *
 * JaCoCo works on AGP 9 if the agent is attached to the Test tasks directly (AGP removed
 * `testOptions.enableUnitTestCoverage`); `:ai:jacocoTestReport` produces the XML this reads.
 * The baseline is measured, not aspirational: --check fails when LINE or BRANCH coverage
 * percentage drops, so a new uncovered path cannot silently dilute the number.
 *
 * Usage (from repo root, after :ai:jacocoTestReport):
 *   node tools/coverage-check.mjs --write docs/references/coverage-baseline.json
 *   node tools/coverage-check.mjs --check docs/references/coverage-baseline.json
 */
import { existsSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { dirname, join } from "node:path";

const ROOT = process.cwd();

// audit-2026-10-23 6.1 - the ratchet covers more than the pilot now. :ai is the default so
// existing invocations keep working; --module=app points at the app module's report.
const moduleArg = process.argv.slice(2).find((a) => a.startsWith("--module="));
const MODULE = moduleArg ? moduleArg.split("=")[1] : "ai";
const XML = join(ROOT, MODULE, "build/reports/jacoco/jacocoTestReport/jacocoTestReport.xml");

function readCounters() {
  if (!existsSync(XML)) {
    console.error(`missing JaCoCo XML: ${XML} (run :${MODULE}:jacocoTestReport first)`);
    process.exit(1);
  }
  const xml = readFileSync(XML, "utf8");
  const report = xml.match(/<report\b[\s\S]*<\/report>/)?.[0] ?? "";
  const counter = (type) => {
    const matches = [
      ...report.matchAll(new RegExp(`<counter type="${type}" missed="(\\d+)" covered="(\\d+)"/>`, "g")),
    ];
    // The report-level counter is the LAST one; per-class counters precede it and the first
    // class can legitimately be 0/0.
    const match = matches.at(-1);
    if (!match) return null;
    return { missed: Number(match[1]), covered: Number(match[2]) };
  };
  const line = counter("LINE");
  const branch = counter("BRANCH");
  if (!line || !branch) {
    console.error("JaCoCo XML has no LINE/BRANCH counters");
    process.exit(1);
  }
  const pct = (c) => `${((c.covered * 100) / (c.covered + c.missed)).toFixed(2)}%`;
  return {
    line,
    branch,
    linePct: Number(pct(line).replace("%", "")),
    branchPct: Number(pct(branch).replace("%", "")),
  };
}

const current = readCounters();
const args = process.argv.slice(2);
const writeAt = args.indexOf("--write");
const checkAt = args.indexOf("--check");

if (writeAt >= 0 && args[writeAt + 1]) {
  const target = join(ROOT, args[writeAt + 1]);
  mkdirSync(dirname(target), { recursive: true });
  writeFileSync(
    target,
    `${JSON.stringify(
      {
        generatedBy: "tools/coverage-check.mjs",
        module: MODULE,
        notes:
          `Measured JaCoCo line/branch coverage for :${MODULE} unit tests. Percentages may only go ` +
          "DOWN via a reviewed baseline bump; a drop fails the gate.",
        line: current.line,
        branch: current.branch,
        linePct: current.linePct,
        branchPct: current.branchPct,
      },
      null,
      2,
    )}\n`,
  );
  console.log(`${MODULE} coverage baseline written: line=${current.linePct}% branch=${current.branchPct}%`);
  process.exit(0);
}

if (checkAt >= 0 && args[checkAt + 1]) {
  const baselinePath = join(ROOT, args[checkAt + 1]);
  if (!existsSync(baselinePath)) {
    console.error(`coverage baseline missing: ${args[checkAt + 1]}`);
    process.exit(1);
  }
  const baseline = JSON.parse(readFileSync(baselinePath, "utf8"));
  const problems = [];
  if (current.linePct + 0.01 < baseline.linePct) {
    problems.push(`line coverage dropped: ${current.linePct}% < ${baseline.linePct}%`);
  }
  if (current.branchPct + 0.01 < baseline.branchPct) {
    problems.push(`branch coverage dropped: ${current.branchPct}% < ${baseline.branchPct}%`);
  }
  if (problems.length > 0) {
    console.error("coverage ratchet failed:");
    for (const problem of problems) console.error(` - ${problem}`);
    process.exit(1);
  }
  console.log(
    `${MODULE} coverage ratchet ok: line=${current.linePct}% (baseline ${baseline.linePct}%), ` +
      `branch=${current.branchPct}% (baseline ${baseline.branchPct}%)`,
  );
  process.exit(0);
}

console.log(JSON.stringify(current, null, 2));
