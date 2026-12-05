#!/usr/bin/env node
// Read-only health gate for the live DeepSeek Harness profile.
//
// Why: the harness that verifies this repository had no gate of its own. The
// profile can boot while its memory distillation, learning loop, skill policy,
// budget or plugin toggles are silently degraded. This script turns those
// failure modes into a small, repeatable checklist with evidence.
//
// Usage:
//   node tools/dsh-harness-gate.mjs [--profile web] [--strict] [--json]
//
// Exit codes: 0 = pass/warn, 1 = fail, 2 = bad invocation.
// It never writes to the profile and never starts/stops DSH.

import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import net from 'node:net';

const args = process.argv.slice(2);
const profile = valueOf('--profile') ?? 'web';
const strict = args.includes('--strict');
const asJson = args.includes('--json');
const dshHome = process.env.DSH_HOME || path.join(os.homedir(), '.dsh');
const profileDir = path.join(dshHome, 'profiles', profile);

const checks = [];
function add(status, name, detail) {
  checks.push({ status, name, detail });
}
function pass(name, detail) { add('PASS', name, detail); }
function warn(name, detail) { add('WARN', name, detail); }
function fail(name, detail) { add('FAIL', name, detail); }
function readText(file) {
  try { return fs.readFileSync(file, 'utf8'); } catch { return null; }
}
function readJson(file) {
  const text = readText(file);
  if (text === null) return null;
  try { return JSON.parse(text); } catch { return null; }
}
function valueOf(flag) {
  const i = args.indexOf(flag);
  return i >= 0 && args[i + 1] && !args[i + 1].startsWith('--') ? args[i + 1] : null;
}
function daysAgo(ms) {
  return (Date.now() - ms) / 86400000;
}
function walk(dir, out = []) {
  let entries = [];
  try { entries = fs.readdirSync(dir, { withFileTypes: true }); } catch { return out; }
  for (const entry of entries) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) walk(full, out);
    else if (entry.isFile()) {
      try { out.push({ path: full, size: fs.statSync(full).size, mtimeMs: fs.statSync(full).mtimeMs }); } catch {}
    }
  }
  return out;
}

