#!/usr/bin/env node
// Checks the llama.cpp model catalog against the HuggingFace API: every entry's file must exist
// at the entry's pinned commit, with the byte size and LFS SHA-256 the entry pins, in a public,
// ungated repo.
//
// LlamaCppCatalog.kt pins each file to a commit and the app checks every download against the
// pinned digest, so a wrong pin, or a repo deleted or gated since, would otherwise only show as a
// failed multi-gigabyte download on a phone. It needs the network, so it is a manual check
// (docs/references/gates.md), not part of verify.sh.
//
//   node tools/check-model-catalog.mjs              ask the API about every entry
//   node tools/check-model-catalog.mjs --self-test  offline, against a canned API response
import { readFileSync } from 'node:fs';
import { join, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..');
const CATALOG_FILE = 'llama-cpp/src/main/java/me/rerere/llamacpp/LlamaCppCatalog.kt';
const API = 'https://huggingface.co/api/models';

/** The catalog's entries, read from the Kotlin source: the named arguments of each entry in ENTRIES. */
export function parseCatalog(kotlin) {
  const start = kotlin.indexOf('val ENTRIES');
  if (start < 0) return [];
  // Comments go first, so a name mentioned in one is never read as an argument.
  const code = kotlin.slice(start).replace(/\/\*[\s\S]*?\*\//g, '').replace(/^\s*\/\/.*$/gm, '');
  return code.split('LlamaCppCatalogEntry(').slice(1).map((block) => {
    const text = (name) => new RegExp(`\\b${name}\\s*=\\s*"([^"]*)"`).exec(block)?.[1];
    const size = /\bsizeBytes\s*=\s*([\d_]+)L?\b/.exec(block)?.[1];
    return {
      displayName: text('displayName'),
      repo: text('repo'),
      revision: text('revision'),
      file: text('file'),
      sha256: text('sha256'),
      sizeBytes: size === undefined ? undefined : Number(size.replaceAll('_', '')),
    };
  });
}

/** What is wrong with an entry's pins on their own, before the API is asked anything. */
export function malformed(entry) {
  const problems = [];
  for (const key of ['displayName', 'repo', 'revision', 'file', 'sha256']) {
    if (!entry[key]) problems.push(`no ${key}`);
  }
  if (!Number.isSafeInteger(entry.sizeBytes) || entry.sizeBytes <= 0) problems.push('no sizeBytes');
  // Only a whole commit is immutable: a branch or a short hash can point at another upload later.
  if (entry.revision && !/^[0-9a-f]{40}$/.test(entry.revision)) {
    problems.push(`revision "${entry.revision}" is not a 40-character commit`);
  }
  if (entry.sha256 && !/^[0-9a-f]{64}$/.test(entry.sha256)) problems.push(`sha256 "${entry.sha256}" is not 64 hex characters`);
  return problems;
}

/** Compares an entry with the API's answer for its repo at its revision (`?blobs=true`). */
export function compare(entry, info) {
  const problems = [];
  if (info.sha !== entry.revision) problems.push(`the API resolved the revision to ${info.sha}, not ${entry.revision}`);
  if (info.private) problems.push('the repo is private');
  // The app downloads without a token, so a gated repo refuses every install.
  if (info.gated) problems.push(`the repo is gated (${info.gated})`);
  const sibling = (info.siblings ?? []).find((s) => s.rfilename === entry.file);
  if (!sibling) {
    problems.push(`${entry.file} is not in the repo at ${entry.revision}`);
    return problems;
  }
  if (sibling.size !== entry.sizeBytes) problems.push(`the file is ${sibling.size} bytes, the catalog pins ${entry.sizeBytes}`);
  if (!sibling.lfs) {
    problems.push('the file is not stored in LFS, so the API reports no SHA-256 for it');
  } else if (sibling.lfs.sha256 !== entry.sha256) {
    problems.push(`its LFS sha256 is ${sibling.lfs.sha256}, the catalog pins ${entry.sha256}`);
  }
  return problems;
}

/** Checks every entry, asking [fetchInfo] about each repo at its revision. */
export async function checkCatalog(entries, fetchInfo) {
  const results = [];
  for (const entry of entries) {
    const bad = malformed(entry);
    if (bad.length) {
      results.push({ entry, problems: bad });
      continue;
    }
    try {
      results.push({ entry, problems: compare(entry, await fetchInfo(entry.repo, entry.revision)) });
    } catch (e) {
      results.push({ entry, problems: [`${e.message}${e.cause?.message ? ` (${e.cause.message})` : ''}`] });
    }
  }
  return results;
}

async function fetchFromApi(repo, revision) {
  const url = `${API}/${repo}/revision/${revision}?blobs=true`;
  const response = await fetch(url, {
    headers: { 'User-Agent': 'check-model-catalog' },
    signal: AbortSignal.timeout(60_000),
  });
  // Without a token the API answers 401 for a repo that is missing, private or gated alike.
  if (!response.ok) throw new Error(`HTTP ${response.status} for ${url}: no such repo or commit, or it needs a login`);
  return response.json();
}

// The API's answer for LiquidAI/LFM3-1.7B-GGUF at its pinned commit, cut to the fields read here
// and two of its siblings (one stored in git, one in LFS).
const CANNED_INFO = {
  _id: '6adbfff03357f45be8989b43',
  id: 'LiquidAI/LFM3-1.7B-GGUF',
  sha: 'cd0c74c575b5c416f3011b5b4c298077f26ca8c2',
  private: false,
  gated: false,
  disabled: false,
  siblings: [
    { rfilename: '.gitattributes', blobId: 'a365f7608b49a3c0e61536c445513a3e00de10a1', size: 2031 },
    {
      rfilename: 'LFM3-1.7B-QAD-Q4_0.gguf',
      blobId: '394768bfbb4af027284445ec6acec1af91655bfa',
      size: 1049615680,
      lfs: { sha256: '43a7d09a0e9cba91b63eb7052488b9564569bddfd65754d2e426465e572a7452', size: 1049615680, pointerSize: 135 },
    },
  ],
};

const CANNED_KOTLIN = `
data class LlamaCppCatalogEntry(val displayName: String, val repo: String)
object LlamaCppCatalog {
    val ENTRIES: List<LlamaCppCatalogEntry> = listOf(
        LlamaCppCatalogEntry(
            displayName = "LFM3 1.7B",
            repo = "LiquidAI/LFM3-1.7B-GGUF",
            revision = "cd0c74c575b5c416f3011b5b4c298077f26ca8c2",
            // An older pin, file = "LFM3-1.7B-Q4_K_M.gguf", is only mentioned here.
            file = "LFM3-1.7B-QAD-Q4_0.gguf",
            sha256 = "43a7d09a0e9cba91b63eb7052488b9564569bddfd65754d2e426465e572a7452",
            sizeBytes = 1_049_615_680L,
            minMemGb = 4,
        ),
        LlamaCppCatalogEntry(
            displayName = "Short",
            repo = "owner/short-GGUF",
            revision = "main",
            file = "short.gguf",
            sha256 = "43a7d09a0e9cba91b63eb7052488b9564569bddfd65754d2e426465e572a7452",
            sizeBytes = 10L,
        ),
    )
}
`;

async function selfTest() {
  const failures = [];
  const expect = (ok, what) => {
    if (!ok) failures.push(what);
  };
  const [entry, short] = parseCatalog(CANNED_KOTLIN);
  expect(parseCatalog(CANNED_KOTLIN).length === 2, 'two entries are read, and the data class is not one');
  expect(entry.file === 'LFM3-1.7B-QAD-Q4_0.gguf', 'a name in a comment must not be read as the argument');
  expect(entry.sizeBytes === 1049615680, 'a size with underscores and an L suffix is read as a number');
  expect(malformed(entry).length === 0, 'a whole entry is well formed');
  expect(malformed(short).some((p) => p.includes('40-character')), 'a branch name is refused as a revision');

  expect(compare(entry, CANNED_INFO).length === 0, 'the canned answer matches its own entry');
  const changed = (patch) => compare(entry, { ...CANNED_INFO, ...patch });
  const sibling = CANNED_INFO.siblings[1];
  const withFile = (file) => ({ siblings: [CANNED_INFO.siblings[0], file] });
  expect(changed(withFile({ ...sibling, size: 1 })).some((p) => p.includes('bytes')), 'a size mismatch fails');
  expect(
    changed(withFile({ ...sibling, lfs: { ...sibling.lfs, sha256: '0'.repeat(64) } })).some((p) => p.includes('sha256')),
    'a digest mismatch fails',
  );
  expect(changed(withFile({ ...sibling, lfs: undefined })).some((p) => p.includes('LFS')), 'a file outside LFS fails');
  expect(changed({ siblings: [CANNED_INFO.siblings[0]] }).some((p) => p.includes('not in the repo')), 'a missing file fails');
  expect(changed({ sha: 'f'.repeat(40) }).some((p) => p.includes('resolved')), 'another commit fails');
  expect(changed({ gated: 'auto' }).some((p) => p.includes('gated')), 'a gated repo fails');
  expect(changed({ private: true }).some((p) => p.includes('private')), 'a private repo fails');

  const asked = [];
  const results = await checkCatalog([entry, short, { ...entry, displayName: 'Offline' }], async (repo, revision) => {
    asked.push(`${repo}@${revision}`);
    if (asked.length > 1) throw new Error('fetch failed', { cause: new Error('getaddrinfo ENOTFOUND') });
    return CANNED_INFO;
  });
  expect(results[0].problems.length === 0, 'a matching entry passes the whole check');
  expect(results[1].problems.length > 0 && asked.length === 2, 'a malformed entry fails without asking the API');
  expect(results[2].problems.some((p) => p.includes('ENOTFOUND')), 'a network failure is reported with its cause');

  const real = parseCatalog(readFileSync(join(ROOT, CATALOG_FILE), 'utf8'));
  expect(real.length > 0, `${CATALOG_FILE} has entries`);
  for (const e of real) {
    const problems = malformed(e);
    expect(problems.length === 0, `${CATALOG_FILE}: ${e.displayName ?? e.file}: ${problems.join('; ')}`);
  }

  if (failures.length) {
    console.error(`check-model-catalog self-test FAILED: ${failures.join('; ')}`);
    process.exit(1);
  }
  console.log(`check-model-catalog self-test ok (${real.length} catalog entries well formed)`);
}

if (process.argv.includes('--self-test')) {
  await selfTest();
} else {
  const entries = parseCatalog(readFileSync(join(ROOT, CATALOG_FILE), 'utf8'));
  if (entries.length === 0) {
    console.error(`check-model-catalog: no entries found in ${CATALOG_FILE}`);
    process.exit(1);
  }
  const results = await checkCatalog(entries, fetchFromApi);
  let failed = 0;
  for (const { entry, problems } of results) {
    if (problems.length) {
      failed++;
      for (const p of problems) console.error(`check-model-catalog: ${entry.displayName ?? entry.file}: ${p}`);
    } else {
      console.log(`ok ${entry.repo}@${entry.revision.slice(0, 7)} ${entry.file} (${entry.sizeBytes} bytes)`);
    }
  }
  if (failed) {
    console.error(`check-model-catalog: FAIL (${failed} of ${results.length} entries); see ${CATALOG_FILE}`);
    process.exit(1);
  }
  console.log(`check-model-catalog ok: all ${results.length} entries match the HuggingFace API`);
}
