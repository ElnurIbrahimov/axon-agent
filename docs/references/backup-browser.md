# Restore browser and automatic snapshots

Backups used to be all-or-nothing: restore swapped the database and files wholesale.
The additions below make them usable for smaller jobs.

## Daily safe backup (survives uninstall)

Import/Export -> **Daily safe backup** (off until set up). Pick a folder on the phone once
(Storage Access Framework tree grant) and set a passphrase (8+ characters, typed twice).
Once a day, while the phone is charging and the battery is not low, the app writes
`axon_safe_<yyyyMMdd_HHmmss>.zip` there (copies named `rikkahub_safe_` from before the rename
still rotate and restore): database, files and credentials (provider API keys, Telegram and
video settings, SSH passwords and keys, Settings › Keys, the email account and skill secrets),
the whole archive encrypted with the passphrase
(`BackupCipher`). The run asks to go foreground; a run the phone stops records "Stopped by the
phone before it finished; it runs again tonight."

Retention follows `safeBackupsToDelete`: the newest 3 (the `safeBackupKeep` setting) are kept,
plus the newest backup of each of the last 4 weeks (`SAFE_BACKUP_KEEP_WEEKS`) and of each of the
last 6 months (`SAFE_BACKUP_KEEP_MONTHS`). Only this app's dated files are touched; a name whose
date cannot be read is never deleted. A backup that shrank sharply against the last good one is
still written, but the older copies are kept.

- The passphrase is sealed on the device and is never part of any backup. After a reinstall,
  restore with Import -> file -> the same passphrase; a forgotten passphrase means the
  archive (chats included) cannot be opened.
- On the same phone an encrypted archive opens with the stored passphrase: Browse and the
  restore preview try the sealed safe-backup passphrase when none is typed, and say so when it
  does not open the file.
- Because the same phone never asks for it, Today asks once a month (while the daily backup is
  on) to type the passphrase into the same test as "Test my passphrase", as its own item near
  the top, after "Waiting on you" (`safeBackupPassphraseCheckDue`, 30 days). The time of the last
  right answer, or of setting a passphrase, is kept beside the sealed one
  (`safe_backup_pass.enc.checked`, a plain time). A right answer hides it for 30 days; a wrong
  one says so and opens the Backup page, where a new passphrase can be set; a stored passphrase
  that cannot be opened right now counts as neither. No notification.
- Setting a passphrase while the daily backup is on queues one ordinary run at once (not
  "Back up now", so the shrink guard still applies): copies already in the folder keep the old
  passphrase, and this way one under the new passphrase exists the same day.
- Codex/Gemini/Grok sign-ins are device-bound and need signing in again. Skill secrets come
  back with a backup made with credentials and files (see `backup-secrets-portability.md`).
- The private day logs (app usage, place visits, known places, coverage) are emptied in every
  archive but the on-phone pre-restore copy; an archive that carries the keys, like the safe
  backup, keeps the places he named, with their name and coordinates only.
- A failed run, a lost folder grant or no success for 3 days posts a notification and shows
  the error on the screen; a backup switched on that never runs is noticed at launch after
  3 days.
- Code: `data/sync/SafeBackup.kt`, `service/SafeBackupWorker.kt`.

## Snapshot before every restore

Every restore (file, WebDAV, S3, snapshot) first keeps the data it is about to replace as
`pre_restore_<timestamp>.zip` (settings + database; the zip has the keys masked) next to the
automatic snapshots, so restoring an old backup can be undone.

- Beside each copy, `pre_restore_<timestamp>.keys/` holds the Keystore-sealed settings,
  Telegram, video and tool-approval stores (`AutoSnapshotRunner.SEALED_STORE_NAMES`).
  Restoring that copy installs them instead of the masked `settings.json`, so the API keys
  come back too. Each kept store must be non-empty, open with this install's key and parse;
  one that does not stays out (without the settings store, the archive's own `settings.json`
  is what the undo restores). They open only on this install.
- Unlike every other archive, this on-phone copy keeps the day logs (usage, visits, places).
- Every copy younger than 7 days is kept, plus the newest 3 (`AutoSnapshotPolicy.PRE_RESTORE_KEEP_DAYS`,
  `PRE_RESTORE_KEEP`); a copy's `.keys` folder goes only with its zip.
- When no copy of the current data could be kept (the chats-and-settings fallback still
  counts), the restore stops: the Backup page asks "Restore without a safety copy?" and runs
  it again only on his yes; a WebDAV or S3 restore just shows the reason.
- Files a restore replaces are not deleted at once: they move to `replaced-<time>/originals`
  and the first launch after 7 days drops them. The Backup page lists each replaced database
  under "Replaced by a restore"; tapping one opens it in the browser to merge chats back.
- The safety copy is taken with the database still open to writes (with files it can take
  minutes). From the publish on, the live database takes no more writes (`DatabaseWriteGate`
  holds its writer) and the app restarts by itself a few seconds later; what was written between
  the copy and the publish stays in the replaced database, listed above.