// ---------------------------------------------------------------------------
// 1. Patch layer: ids, unsafe values, duplicate entries
// ---------------------------------------------------------------------------
const patchPath = path.join(profileDir, 'cordis.patch.yml');
const patchText = readText(patchPath);
const patchEntries = [];
if (patchText === null) {
  fail('profile patch present', `${patchPath} is missing`);
} else {
  let current = null;
  for (const line of patchText.split(/\r?\n/)) {
    const idMatch = line.match(/^-\s+id:\s*['"]?([^'"\s]+)['"]?\s*$/);
    if (idMatch) {
      current = { id: idMatch[1], disabled: false, name: null, maxParallelToolCalls: null, overLimit: null, daily: null, monthly: null };
      patchEntries.push(current);
      continue;
    }
    if (!current) continue;
    const nameMatch = line.match(/^\s+name:\s*['"]?([^'"\s]+)['"]?\s*$/);
    if (nameMatch) current.name = nameMatch[1];
    if (/^\s+disabled:\s*true\s*$/.test(line)) current.disabled = true;
    const parallel = line.match(/^\s+maxParallelToolCalls:\s*(\d+)\s*$/);
    if (parallel) current.maxParallelToolCalls = Number(parallel[1]);
    const over = line.match(/^\s+overLimit:\s*['"]?([a-z]+)['"]?\s*$/);
    if (over) current.overLimit = over[1];
    const daily = line.match(/^\s+daily:\s*(\d+(?:\.\d+)?)\s*$/);
    if (daily) current.daily = Number(daily[1]);
    const monthly = line.match(/^\s+monthly:\s*(\d+(?:\.\d+)?)\s*$/);
    if (monthly) current.monthly = Number(monthly[1]);
  }
  const ids = patchEntries.map((entry) => entry.id);
  const duplicates = ids.filter((id, index) => ids.indexOf(id) !== index);
  if (duplicates.length) fail('patch ids unique', `duplicates: ${[...new Set(duplicates)].join(', ')}`);
  else pass('patch ids unique', `${patchEntries.length} entries`);

  const agentLoop = patchEntries.find((entry) => entry.id === 'agent-loop');
  if (agentLoop && agentLoop.maxParallelToolCalls !== null) {
    if (agentLoop.maxParallelToolCalls > 32) fail('agent-loop parallel cap', `${agentLoop.maxParallelToolCalls} > 32`);
    else if (agentLoop.maxParallelToolCalls > 16) warn('agent-loop parallel cap', `${agentLoop.maxParallelToolCalls} > 16`);
    else pass('agent-loop parallel cap', String(agentLoop.maxParallelToolCalls));
  } else {
    warn('agent-loop parallel cap', 'not pinned in the profile patch');
  }

  const budget = patchEntries.find((entry) => entry.id === 'budget');
  if (budget && budget.overLimit === 'block' && budget.daily !== null) {
    pass('budget hard stop', `overLimit=block daily=${budget.daily} monthly=${budget.monthly}`);
  } else if (budget && budget.overLimit) {
    warn('budget policy', `overLimit=${budget.overLimit}; expected block`);
  } else {
    warn('budget policy', 'no overLimit=block patch entry');
  }

  const hermes = patchEntries.find((entry) => entry.id === 'hermes-loop');
  if (hermes && hermes.disabled) fail('hermes-loop enabled', 'disabled by the profile patch');
  else pass('hermes-loop enabled', 'kept armed (latest review writes a skill)');
}

// ---------------------------------------------------------------------------
// 2. Exact pins and installed versions
// ---------------------------------------------------------------------------
const packagePath = path.join(profileDir, 'package.json');
const manifest = readJson(packagePath);
if (!manifest) {
  fail('profile package.json', `${packagePath} is missing or invalid JSON`);
} else {
  const deps = manifest.dependencies || {};
  const unpinned = Object.entries(deps).filter(([, spec]) => !/^\d+\.\d+\.\d+(?:[-+][0-9A-Za-z.-]+)?$/.test(spec));
  if (unpinned.length) fail('exact dependency pins', unpinned.map(([name, spec]) => `${name}=${spec}`).join(', '));
  else pass('exact dependency pins', `${Object.keys(deps).length}/${Object.keys(deps).length}`);

  let missing = 0;
  let mismatched = 0;
  for (const [name, spec] of Object.entries(deps)) {
    const installed = readJson(path.join(profileDir, 'node_modules', name, 'package.json'));
    if (!installed) { missing++; continue; }
    if (installed.version !== spec) { mismatched++; }
  }
  if (missing || mismatched) fail('installed versions match pins', `missing=${missing} mismatched=${mismatched}`);
  else pass('installed versions match pins', `${Object.keys(deps).length} packages`);

  const bundles = manifest.dsh?.profile?.bundles || [];
  if (bundles.length < 5) warn('bundle roster', `${bundles.length} bundles`);
  else pass('bundle roster', `${bundles.length} bundles`);
}

// ---------------------------------------------------------------------------
// 3. Market toggle vs loader ids
// ---------------------------------------------------------------------------
const marketState = readJson(path.join(profileDir, '.dsh-market', 'state.json'));
if (!marketState) {
  warn('market state', 'not readable');
} else {
  const disabled = Array.isArray(marketState.disabled) ? marketState.disabled : [];
  const namedEntries = new Set(patchEntries.filter((entry) => entry.name).map((entry) => entry.name));
  const unmatched = disabled.filter((name) => !namedEntries.has(name));
  if (unmatched.length) warn('market toggle targets', `no named loader entry for: ${unmatched.join(', ')}`);
  else pass('market toggle targets', `${disabled.length} disabled package(s)`);
}

// ---------------------------------------------------------------------------
// 4. Learning loop: does it produce anything?
// ---------------------------------------------------------------------------
const activityPath = path.join(dshHome, 'hermes-loop', 'activity.jsonl');
const activityText = readText(activityPath);
if (!activityText) {
  warn('hermes-loop activity', 'activity.jsonl not readable');
} else {
  const events = activityText.split(/\r?\n/).filter(Boolean).map((line) => {
    try { return JSON.parse(line); } catch { return null; }
  }).filter(Boolean);
  const starts = events.filter((event) => event.event === 'review-start');
  const errors = events.filter((event) => event.event === 'review-error');
  const empty = events.filter((event) => event.event === 'review-output' && Number(event.chars) === 0);
  const writes = events.filter((event) => event.event === 'write-outcome' && event.result === 'created');
  const lastWrite = writes.length ? writes[writes.length - 1] : null;
  const age = lastWrite ? daysAgo(Date.parse(lastWrite.at)) : Infinity;
  const detail = `starts=${starts.length} errors=${errors.length} empty=${empty.length} writes=${writes.length}` +
    (lastWrite ? ` last-write=${age.toFixed(1)}d` : '');
  if (writes.length === 0) fail('hermes-loop output', detail);
  else if (age > 7) warn('hermes-loop output', detail);
  else pass('hermes-loop output', detail);
}

const usage = readJson(path.join(dshHome, 'hermes-loop', 'usage.json'));
if (usage?.catalog && typeof usage.catalog === 'object') {
  const size = Object.keys(usage.catalog).length;
  if (size > 150) warn('skill catalog snapshot', `${size} entries (policy may lag; target <= 150)`);
  else pass('skill catalog snapshot', `${size} entries`);
}

// ---------------------------------------------------------------------------
// 5. Memory: distillation route and active 400s
// ---------------------------------------------------------------------------
const memoryLog = readText(path.join(dshHome, 'memory', 'memory.log'));
if (!memoryLog) {
  warn('memory log', 'memory.log not readable');
} else {
  const lines = memoryLog.split(/\r?\n/).filter(Boolean);
  let lastRoute = -1;
  for (let i = lines.length - 1; i >= 0; i -= 1) {
    if (lines[i].includes('蒸馏模型路由:')) { lastRoute = i; break; }
  }
  const route = lastRoute >= 0 ? lines[lastRoute].replace(/^.*蒸馏模型路由:\s*/, '').trim() : 'unknown';
  const afterRoute = lastRoute >= 0 ? lines.slice(lastRoute + 1) : lines.slice(-80);
  const missingSession = afterRoute.filter((line) => line.includes('MissingSessionID'));
  if (missingSession.length) fail('memory distill route', `${route}; ${missingSession.length} MissingSessionID error(s) after last reload`);
  else if (route.includes('opencode-go')) warn('memory distill route', `${route} (session-header provider; pin a static route)`);
  else pass('memory distill route', route);

  const recentErrors = lines.slice(-200).filter((line) => line.includes('L1 抽取失败'));
  if (recentErrors.length > 10 && !missingSession.length) warn('memory extraction errors', `${recentErrors.length} in the last 200 lines`);
}

const applyError = path.join(dshHome, 'logs', 'dsh-memory-apply-error.log');
if (fs.existsSync(applyError)) {
  const stat = fs.statSync(applyError);
  const age = daysAgo(stat.mtimeMs);
  if (age < 1) warn('memory hook reinstall', `apply error log touched ${age.toFixed(1)}d ago`);
}

// ---------------------------------------------------------------------------
// 6. Skill policy state
// ---------------------------------------------------------------------------
const skillState = readJson(path.join(dshHome, 'skills-manager', 'state.json'));
if (!skillState) {
  warn('skill policy', 'skills-manager/state.json missing (all sources enabled)');
} else {
  const disabled = Object.values(skillState.disabledSkills || {}).reduce((sum, list) => sum + (Array.isArray(list) ? list.length : 0), 0);
  if (skillState.version !== 1) fail('skill policy', `unexpected state version ${skillState.version}`);
  else if (disabled === 0) warn('skill policy', 'state exists but disables nothing');
  else pass('skill policy', `${disabled} disabled entries across ${Object.keys(skillState.disabledSkills || {}).length} roots`);
}

// ---------------------------------------------------------------------------
// 7. Artifact pressure (reported, never deleted here)
// ---------------------------------------------------------------------------
const hermesDir = path.join(process.cwd(), '.hermes');
if (fs.existsSync(hermesDir)) {
  const files = walk(hermesDir);
  const bytes = files.reduce((sum, file) => sum + file.size, 0);
  const disposable = files.filter((file) => {
    const rel = path.relative(hermesDir, file.path).replaceAll('\\', '/');
    if (/^(plans|audits|assessments|research)(\/|$)/.test(rel)) return false;
    return /\.log$/i.test(file.path) || /(^|\/)(tmp|verify|screenshots)\//.test(rel);
  });
  const oldDisposable = disposable.filter((file) => daysAgo(file.mtimeMs) > 30);
  const reclaim = oldDisposable.reduce((sum, file) => sum + file.size, 0);
  const detail = `${(bytes / 1024 / 1024).toFixed(1)} MB, ${files.length} files; disposable >30d: ${oldDisposable.length} files / ${(reclaim / 1024 / 1024).toFixed(1)} MB`;
  if (reclaim > 50 * 1024 * 1024) warn('workspace artifacts', detail);
  else pass('workspace artifacts', detail);
}

const shadowLog = path.join(dshHome, 'logs', 'shadow-auditor', `${new Date().toISOString().slice(0, 7)}.jsonl`);
if (fs.existsSync(shadowLog)) {
  const stat = fs.statSync(shadowLog);
  if (stat.size > 10 * 1024 * 1024) warn('shadow auditor log', `${(stat.size / 1024 / 1024).toFixed(1)} MB`);
  else pass('shadow auditor log', `${(stat.size / 1024 / 1024).toFixed(1)} MB`);
}

// ---------------------------------------------------------------------------
// 8. Web endpoint (informational; not a failure for a CLI gate)
// ---------------------------------------------------------------------------
await new Promise((resolve) => {
  const socket = net.connect({ host: '127.0.0.1', port: 3080 });
  const done = (status, detail) => { socket.destroy(); add(status, 'web endpoint :3080', detail); resolve(); };
  socket.setTimeout(800, () => done('INFO', 'no listener'));
  socket.on('connect', () => done('INFO', 'listening'));
  socket.on('error', () => done('INFO', 'no listener'));
});

// ---------------------------------------------------------------------------
// Report
// ---------------------------------------------------------------------------
const failures = checks.filter((check) => check.status === 'FAIL');
const warnings = checks.filter((check) => check.status === 'WARN');
if (asJson) {
  console.log(JSON.stringify({ profile, checks, failures: failures.length, warnings: warnings.length }, null, 2));
} else {
  console.log(`DSH harness gate — profile ${profile}`);
  for (const check of checks) console.log(`${check.status.padEnd(4)}  ${check.name}${check.detail ? ` — ${check.detail}` : ''}`);
  console.log(`\nsummary: ${failures.length} fail, ${warnings.length} warn, ${checks.length} checks`);
}
process.exit(failures.length || (strict && warnings.length) ? 1 : 0);
