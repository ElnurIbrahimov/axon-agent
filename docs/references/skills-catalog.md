# Skills catalog — sources, install markers, update checks

The featured-skills catalog sheet can read from two sources:

1. **Bundled** (default) — `assets/skill-catalog.json`, shipped with the APK.
2. **Remote** — any https URL returning the same JSON shape. Configure it in the catalog
   sheet's URL field (**blank = bundled**). Fetch failures fall back to the bundled
   catalog with a quiet note; nothing else in the app depends on the remote source.

## Fetch policy

`RemoteSkillCatalogFetcher` mirrors the `SkillUrlImporter` hardening:

- **https only** (the `requireHttps` constructor flag exists for JVM tests only).
- **Loopback rejection** on every hop (`localhost`, `127.0.0.1`, `::1`, `0.0.0.0`,
  IPv4-mapped forms) — checked before any socket is opened and re-checked on redirects.
- **Manual redirects**, max 3 hops, guard re-run per hop.
- **512 KiB hard cap applied during the read** (streaming, never materialized first).
- **Parse is non-fatal**: malformed JSON yields an *empty* catalog (never an exception);
  transport and scheme problems surface as failures so the caller can fall back.

## Install markers + update detection

Installing a skill through the catalog writes `.catalog-meta.json` inside the skill's
directory:

```json
{"catalog_version": 3, "updated_at": "2026-09-29T10:00:00Z",
 "source_url": "https://example.com/catalog.json", "installed_at": 1800000000000}
```

The catalog sheet then badges an installed skill as **Update** when
`catalogUpdateAvailable(entry.updatedAt, marker, catalog.version)` is true:

- the entry carries an `updated_at` newer than the marker's, **or**
- the catalog's `version` moved past the marker's `catalog_version`.

Rules of thumb: no entry stamp → never flag (nothing to compare); no marker → never flag
(the copy wasn't installed from a catalog); a marker without a stamp can only be flagged
by a version bump. Updating reuses the normal import path, which overwrites the skill
atomically and refreshes the marker.

## Catalog JSON shape

```json
{"version": 3, "updated_at": "2026-09-29T10:00:00Z",
 "skills": [
   {"name": "my-skill", "title": "My Skill", "description": "…",
    "category": "writing", "size_kb": 4, "source_url": "https://…/SKILL.md",
    "updated_at": "2026-09-29T10:00:00Z"}
 ]}
```

Bundled entries (`is_bundled: true`) skip the fetch and restore the asset copy instead.
The file name `.catalog-meta.json` is dot-prefixed and is not treated as a skill file.