## Browse a backup

Import/Export -> **Browse backup contents** opens a screen that lists what an archive
holds - created date, included sections, assistants and chats (with message counts,
updated-at, search) - and merges only the selected items:

- It reads safe backups too: an encrypted archive is decrypted to a `temp_browse_` copy in
  the cache first (with the typed passphrase, or the stored one), which the browser deletes
  on exit.
- **Chats**: the archive database is staged to the cache, normalized (integrity-checked,
  WAL checkpointed) and reconciled so archive exported from upstream RikkaHub opens too.
  Message nodes are decoded and inserted through `ConversationRepository`, so the search
  index is maintained. Ids that already exist are **skipped, never overwritten**;
  rows already in the app are marked and not selectable. Per-chat failures are counted
  and reported, not fatal. A merged chat keeps every version of its messages (the stashed
  ones too), its starred messages, compaction, artifacts, research reports, video tasks, a
  room's task board and claims, and the files its messages name (`upload/`, `images/`,
  `videos/`, `tool_outputs/`).
- **Where a merged chat lands**: where the sidebar shows it. Its folder comes along when its
  assistant is here (one that exists keeps its name), else the chat lands unfiled; a missing
  assistant or room member is replaced as for a chat from "Recently deleted"
  (`rehomeRestoredChat`), and a chat that changes assistants drops the old one's context blocks.
  A chat locked in the archive is locked before its row is written. An archive folder table that
  cannot be read costs the folder, not the chat; app settings that cannot be read stop the merge.
  Chats that earlier versions merged into folders that do not exist are taken out of them at the
  next start (`ConversationDAO.unfileFromMissingFolders`).
- **Assistants**: decoded from the archive `settings.json` and appended when their id
  is not present. Nothing existing is touched. They go in before the chats, so a chat stays with
  an assistant merged along with it.
- **Leaving mid-merge**: a merge that has started finishes even when he leaves the page. The
  `temp_browse_` copy is deleted when the merge ends, and until then the page says a merge is
  still finishing. Merges run one at a time, so a page opened during an earlier merge waits for it.
- **Off-phone copies**: each daily safe backup also goes to WebDAV/S3 when set up
  (`axon_safe_*.zip`, not listed in the app; download it by hand) and to his own Telegram chat
  (`axon_core_*.zip`, a smaller copy, when the full file is over 50 MB). These restore through
  Restore from a file plus the passphrase; that picker also accepts `application/octet-stream`.

New exports carry `manifest.json` with a conversation index so the list appears without
extracting the database; older archives simply have no manifest and the browser reads
the staged database instead.

## Merge chats from it (a damaged database)

When SQLite reports real damage, the database is moved aside (not deleted) and the app starts
on an empty one; a damaged search index alone is repaired in place instead. The "database was
damaged" notice has a third button, **Merge chats from it**: the set-aside copy (and its WAL)
is zipped into a `temp_browse_salvage_<time>.zip` in the cache and opened in the browser as a
trusted copy. That copy skips the integrity gate and the reconcile (both would refuse or
delete it), drops its search index, and is read as far as it reads. It brings back chats only;
memories and everything else need a full restore. The notice stays until a merge from that
copy brought chats back with none failed (`CorruptDatabaseQuarantine.mergeEndsNotice`), or he
taps Got it or Open backup.

## Recently deleted chats

A chat he deletes, and the chats of an assistant he deletes, wait 30 days in "Recently
deleted" (`chat_bin` and `chat_bin_node`, schema v64) instead of being gone after the undo.
The header and every message version are copied in the delete's own transaction; the files
and a room's board stay. The drawer shows "Recently deleted (n)" while a chat waits there;
Restore puts every row back (beside a live chat under fresh ids if one holds its id again,
under the current assistant if its own was deleted), Delete forever asks first. Entries older
than 30 days (`ChatBinStore.KEEP_MS`) go for good with the files only they used, at each
launch and in the daily maintenance run. A delete that does not come from him (no bin note)
and an incognito chat are gone at once, as before. A binned chat's files still count as in
use.

## Files → Clean

Settings -> Files -> Clean removes the uploads older than the chosen range (or all of them)
that nothing uses: a file a chat (live or in Recently deleted), a chat wallpaper, an unsent
draft or the settings (assistant avatars and backgrounds, teammate photos, his avatar) names
is kept, and so is any file changed in the last 10 minutes (`CLEAN_SKIPS_FRESH_MS`: a fresh
attachment or tool output may not be in a saved message yet). The rest go to the chat trash
(`files/chat-trash`, 10 minutes, `FilesManager.CHAT_TRASH_RETENTION_MS`) and leave the list at
once; the toast says how many were removed and kept, stays a little under those 10 minutes
(`CLEAN_UNDO_TOAST_MS`, so it ends before the purge; a swipe dismisses it), and its Undo puts the
files and their rows back, even after he left the page (a tap that finds nothing left says
"Nothing left to restore"). Code:
`FilesManager.cleanUnused`, `ConversationRepository.referencedFileNames`.

