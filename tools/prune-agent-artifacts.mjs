#!/usr/bin/env node
// Retention helper for agent-produced artifacts. Dry-run by default.
//
// It only touches disposable run output:
//   <workspace>/.hermes/**/*.log
//   <workspace>/.hermes/{tmp,verify,screenshots}/**  (older than N days)
//   <DSH_HOME>/logs/startup-*.log
//   <DSH_HOME>/logs/shadow-auditor/*.jsonl
// It never touches .hermes/plans, .hermes/audits or .hermes/assessments.
//
// Usage:
//   node tools/prune-agent-artifacts.mjs [--days 30] [--apply] [--json]
//
// Exit codes: 0 = report/apply ok, 1 = bad invocation.

import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';

const args = process.argv.slice(2);
const apply = args.includes('--apply');
const asJson = args.includes('--json');
const daysIndex = args.indexOf('--days');
const days = daysIndex >= 0 && args[daysIndex + 1] ? Number(args[daysIndex + 1]) : 30;
if (!Number.isFinite(days) || days < 1) {
  console.error('usage: node tools/prune-agent-artifacts.mjs [--days 30] [--apply] [--json]');
  process.exit(1);
}
const dshHome = process.env.DSH_HOME || path.join(os.homedir(), '.dsh');
const workspace = process.cwd();
const cutoff = Date.now() - days * 86400000;
const candidates = [];

function collect(file) {
  try {
    const stat = fs.statSync(file);
    if (stat.isFile() && stat.mtimeMs < cutoff) candidates.push({ path: file, size: stat.size, mtimeMs: stat.mtimeMs });
  } catch {}
}
function walk(dir, predicate, out = []) {
  let entries = [];
  try { entries = fs.readdirSync(dir, { withFileTypes: true }); } catch { return out; }
  for (const entry of entries) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      if (predicate(full, true)) walk(full, predicate, out);
    } else if (predicate(full, false)) collect(full);
  }
  return out;
}

// 1) Run logs in the workspace, anywhere under .hermes except plans/audits/assessments.
const hermes = path.join(workspace, '.hermes');
if (fs.existsSync(hermes)) {
  walk(hermes, (full, isDir) => {
    const rel = path.relative(hermes, full).replaceAll('\\', '/');
    if (/^(plans|audits|assessments|research)(\/|$)/.test(rel)) return false;
    if (isDir) return true;
    return /\.log$/i.test(full) || /(^|\/)(tmp|verify|screenshots)\//.test(rel);
  });
}

// 2) DSH startup logs.
const logDir = path.join(dshHome, 'logs');
try {
  for (const name of fs.readdirSync(logDir)) {
    if (/^startup-.*\.log$/.test(name)) collect(path.join(logDir, name));
  }
} catch {}

// 3) Shadow-auditor monthly JSONL logs (current month is normally the only one).
const shadowDir = path.join(logDir, 'shadow-auditor');
try {
  for (const name of fs.readdirSync(shadowDir)) {
    if (/^\d{4}-\d{2}\.jsonl$/.test(name)) collect(path.join(shadowDir, name));
  }
} catch {}

const total = candidates.reduce((sum, item) => sum + item.size, 0);
const report = candidates
  .sort((a, b) => a.mtimeMs - b.mtimeMs)
  .map((item) => ({ path: item.path, mb: Number((item.size / 1024 / 1024).toFixed(2)), ageDays: Number(((Date.now() - item.mtimeMs) / 86400000).toFixed(1)) }));

if (apply) {
  for (const item of candidates) {
    try { fs.unlinkSync(item.path); } catch {}
  }
}

if (asJson) {
  console.log(JSON.stringify({ days, apply, files: report.length, mb: Number((total / 1024 / 1024).toFixed(1)), candidates: report }, null, 2));
} else {
  console.log(`agent artifact retention — ${apply ? 'APPLY' : 'DRY RUN'} · older than ${days}d`);
  console.log(`reclaimable: ${report.length} files / ${(total / 1024 / 1024).toFixed(1)} MB`);
  for (const item of report.slice(0, 20)) console.log(`  ${item.ageDays}d  ${item.mb} MB  ${item.path}`);
  if (report.length > 20) console.log(`  ... ${report.length - 20} more`);
  if (!apply && report.length) console.log('re-run with --apply to delete these files');
}
