#!/usr/bin/env node
// Fails when native code looks up a Kotlin method by name that the R8 keep rules do not protect.
//
// llama_jni.cpp resolves its callbacks at runtime (GetObjectClass + GetMethodID(cls, "onToken",
// "([B)Z")). R8 cannot see those lookups, so on a release build it may inline, merge or strip the
// method, and GetMethodID then returns null the first time a local model runs. The release smoke
// test never loads a model, so nothing else would catch it. Each looked-up method must be
// declared in a Kotlin interface kept with `{ *; }` together with its implementors, or in a class
// kept with `{ *; }`.
//
//   node tools/check-jni-keep-rules.mjs            check the repo
//   node tools/check-jni-keep-rules.mjs --self-test
import { readFileSync, readdirSync, statSync } from 'node:fs';
import { join, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..');
const NATIVE_FILES = ['llama-cpp/src/main/cpp/llama_jni.cpp'];
const KOTLIN_DIRS = ['llama-cpp/src/main/java'];
const KEEP_FILE = 'app/src/main/keepRules/rikkahub.keep';

/** Method names native code looks up on app classes (java/* lookups are left out). */
export function nativeLookups(cpp) {
  const names = new Set();
  for (const m of cpp.matchAll(/Get(?:Static)?(?:Method|Field)ID\(\s*[^,]+,\s*"([^"]+)"\s*,\s*"([^"]*)"\s*\)/g)) {
    names.add(m[1]);
  }
  const classes = new Set();
  for (const m of cpp.matchAll(/FindClass\(\s*"([^"]+)"\s*\)/g)) {
    if (!m[1].startsWith('java/')) classes.add(m[1].replaceAll('/', '.'));
  }
  return { names, classes };
}

/**
 * Where each method is declared, as { fqcn, isInterface }. A declaration at column 0 is top
 * level; an indented interface or class is nested in the last top-level type (Outer$Inner).
 */
export function declarations(kotlinSources) {
  const found = new Map();
  for (const src of kotlinSources) {
    const pkg = /^package\s+([\w.]+)/m.exec(src)?.[1] ?? '';
    let outer = null;
    const stack = [];
    for (const line of src.split(/\r?\n/)) {
      const top = /^(?:(?:internal|private|public|abstract|open|sealed|data|fun)\s+)*(object|class|interface)\s+(\w+)/.exec(line);
      if (top) {
        outer = top[2];
        stack.length = 0;
        stack.push({ fqcn: `${pkg}.${outer}`, isInterface: top[1] === 'interface', indent: 0 });
        continue;
      }
      const nested = /^(\s+)(?:(?:internal|private|public|abstract|open|sealed|data|fun)\s+)*(interface|class|object)\s+(\w+)/.exec(line);
      if (nested && outer) {
        const indent = nested[1].length;
        while (stack.length > 1 && stack[stack.length - 1].indent >= indent) stack.pop();
        stack.push({ fqcn: `${stack[stack.length - 1].fqcn}$${nested[3]}`, isInterface: nested[2] === 'interface', indent });
        continue;
      }
      // Declarations only: an override (an anonymous implementor's included) declares nothing, and
      // anonymous implementors are exactly what R8 merges into the enclosing class.
      const fn = /^(\s*)(?:(?:open|abstract|internal|public|suspend|external)\s+)*fun\s+(\w+)\s*\(/.exec(line);
      if (fn && stack.length && !/\boverride\b/.test(line)) {
        const indent = fn[1].length;
        while (stack.length > 1 && stack[stack.length - 1].indent >= indent) stack.pop();
        const owner = stack[stack.length - 1];
        if (!found.has(fn[2])) found.set(fn[2], []);
        found.get(fn[2]).push(owner);
      }
    }
  }
  return found;
}

const escape = (s) => s.replaceAll('.', '\\.').replaceAll('$', '\\$');

/** True when the keep rules protect [owner]'s members as native code needs them. */
export function kept(keep, owner) {
  const name = escape(owner.fqcn);
  if (owner.isInterface) {
    const iface = new RegExp(`-keep\\s+interface\\s+${name}\\s*\\{\\s*\\*;\\s*\\}`).test(keep);
    const impls = new RegExp(`-keep\\s+class\\s+\\*\\s+implements\\s+${name}\\s*\\{\\s*\\*;\\s*\\}`).test(keep);
    return iface && impls;
  }
  return new RegExp(`-keep\\s+class\\s+${name}\\s*\\{\\s*\\*;\\s*\\}`).test(keep);
}

export function check(cpp, kotlinSources, keep) {
  const problems = [];
  const { names, classes } = nativeLookups(cpp);
  const decl = declarations(kotlinSources);
  for (const name of names) {
    const owners = decl.get(name);
    if (!owners) {
      problems.push(`native code looks up "${name}" but no Kotlin declaration was found`);
      continue;
    }
    if (!owners.some((o) => kept(keep, o))) {
      problems.push(`"${name}" (declared in ${owners.map((o) => o.fqcn).join(', ')}) is not protected by a { *; } keep rule${owners.some((o) => o.isInterface) ? ' for the interface and its implementors' : ''}`);
    }
  }
  for (const cls of classes) {
    if (!kept(keep, { fqcn: cls, isInterface: false })) problems.push(`native code finds class ${cls}, which no { *; } keep rule protects`);
  }
  return { problems, lookups: names.size + classes.size };
}

function kotlinFiles(dir) {
  const out = [];
  for (const entry of readdirSync(dir)) {
    const p = join(dir, entry);
    if (statSync(p).isDirectory()) out.push(...kotlinFiles(p));
    else if (p.endsWith('.kt')) out.push(p);
  }
  return out;
}

function selfTest() {
  const cpp = 'env->GetMethodID(c, "onToken", "([B)Z"); env->GetMethodID(c, "onStats", "(I)V"); env->FindClass("java/lang/String");';
  const kt = 'package a.b\nobject Jni {\n    interface Sink {\n        fun onToken(b: ByteArray): Boolean\n        fun onStats(n: Int) {}\n    }\n}\n';
  const good = '-keep interface a.b.Jni$Sink { *; }\n-keep class * implements a.b.Jni$Sink { *; }\n';
  const failures = [];
  if (check(cpp, [kt], good).problems.length !== 0) failures.push('a kept interface and implementors must pass');
  if (check(cpp, [kt], '-keep interface a.b.Jni$Sink { *; }\n').problems.length === 0) failures.push('missing implementors rule must fail');
  if (check(cpp, [kt], '').problems.length === 0) failures.push('no rule must fail');
  if (check('env->GetMethodID(c, "gone", "()V");', [kt], good).problems.length === 0) failures.push('an undeclared lookup must fail');
  // An anonymous implementor inside a kept class must not stand in for the interface's rules.
  const withImpl = kt.replace('object Jni {\n', 'object Jni {\n    val s = object : Sink {\n        override fun onToken(b: ByteArray) = true\n    }\n');
  if (check(cpp, [withImpl], '-keep class a.b.Jni { *; }\n').problems.length === 0) failures.push('an override inside a kept class must not count');
  if (failures.length) {
    console.error(`check-jni-keep-rules self-test FAILED: ${failures.join('; ')}`);
    process.exit(1);
  }
  console.log('check-jni-keep-rules self-test ok');
}

if (process.argv.includes('--self-test')) {
  selfTest();
} else {
  const cpp = NATIVE_FILES.map((f) => readFileSync(join(ROOT, f), 'utf8')).join('\n');
  const kotlin = KOTLIN_DIRS.flatMap((d) => kotlinFiles(join(ROOT, d))).map((f) => readFileSync(f, 'utf8'));
  const keep = readFileSync(join(ROOT, KEEP_FILE), 'utf8');
  const { problems, lookups } = check(cpp, kotlin, keep);
  if (problems.length) {
    for (const p of problems) console.error(`check-jni-keep-rules: ${p}`);
    console.error(`check-jni-keep-rules: FAIL (${problems.length}); see ${KEEP_FILE}`);
    process.exit(1);
  }
  console.log(`check-jni-keep-rules ok: ${lookups} native lookups, all protected`);
}
