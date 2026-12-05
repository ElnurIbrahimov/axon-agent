# Model download integrity

**Audit reference:** 2026-10-18 P1.2.3. **Status:** rails implemented; **all curated catalog
entries now pin the vendor SHA-256** (HuggingFace LFS oid); uncurated/manual URLs keep the
trust-on-first-use pin.

## What is enforced today (`local-llm/ModelInstall.kt`)

| Rail | Behaviour |
|---|---|
| Free-space precheck | When `Content-Length`/`Content-Range` gives the real size, the download refuses to start unless `usable >= needed + 64 MiB` reserve; the partial is never written into a full partition. |
| Resume policy | A leftover `.partial` resumes only for a commit-pinned HuggingFace `/resolve/<hex>/` URL. `main`, branch names and short hex refs discard the partial and restart from zero, so a resume cannot splice two file versions. |
| HTML/magic-byte guards | HTML content types and HTML magic bytes are rejected; the extension's magic bytes are checked before the file is registered. |
| Streaming SHA-256 | The stream is always hashed (including the resumed prefix). The catalog checksum (`LiteRtCatalog`/`LlamaCppCatalog` `sha256`) is verified at the end; a mismatch deletes the partial and fails with a clear message. |
| Curated vendor digests | Every curated entry (10 LiteRT + 3 llama.cpp) carries the HuggingFace LFS oid of its exact `modelFile`/`file`; the sizes were re-read from the same tree API. Tests fail if an entry loses its digest, if a digest is not 64-char lowercase hex, or if two entries share one. |
| TOFU pin | Only an **uncurated** download (manual URL) writes `<model>.sha256` next to the model. Later downloads of the same target verify against that pin, so swapped content fails even without a vendor hash. A malformed/absent pin disables verification; the sidecar is written only after the rename succeeds. |
| Partial cleanup | Aborts, short reads, magic-byte failures, checksum mismatches and rename failures all delete the temporary file. |

## Remaining gap (honest)

A model added to the catalog **without** a digest still relies on the TOFU pin (point 1-2
below); the curated lists themselves are fully pinned. The LFS oid is the vendor-published
sha256 of the stored blob, not a locally recomputed hash — it is the same value
`sha256sum` would produce for a complete download.

1. the TOFU pin protects repeated installs of the same target from silent content swaps;
2. a first install from a changed remote is inherently unverified — the same trust model as
   any download from the provider, mitigated by the immutable-ref resume rule (pin a commit
   hash for reproducibility);
3. the UI passes `expectedSha256 = entry.sha256` through `startManualDownload`, so a catalog
   digest is the only change needed to enable vendor verification (no plumbing).

**Adding an entry:** read the file's `lfs.oid` (and `size`) from
`https://huggingface.co/api/models/<repo>/tree/main`, put both in the catalog entry, and run
the catalog tests. Never copy a hash from an untrusted page or invent one.

## How to reset a TOFU pin

Delete `<model>.sha256` (or uninstall the model and reinstall). A mismatch keeps the pin so
the same changed content cannot slip through on retry.
