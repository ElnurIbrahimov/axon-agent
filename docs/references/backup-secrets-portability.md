# Backup secrets portability (dig 07 F-08)

What survives a restore, by credential kind:

| Secret | In the archive | Portable across devices? |
|---|---|---|
| Provider API keys | `settings.json` / `secrets.json` (credentials toggle) | Yes - plain text in settings (user-visible field by design). |
| Telegram bot token + chat ids | `portable-datastore/telegram_bot.json` | Yes - re-applied through the store's write path on next launch. |
| Video-gen preferences | `portable-datastore/video_gen.json` | Yes - same mechanism. |
| OAuth accounts (Codex / Grok / Gemini) | NOT archived (their repositories keep their own storage) | No - sign in again per device. |
| SSH host passwords / private keys / passphrases | The `ssh_hosts` table keeps them **sealed with a device-bound AndroidKeyStore key**; with the credentials toggle the archive also carries `portable-datastore/ssh_hosts.json` (opened values) | Yes, from a backup made with credentials - re-sealed with the local key on next launch (`PortableCredentials.withSecrets`). Without credentials: no, the host survives and its credential is gone. |
| API keys from Settings › Keys (web_fetch `{{key:NAME}}`) | The `http_keys` prefs file (sealed with the device-bound `axon_http_keys_v1` key) is never archived; with the credentials toggle the archive carries `portable-datastore/http_keys.json` (opened values and their hosts) | Yes, from a backup made with credentials - re-sealed through `HttpKeyStore` on next launch (kept for a retry if the Keystore refuses). Without credentials: no. A WebDAV/S3 (untrusted) restore drops the entry. |
| The email account from Settings › Email (IMAP app password) | The `email_account` prefs file (the password sealed with the device-bound `axon_email_v1` key, bound to host, port, security and user) is never archived; with the credentials toggle the archive carries `portable-datastore/email_account.json` (host, port, security, user and the opened password) | Yes, from a backup made with credentials - re-sealed through `EmailAccountStore` on next launch (kept for a retry if the Keystore refuses; one naming an encryption this build does not know is dropped). Without credentials: no. A WebDAV/S3 (untrusted) restore drops the entry. |

The database copy alone still never yields usable SSH credentials (the column stays
keystore-sealed). Only the credentials-toggle snapshot carries them, at the same trust level
as `secrets.json` - and the daily safe backup encrypts the whole archive with the owner's
passphrase.
