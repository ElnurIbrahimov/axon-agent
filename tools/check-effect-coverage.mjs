#!/usr/bin/env node
// audit-2026-10-25 1.5 - a ratchet for the EFFECT CONTRACT on mutating tools.
//
// audit 0.4 found eight tools answering `success: true` for a call that merely did not throw:
// send_sms asserted delivery with null PendingIntents, notification_reply did the same after a void
// pi.send(), and volume/ringer/DND reported success with the getter sitting unused. Those eight were
// fixed, but nothing stops the next tool from being written the same way - and nothing tells us how
// many were missed.
//
// This measures that, and freezes it:
//   a tool counts as CONTRACTED when its declaration site (or the file it lives in) carries an
//   `effect:` field through `withEffect(...)`, or is explicitly listed in the baseline as
//   "no-readback" (the platform gives no way to observe the effect - SMS delivery, remote replies).
//
// The metric may only shrink: `--check` fails when a registered mutating tool has neither, when a
// tool the ledger lists as `accounted` no longer has a contract (it LOST it - `accounted` records
// what had one, it does not excuse lacking one now), and when the accounted count drops below the
// frozen floor (an entry disappeared, not fixed).
//
// Usage:
//   node tools/check-effect-coverage.mjs --write <ledger.json>
//   node tools/check-effect-coverage.mjs --check <ledger.json>
//   node tools/check-effect-coverage.mjs --self-test

import { readdirSync, readFileSync, writeFileSync, existsSync, statSync } from "node:fs";
import { join, dirname } from "node:path";

const TOOLS_DIR = "app/src/main/java/me/rerere/rikkahub/data/ai/tools";
// audit-2026-10-25 round 12 - tool declarations are not all under data/ai/tools: the MCP control
// tools live in data/ai/mcp/control, so the inventory was understated by every tool outside this
// directory. The registry of what counts is the POLICY map (only classified tools are checked), so
// the scan has to cover wherever a classified tool can be declared.
const SCAN_ROOTS = [
  // audit-2026-10-25 round 16 - widened twice now: data/ai/tools missed the MCP control tools
  // (data/ai/mcp/control) and data/ai missed the external-automation tools (automation/). Tool
  // declarations live anywhere in the app, so scan the app package and let the POLICY map decide
  // which names count - the registry, not the directory, is the universe.
  "app/src/main/java/me/rerere/rikkahub",
];
const POLICY_FILE = join(TOOLS_DIR, "ToolPolicyMetadata.kt");
const DEFAULTS_FILE = join(TOOLS_DIR, "ToolApprovalDefaults.kt");

/** Policy classes that describe an effect on the world - these need a contract. */
// The real ToolPolicyClass values. An earlier draft of this script guessed "SEND_REMOTE" and
// "DESTRUCTIVE", which do not exist - the effect was that every remote write (send_sms,
// notification_reply, telegram_send_message) was invisible to the very ratchet meant to cover it.
const MUTATING_CLASSES = new Set(["WRITE_LOCAL", "WRITE_REMOTE", "SPEND", "PRIVILEGED"]);

function sourceFiles(dir) {
  const out = [];
  for (const entry of readdirSync(dir, { withFileTypes: true })) {
    const path = join(dir, entry.name);
    if (entry.isDirectory()) out.push(...sourceFiles(path));
    else if (entry.name.endsWith(".kt")) out.push(path);
  }
  return out;
}

function readText(path) {
  try {
    return readFileSync(path, "utf8");
  } catch {
    return "";
  }
}

/** tool name -> policy class, from the classification map. */
function policyClasses() {
  const text = readText(POLICY_FILE);
  const map = new Map();
  const re = /"([a-z0-9_]+)"\s+to\s+ToolPolicyClass\.([A-Z_]+)/g;
  let match;
  while ((match = re.exec(text)) !== null) map.set(match[1], match[2]);
  return map;
}