## Automatic local snapshots

Import/Export -> **Automatic local snapshots** (off by default). When enabled, startups
write a quick snapshot - settings + database, never files or credentials - under
`noBackupFilesDir/backups/auto/auto_<timestamp>.zip` once the interval (default 7 days) has
elapsed since the last successful one, then prunes snapshots beyond the newest 3.

- The last-run timestamp only advances **on success**, so failures retry next start.
- The backup-reminder timestamp is untouched: a silent snapshot must not silence the
  explicit reminder.
- Snapshots are ordinary archives - the browser above (or a full restore) reads them.

## Where things live

- Manifest: `data/sync/BackupManifest.kt` (written by `BackupManager.createBackup`).
- Browser: `data/sync/BackupBrowser.kt` + `ui/pages/backup/browser/`.
- Policy + runner: `data/sync/AutoSnapshotPolicy.kt`, `AutoSnapshotRunner.kt`
  (called from `AxonApp` next to the metadata refresh).
- Settings: `autoSnapshotEnabled` / `autoSnapshotIntervalDays` / `autoSnapshotKeep` /
  `autoSnapshotLastRunAt`.


## Workspace files (wire-up round)

Backups can also include the **Linux workspace user files** (`workspaces/<root>/files/…`)
via the **Workspace files** item in the backup-items selector (local export, WebDAV and
S3). Notes:

- The Linux **rootfs** (`workspaces/<root>/linux/`) and the temp area (`tmp/`) are never
  archived — only the user-files area that the workspace exposes as `/workspace`.
- On restore, the allowlist only accepts `workspaces/<root>/files/…` entries, so a crafted
  archive cannot touch the rootfs. Existing files are backed up for rollback, same as every
  other staged payload.
- Remote syncs carry the item only when selected: defaults stay `DATABASE + FILES`.
- Auto snapshots deliberately exclude workspace files (db + settings only).

## Schema versions, the upstream `user_version` collision, and restore compatibility

Room stamps the database file's SQLite `user_version` with the room schema version. Upstream
RikkaHub numbered *its* fork of the schema differently: an upstream 2.5.1 archive carries
`user_version = 24` (its own counter) while this fork is at **v66**
(`DATABASE_SCHEMA_VERSION`). A raw Room open would therefore treat a perfectly good upstream
archive as "older than everything" and try to run a migration chain that does not exist for
that layout.

`ImportedDatabaseReconciler.reconcileDatabaseFile` repairs the staged copy *before* Room
opens it: it adds the fork-only tables/columns (all DDL is hand-written; `ReconcilerStampedRestoreTest`
runs the reconciler on a database built from every exported schema since v27 and compares the
result with the newest export, so a new schema column fails that `:app` unit test, and with it
`tools/verify.sh` and CI's fast lane, until the reconciler adds it),
then **stamps the fork's
current `user_version` and Room identity row** onto the file. That "trust the hash" jump is
deliberate: the reconciler is the migration for imported databases, so Room must open the
file at the current version and not attempt its own chain. A copy that fails this path is
rejected before publishing; the live database is never touched until the staged payload is
complete (`PendingRestore.publish`).

So for restores the reconciler, not Room's migration chain, is what upgrades the file: every
fork backup from v25 up (every one this app has written) takes the stamp path, and Room's
chain (`AppDatabaseMigrations`, run on the phone's own database at an app update) never runs on
a restored copy. Only a file older than v25 is left unstamped for the chain. Each schema bump
therefore needs its reconciler DDL as much as its migration.

Restore-compat matrix:

| Archive origin | `user_version` in file | Result |
|---|---|---|
| This fork, v25 to current | 25 to 66 | staged, integrity-checked, reconciled: missing tables/columns created (with their backfills), version/identity stamped to 66; Room migrations do not run |
| This fork, older than v25 | < 25 | staged, integrity-checked; the reconciler adds the fork tables in their first shape and Room's migration chain upgrades the copy |
| Upstream RikkaHub 2.5.1 (and earlier 2.4.x layouts) | 24 (upstream counter) | reconciled: missing fork tables/columns created, version/identity stamped to 66 |
| This fork, **newer** app build | > 66 | rejected with `NewerBackupSchemaException`: "This backup was created by a newer version of Axon Agent …" — Room is never asked to downgrade |
| Corrupt / not a SQLite database | any | rejected by the integrity check before any schema logic |

The version probe reads the 100-byte SQLite header (`user_version` at offset 60) rather than
opening the file, so the newer-schema decision happens before Room/`AppDatabaseFactory` can
throw its raw downgrade error. If the manifest is present, the message also names the
exporting `appVersion`. Pinned by `NewerBackupSchemaTest`.