/** Every tool registered in the registry (name = "..." in a Tool definition). */
function toolCorpus() {
  const byTool = new Map();
  // audit-2026-10-25 round 24 - some tools declare `name = SomeDefaults.CLICK` instead of a string
  // literal (the whole browser family does). Without resolving those constants the scanner saw zero
  // browser tools, so their contracts could never be counted.
  const constants = new Map();
  for (const root of SCAN_ROOTS) {
    for (const file of sourceFiles(root)) {
      const text = readText(file);
      for (const m of text.matchAll(/const\s+val\s+([A-Z_][A-Z0-9_]*)\s*=\s*"([a-z0-9_]+)"/g)) {
        // audit-2026-10-25 round 82 - constant names collide across files: CommitmentStore also
        // declares `const val OPEN = "open"`, which silently overwrote BrowserToolDefaults.OPEN =
        // "browser_open". browser_open's contract was attributed to a non-existent tool called
        // "open" and never counted. Keep every candidate; disambiguate by the policy map below.
        if (!constants.has(m[1])) constants.set(m[1], new Set());
        constants.get(m[1]).add(m[2]);
      }
    }
  }
  const knownTools = new Set(policyClasses().keys());
  const resolveConstant = (ref) => {
    const candidates = constants.get(ref);
    if (!candidates) return undefined;
    for (const c of candidates) if (knownTools.has(c)) return c;
    return [...candidates][0];
  };
  for (const root of SCAN_ROOTS) for (const file of sourceFiles(root)) {
    const text = readText(file);
    // audit-2026-10-25 1.5b - scope the check to the tool's OWN declaration block. Reading the
    // whole file marked every tool in a shared file as contracted the moment one of them gained
    // withEffect(): converting delete_file "contracted" copy_file/move_file/write_binary_file in
    // the same file, inflating the count 10 -> 15 with no work done.
    // audit-2026-10-25 round 117 - the split must anchor to the START of a line. Without the `^`/`m`
    // an ordinary local variable such as `val name = TmuxOps.sessionName(...)` inside a tool body
    // split the block in half, and everything after it (including the verdict) was attributed to a
    // block whose name is not a tool and silently dropped.
    for (const block of text.split(/(?=^\s*name\s*=\s*(?:"|[A-Z]))/m)) {
      const head = /^\s*name\s*=\s*(?:"([a-z0-9_]+)"|([A-Za-z_][\w.]*))/.exec(block);
      if (!head) continue;
      // Either a literal name, or a constant reference resolved through `constants`.
      const tool = head[1] ?? resolveConstant(head[2].split(".").pop());
      if (!tool) continue;
      if (!byTool.has(tool)) byTool.set(tool, []);
      byTool.get(tool).push({ file, text: block });
    }
  }
  return byTool;
}

// audit-2026-10-27 1.5 - comments are not evidence. A commented-out withEffect() used to count as
// a contract, and `val effect: VibrationEffect` in VibrateTool matched the old `effect: ` marker,
// so a tool with no verdict at all was counted as contracted. Strip comments before matching.
function stripComments(text) {
  return text
    .replace(/\/\*[\s\S]*?\*\//g, "")
    .replace(/\/\/[^\n]*/g, "");
}

// A verdict-bearing call must name a ToolEffect value, or delegate to a helper that computes one
// from an observation. `withEffect(somethingElse)` is not enough on its own.
const VERDICT_TOKEN = /ToolEffect\.|readbackEffect\(|exitCodeEffect\(/;
const ENVELOPE_CALL = /withEffect(?:Field)?\(/;

function hasContract(sites) {
  return sites.some(({ text }) => {
    const code = stripComments(text);
    if (ENVELOPE_CALL.test(code) && VERDICT_TOKEN.test(code)) return true;
    return [
      // The batch tools share one summary helper that now publishes the verdict, so calling it is
      // evidence of a declared contract just as much as an inline withEffectField would be.
      "batchSummary(",
      // audit-2026-10-25 round 24 - the browser action tools all run through withDiff(), which
      // compares the page body before and after and attaches the verdict. One helper, six tools.
      "withDiff(",
      // round 25 - every actuation tool runs through withActionEnvelope(), which now always publishes
      // a verdict derived from the before/after accessibility-tree hash.
      "withActionEnvelope(",
      // round 43 - the ssh tools all execute through runOnSession(), which attaches the verdict
      // derived from the channel exit status.
      "runOnSession(",
      // round 44 - execOneShot() delegates to runOnSession() (SshTool.kt:621), so callers of it
      // inherit the same exit-status verdict.
      "execOneShot(",
      // round 60 - the intent tools share fireIntent(), which now publishes DISPATCHED.
      "fireIntent(",
      // round 101 - the agent-keyboard tools publish DISPATCHED through the shared ok() builder.
      // Key presses are accepted by the IME; whether the focused field changed is not read back.
      "ok {",
      // round 106 - binary writes go through writeBinaryFileContent(), which now sizes the document
      // back through the resolver instead of trusting the output stream.
      "writeBinaryFileContent(",
      // A raw effect field is still a verdict declaration (run_js's trailing part, manual payloads).
      'put("effect"',
    ].some((marker) => code.includes(marker));
  });
}

// A tool that is another tool with a narrower input - research_digest is
// `base.copy(execute = { input -> ...; base.execute(narrowed) })` over `val base = deepResearchTool(...)`
// - publishes the verdict of the delegate's body, so it is contracted exactly when that delegate is.
// The match is deliberately narrow (it used to be the literal "execute = base.execute", which the
// lambda form no longer contains, so research_digest silently lost its contract):
//   - the block assigns `execute =` either `base.execute` itself or a lambda that calls
//     `base.execute(` before any other `execute =`;
//   - the file holds exactly one `val base = <factory>(`;
//   - <factory> is a function that declares a tool (its first `name = "..."`), and that tool has a
//     contract of its own (checked by the caller; delegation does not chain).
const DELEGATES_TO_BASE =
  /\bexecute\s*=\s*(?:base\.execute\b(?!\s*\()|\{(?:(?!\bexecute\s*=)[\s\S])*?\bbase\.execute\s*\()/;

/** factory function name -> the tool it declares, from comment-stripped source texts. */
function toolFactories(texts) {
  const factories = new Map();
  for (const text of texts) {
    const decls = [...text.matchAll(/^(?:[a-z]+\s+)*fun\s+([A-Za-z_]\w*)\s*\(/gm)];
    decls.forEach((decl, i) => {
      const body = text.slice(decl.index, i + 1 < decls.length ? decls[i + 1].index : text.length);
      const name = /^\s*name\s*=\s*"([a-z0-9_]+)"/m.exec(body);
      if (name && !factories.has(decl[1])) factories.set(decl[1], name[1]);
    });
  }
  return factories;
}

/** The tool a declaration block delegates its execution to, or undefined. `fileText` is a thunk. */
function delegateOf(blockText, fileText, factories) {
  if (!DELEGATES_TO_BASE.test(stripComments(blockText))) return undefined;
  const bases = [...stripComments(fileText()).matchAll(/\bval\s+base\s*=\s*([A-Za-z_]\w*)\s*\(/g)];
  if (bases.length !== 1) return undefined;
  return factories.get(bases[0][1]);
}

/**
 * audit-2026-10-27 1.5 - D1 makes `dispatched` a success, so the remaining overclaim risk is a
 * tool that says VERIFIED without reading anything back. Report those sites; never fail on them
 * (construct-verified tools - keystore sign/decrypt, persisted settings - are legitimately direct).
 */
function unobservedVerified(sites) {
  return sites.some(({ text }) => {
    const code = stripComments(text);
    if (!code.includes("ToolEffect.VERIFIED")) return false;
    return !/readbackEffect\(|exitCodeEffect\(/.test(code);
  });
}

function scan() {
  const classes = policyClasses();
  const corpus = toolCorpus();
  const factories = toolFactories(
    SCAN_ROOTS.flatMap((root) => sourceFiles(root)).map((file) => stripComments(readText(file))),
  );
  const mutating = [];
  for (const [tool, cls] of classes) {
    if (!MUTATING_CLASSES.has(cls)) continue;
    const sites = corpus.get(tool) ?? [];
    const delegate = sites
      .map((site) => delegateOf(site.text, () => readText(site.file), factories))
      .find((name) => name !== undefined && name !== tool);
    mutating.push({
      tool,
      cls,
      contracted: hasContract(sites) || (delegate !== undefined && hasContract(corpus.get(delegate) ?? [])),
      present: sites.length > 0,
      unobservedVerified: unobservedVerified(sites),
    });
  }
  mutating.sort((a, b) => a.tool.localeCompare(b.tool));
  return mutating;
}

/**
 * Mutating tools without a contract that nothing excuses. Only `backlog` (frozen debt) and
 * `noReadback` (no observation point) excuse one. `accounted` used to excuse it too - every name
 * in it went into one `frozen` set - so a tool that LOST its contract was never reported, and
 * research_digest sat there uncontracted while --check passed.
 *   lost:        accounted in the ledger, no contract now (named with a note when not found at all).
 *   unaccounted: never accounted, no contract, not excused.
 */
function uncontractedFindings(mutating, ledger) {
  const accounted = new Set(ledger.accounted ?? []);
  const excused = new Set([...(ledger.backlog ?? []), ...(ledger.noReadback ?? [])]);
  const label = (t) => `${t.tool} (${t.cls})${t.present ? "" : " - no declaration found under the scan roots"}`;
  const uncontracted = mutating.filter((t) => !t.contracted && !excused.has(t.tool));
  return {
    lost: uncontracted.filter((t) => accounted.has(t.tool)).map(label),
    unaccounted: uncontracted.filter((t) => !accounted.has(t.tool)).map(label),
  };
}

function reportUnobservedVerified(mutating) {
  const flagged = mutating.filter((t) => t.unobservedVerified).map((t) => t.tool);
  if (flagged.length === 0) return;
  // audit-2026-10-27 1.5 - WARN, never fail: a construct-verified tool (keystore, persisted
  // settings) legitimately declares VERIFIED with no readback. The point is to make every such
  // site visible for review now that a dispatched effect counts as success.
  console.log(
    `effect-coverage: ${flagged.length} tool(s) report VERIFIED with no readback helper - confirm the observation is real:`,
  );
  for (const name of flagged) console.log(`  - ${name}`);
}

function runSelfTest() {
  const cases = [
    {
      name: "vibrate's `val effect: VibrationEffect` is not a contract",
      text: "val effect: VibrationEffect = VibrationEffect.createOneShot(500, 1)\nvibrator.vibrate(effect)",
      contracted: false,
      unobserved: false,
    },
    {
      name: "a commented-out withEffect does not count",
      text: "// .withEffect(ToolEffect.DISPATCHED)\nbuildJsonObject { }",
      contracted: false,
      unobserved: false,
    },
    {
      name: "a direct VERIFIED with no observation is flagged (warn only)",
      text: "buildJsonObject { }.withEffect(ToolEffect.VERIFIED)",
      contracted: true,
      unobserved: true,
    },
    {
      name: "readbackEffect is a real observation",
      text: "buildJsonObject { }.withEffect(readbackEffect(observed, requested))",
      contracted: true,
      unobserved: false,
    },
  ];
  let failed = false;
  for (const c of cases) {
    const sites = [{ text: c.text }];
    const contracted = hasContract(sites);
    const unobserved = unobservedVerified(sites);
    if (contracted !== c.contracted || unobserved !== c.unobserved) {
      failed = true;
      console.error(
        `effect-coverage self-test FAILED: ${c.name} (contracted=${contracted}, flagged=${unobserved})`,
      );
    } else {
      console.log(`effect-coverage self-test ok: ${c.name}`);
    }
  }

  // Delegation: the research_digest shape counts, near-misses do not.
  const factory = 'fun deepResearchTool(\n    engine: Engine,\n): Tool = Tool(\n    name = "deep_research",\n)\n';
  const factories = toolFactories([factory]);
  const digestFile = (extra = "") =>
    `fun researchDigestTool(): Tool {\n    val base = deepResearchTool(engine)\n${extra}    return base.copy(\n`;
  const lambdaBlock =
    'name = "research_digest",\n    execute = { input ->\n        val q = input.jsonObject["question"]\n' +
    '        base.execute(buildJsonObject { put("question", q) })\n    },\n)\n';
  const via = (block, file = digestFile()) => delegateOf(block, () => file, factories);
  const delegation = [
    { name: "factory deepResearchTool declares deep_research", got: factories.get("deepResearchTool"), want: "deep_research" },
    { name: "execute = { input -> ... base.execute(narrowed) } delegates", got: via(lambdaBlock), want: "deep_research" },
    { name: "execute = base.execute delegates", got: via('name = "d",\n    execute = base.execute,\n)'), want: "deep_research" },
    { name: "base.execute( outside an execute = does not delegate", got: via('name = "x",\n    parameters = { base.execute(it) },\n)'), want: undefined },
    {
      name: "base.execute( after another execute = does not delegate",
      got: via('name = "x",\n    execute = { input -> run(input) },\n    other = { execute = 1; base.execute(it) },\n)'),
      want: undefined,
    },
    { name: "two `val base =` in the file is ambiguous", got: via(lambdaBlock, digestFile("    val base = otherTool()\n")), want: undefined },
    { name: "an unknown factory resolves to nothing", got: via(lambdaBlock, "val base = mysteryTool()\n"), want: undefined },
    { name: "a commented-out delegation does not count", got: via('name = "x",\n    // execute = { input -> base.execute(it) },\n)'), want: undefined },
  ];
  for (const c of delegation) {
    if (c.got !== c.want) {
      failed = true;
      console.error(`effect-coverage self-test FAILED: ${c.name} (got ${c.got}, want ${c.want})`);
    } else {
      console.log(`effect-coverage self-test ok: ${c.name}`);
    }
  }

  // The ledger: an accounted tool that lost its contract is reported; backlog/noReadback excuse.
  const tool = (name, contracted, present = true) => ({ tool: name, cls: "WRITE_LOCAL", contracted, present });
  const findings = uncontractedFindings(
    [tool("kept", true), tool("dropped", false), tool("debt", false), tool("blind", false), tool("fresh", false), tool("moved", false, false)],
    { accounted: ["kept", "dropped", "moved"], backlog: ["debt"], noReadback: ["blind"] },
  );
  const ledgerCases = [
    { name: "an accounted tool without a contract is reported as lost", ok: findings.lost.some((l) => l.startsWith("dropped ")) },
    { name: "an accounted tool the scanner cannot find is reported as lost, with a note", ok: findings.lost.some((l) => l.startsWith("moved ") && l.includes("no declaration found")) },
    { name: "backlog and noReadback excuse a missing contract", ok: ![...findings.lost, ...findings.unaccounted].some((l) => /^(debt|blind) /.test(l)) },
    { name: "a new uncontracted tool is unaccounted, not lost", ok: findings.unaccounted.length === 1 && findings.unaccounted[0].startsWith("fresh ") && !findings.lost.some((l) => l.startsWith("fresh ")) },
    { name: "a contracted accounted tool is not reported", ok: ![...findings.lost, ...findings.unaccounted].some((l) => l.startsWith("kept ")) },
  ];
  for (const c of ledgerCases) {
    if (!c.ok) {
      failed = true;
      console.error(`effect-coverage self-test FAILED: ${c.name} (${JSON.stringify(findings)})`);
    } else {
      console.log(`effect-coverage self-test ok: ${c.name}`);
    }
  }
  if (failed) process.exit(1);
}

function main() {
  const [, , mode, ledgerPath] = process.argv;
  if (mode === "--self-test") {
    runSelfTest();
    return;
  }
  if (!mode || !ledgerPath) {
    console.error("usage: --write <ledger.json> | --check <ledger.json> | --self-test");
    process.exit(2);
  }

  const mutating = scan();
  const accounted = mutating.filter((t) => t.contracted).map((t) => t.tool);
  const missing = mutating.filter((t) => !t.contracted).map((t) => `${t.tool} (${t.cls})`);

  if (mode === "--write") {
    // audit-2026-10-25 round 4 - preserve the no-readback decisions. A --write that reset this list
    // would silently reclassify every permanent case as "fixable debt", and the reasons would have
    // to be re-established by hand from nothing.
    let priorNoReadback = [];
    let priorLedger = {};
    if (existsSync(ledgerPath)) {
      try {
        priorLedger = JSON.parse(readFileSync(ledgerPath, "utf8"));
        priorNoReadback = priorLedger.noReadback ?? [];
      } catch {
        priorNoReadback = [];
      }
    }
    const noReadbackSet = new Set(priorNoReadback);
    writeFileSync(
      ledgerPath,
      `${JSON.stringify(
        {
          note: "audit-2026-10-25 1.5 - mutating tools with an effect contract. May only grow.",
          totalMutating: mutating.length,
          accounted,
          // audit 2026-10-25 1.5 - the frozen debt. Tools here report success without a
          // contract today. The list may only SHRINK: a new mutating tool that is neither
          // accounted nor listed here fails the guard.
          backlog: mutating
            .filter((t) => !t.contracted && !noReadbackSet.has(t.tool))
            .map((t) => t.tool),
          // audit 2026-10-25 round 3 - the third bucket: tools the platform gives NO way to
          // observe (a content:// destination, a remote API with no receipt). They can only ever
          // report `dispatched`. Listing them here keeps the backlog honest instead of implying
          // that every remaining tool is fixable - and the check below fails if one of them ever
          // gains a contract, because that would be claiming proof it cannot have.
          noReadback: [...noReadbackSet],
          // audit-2026-10-25 round 137 - a MONOTONIC FLOOR, added after a negative control showed
          // the ratchet was toothless: moving a tool from contracted back into `backlog` passed the
          // check, so "the debt may only shrink" was a comment, not a rule. This number may only
          // RISE; lowering it is a visible, reviewable edit rather than a silent regression.
          minimumAccounted: Math.max(
            Number(priorLedger?.minimumAccounted ?? 0),
            accounted.length,
          ),
        },
        null,
        2,
      )}\n`,
    );
    console.log(`effect-coverage: wrote ${accounted.length}/${mutating.length} accounted`);
    reportUnobservedVerified(mutating);
    return;
  }

  if (!existsSync(ledgerPath)) {
    console.error(`effect-coverage: ledger missing at ${ledgerPath}`);
    process.exit(1);
  }
  const ledger = JSON.parse(readFileSync(ledgerPath, "utf8"));
  const accountedSet = new Set(ledger.accounted ?? []);
  const backlog = new Set(ledger.backlog ?? []);
  const priorAccounted = accountedSet;
  // audit-2026-10-25 round 3 - the tools the platform gives no observation point for.
  const noReadback = new Set(ledger.noReadback ?? []);

  // 1) a registered mutating tool must be accounted for: contracted, or explicitly no-readback,
  // and one that HAD a contract and lost it is reported as such.
  const { lost, unaccounted } = uncontractedFindings(mutating, ledger);

  // 1b) a no-readback tool must NEVER gain a contract: that would claim proof the platform cannot
  // give. This is the rule that keeps the third bucket from becoming a lie in the other direction.
  const falselyVerified = mutating
    .filter((t) => noReadback.has(t.tool) && t.contracted)
    .map((t) => t.tool);

  // 2) the accounted set may not shrink: a name that vanished is a regression, not a fix.
  const present = new Set(mutating.map((t) => t.tool));
  const vanished = [...accountedSet].filter((name) => !present.has(name));
  const gained = [...backlog].filter((name) => !present.has(name) || mutating.find((t) => t.tool === name)?.contracted);

  let failed = false;
  if (lost.length > 0) {
    failed = true;
    console.error(
      `effect-coverage: ${lost.length} tool(s) listed as accounted in the ledger no longer carry an effect contract:`,
    );
    for (const line of lost) console.error(`  - ${line}`);
    console.error(
      "  Restore the contract (withEffect(...) or a recognised helper), or - if the scanner stopped",
    );
    console.error("  seeing a form that is still there - teach it that form; do not drop the name from the ledger.");
  }
  if (unaccounted.length > 0) {
    failed = true;
    console.error(
      `effect-coverage: ${unaccounted.length} mutating tool(s) report success without an effect contract:`,
    );
    for (const line of unaccounted) console.error(`  - ${line}`);
    console.error(
      "  Fix: return {effect: verified|dispatched|unknown} via withEffect(...), or add the name to",
    );
    console.error("  noReadback in the ledger with a reason when the platform gives no way to tell.");
  }
  if (falselyVerified.length > 0) {
    failed = true;
    console.error(
      `effect-coverage: ${falselyVerified.length} tool(s) are listed no-readback but now declare a contract:`,
    );
    for (const name of falselyVerified) console.error(`  - ${name}`);
    console.error(
      "  A no-readback tool cannot prove its effect. Either the readback really became possible",
    );
    console.error("  (then remove it from noReadback), or the contract is a claim that must go.");
  }
  // audit-2026-10-25 round 137 - the monotonic floor. A tool that regressed from contracted back into
  // the backlog is exactly the regression this ratchet exists to prevent, and the earlier checks let
  // it through (a name in `backlog` counts as "accounted for"). Lowering the floor is a deliberate
  // edit; dropping a contract is not.
  const floor = Number(ledger.minimumAccounted ?? 0);
  if (accounted.length < floor) {
    failed = true;
    const contractedNow = new Set(mutating.filter((t) => t.contracted).map((t) => t.tool));
    const regressed = [...priorAccounted].filter((name) => !contractedNow.has(name));
    console.error(
      `effect-coverage: ${accounted.length} contracted is below the frozen floor of ${floor}.`,
    );
    for (const name of regressed) console.error(`  - ${name} regressed into the backlog`);
    console.error(
      "  A contract was removed. Restore it, or lower minimumAccounted deliberately in the ledger",
    );
    console.error("  (that edit is the review signal).");
  }

  if (vanished.length > 0) {
    failed = true;
    console.error(`effect-coverage: ${vanished.length} ledger entr(ies) no longer exist:`);
    for (const name of vanished) console.error(`  - ${name}`);
  }
  if (gained.length > 0) {
    console.log(`effect-coverage:  backlog tool(s) gained a contract - shrink the ledger`);
  }
  reportUnobservedVerified(mutating);
  if (failed) process.exit(1);
  // report the buckets separately: "unaccounted" used to lump fixable debt together with tools that
  // can never be verified, which reads as more work than actually exists.
  const stillBacklog = mutating.filter((t) => !t.contracted && backlog.has(t.tool));
  const stillNoReadback = mutating.filter((t) => !t.contracted && noReadback.has(t.tool));
  console.log(
    `effect-coverage ok: ${mutating.length} mutating tools, ` +
      `${mutating.filter((t) => t.contracted).length} contracted, ` +
      `${stillBacklog.length} backlog, ${stillNoReadback.length} unverifiable-by-platform`,
  );
}

main();
