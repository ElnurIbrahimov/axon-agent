package me.rerere.rikkahub.data.sync

import android.content.Context
import android.util.Log
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.datastore.secure.AndroidKeystoreSecretKeyProvider
import me.rerere.rikkahub.data.datastore.secure.HttpKeyLookup
import me.rerere.rikkahub.data.datastore.secure.HttpKeySaveResult
import me.rerere.rikkahub.data.datastore.secure.HttpKeyStore
import me.rerere.rikkahub.data.datastore.secure.PrefsFileCipher
import me.rerere.rikkahub.data.datastore.secure.SecretKeyProvider
import me.rerere.rikkahub.data.datastore.secure.StoreUnavailableException
import me.rerere.rikkahub.data.datastore.secure.UndecryptableStoreException
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.SkillPaths
import me.rerere.rikkahub.data.telegram.TelegramBotConfig
import me.rerere.rikkahub.data.telegram.TelegramBotPreferences
import me.rerere.rikkahub.skills.js.SkillSecretsStore
import me.rerere.rikkahub.videogen.VideoGenConfig
import me.rerere.rikkahub.videogen.VideoGenPreferences
import me.rerere.rikkahub.videogen.VideoGenProvider
import java.io.File

/**
 * Portable copies of the two credential-gated encrypted stores. The raw
 * .preferences_pb files can only be decrypted on the device whose keystore key wrote them,
 * so a cross-install restore used to silently reset Telegram + video credentials to
 * defaults while the docs claimed the credentials toggle restored them.
 *
 * With credentials included, the exporter writes plaintext-JSON snapshot entries (the
 * same trust level as secrets.json, which already carries every provider key in the
 * clear). The restore installs them under files/portable-datastore/.
 *
 * The restored snapshots used to sit on disk as PLAINTEXT until
 * the next launch applied them, so a crash loop (or a user who never completed the next
 * launch) left the Telegram token / proxy password / video API keys in the clear
 * indefinitely. The stager now seals each snapshot with [PrefsFileCipher] (AndroidKeyStore
 * AES-256-GCM) before it lands in files/, and [applyPending] unwraps it through the
 * stores' own write paths so the local key re-wraps the values, then deletes the file.
 * Legacy plaintext snapshots (staged by an older build) still apply - the envelope is
 * self-describing - and an undecryptable one is deleted instead of retried forever.
 */
internal object PortableCredentials {
    const val TELEGRAM_ENTRY = "portable-datastore/telegram_bot.json"
    const val VIDEO_ENTRY = "portable-datastore/video_gen.json"

    /**
     * Saved SSH hosts' secrets. The database column holds them sealed with this phone's
     * keystore key, so a restore on a new phone (or after a reinstall) got values nothing could
     * open and they silently became blank. The backup carries them opened (same trust level as
     * secrets.json); the next launch re-seals them with the local key.
     */
    const val SSH_ENTRY = "portable-datastore/ssh_hosts.json"

    @kotlinx.serialization.Serializable
    internal data class SshSecret(
        val name: String,
        val password: String? = null,
        val privateKey: String? = null,
        val passphrase: String? = null,
    )

    @kotlinx.serialization.Serializable
    internal data class SshSecretsSnapshot(val hosts: List<SshSecret> = emptyList())

    /** The opened secrets of [hosts]; hosts with none, or none this phone can open, are left out. */
    internal fun sshSnapshot(
        hosts: List<me.rerere.rikkahub.data.db.entity.SshHostEntity>,
        open: (String?) -> String? = { me.rerere.rikkahub.data.repository.SshSecretCodec.open(it) },
    ): SshSecretsSnapshot = SshSecretsSnapshot(
        hosts.mapNotNull { host ->
            val secret = SshSecret(host.name, open(host.password), open(host.privateKey), open(host.passphrase))
            secret.takeIf { it.password != null || it.privateKey != null || it.passphrase != null }
        },
    )

    /**
     * [host] with the snapshot's secrets sealed by [seal] in place of its own (which a restore
     * on another phone cannot open). A field the snapshot does not carry stays as it was.
     */
    internal fun withSecrets(
        host: me.rerere.rikkahub.data.db.entity.SshHostEntity,
        secret: SshSecret,
        seal: (String?) -> String? = { me.rerere.rikkahub.data.repository.SshSecretCodec.seal(it) },
    ): me.rerere.rikkahub.data.db.entity.SshHostEntity = host.copy(
        password = secret.password?.let(seal) ?: host.password,
        privateKey = secret.privateKey?.let(seal) ?: host.privateKey,
        passphrase = secret.passphrase?.let(seal) ?: host.passphrase,
    )

    /**
     * Settings › Keys. The http_keys prefs file is sealed with this phone's Keystore key and is
     * never archived, so the credentials toggle carries the keys opened (same trust level as
     * secrets.json); the next launch re-seals them through [HttpKeyStore]. Plain archives never
     * carry them, and an untrusted (WebDAV/S3) restore drops the entry.
     */
    const val HTTP_KEYS_ENTRY = "portable-datastore/http_keys.json"

    @Serializable
    internal data class HttpKeySecret(val name: String, val value: String, val hosts: List<String> = emptyList()) {
        override fun toString(): String = "HttpKeySecret(name=$name, hosts=$hosts)"
    }

    @Serializable
    internal data class HttpKeysSnapshot(val keys: List<HttpKeySecret> = emptyList())

    /** Every key [store] can open, with its hosts; one this phone cannot open is left out. */
    internal fun httpKeysSnapshot(store: HttpKeyLookup): HttpKeysSnapshot = HttpKeysSnapshot(
        store.list().mapNotNull { info -> store.get(info.name)?.let { HttpKeySecret(it.name, it.value, it.hosts) } },
    )

    /**
     * Re-saves [snapshot] through [save] (the store seals each value under the local key).
     * False when the Keystore refused any of them: the snapshot is kept for the next launch.
     */
    internal fun applyHttpKeys(
        snapshot: HttpKeysSnapshot,
        save: (name: String, value: String, hosts: List<String>) -> HttpKeySaveResult,
    ): Boolean = snapshot.keys
        .map { save(it.name, it.value, it.hosts) }
        .none { it == HttpKeySaveResult.STORE_UNAVAILABLE }

    /**
     * Settings › Email. The email_account prefs file is sealed with this phone's Keystore key and is
     * never archived, so the credentials toggle carries the account opened (same trust level as
     * secrets.json); the next launch re-seals it through [me.rerere.rikkahub.data.email.EmailAccountStore]. Plain archives never
     * carry it, and an untrusted (WebDAV/S3) restore drops the entry.
     */
    const val EMAIL_ENTRY = "portable-datastore/email_account.json"

    @Serializable
    internal data class EmailAccountSecret(
        val host: String,
        val port: Int,
        val security: String,
        val user: String,
        val password: String,
    ) {
        override fun toString(): String = "EmailAccountSecret(host=$host, port=$port, security=$security, user=$user)"
    }

    /** The account [store] can open, password included; null with none (or one this phone can't open). */
    internal fun emailSnapshot(store: me.rerere.rikkahub.data.email.EmailAccountLookup): EmailAccountSecret? =
        store.account()?.let { EmailAccountSecret(it.host, it.port, it.security.name, it.user, it.password) }

    /**
     * Re-saves [snapshot] through [save] (the store seals the password under the local key). False
     * when the Keystore refused: the snapshot is kept for the next launch. One naming no encryption
     * this build knows is dropped (true): it could never be saved.
     */
    internal fun applyEmail(
        snapshot: EmailAccountSecret,
        save: (host: String, port: Int, security: me.rerere.rikkahub.data.email.EmailSecurity, user: String, password: String) -> me.rerere.rikkahub.data.email.EmailSaveResult,
    ): Boolean {
        val security = me.rerere.rikkahub.data.email.EmailAccountStore.securityOf(snapshot.security) ?: return true
        return save(snapshot.host, snapshot.port, security, snapshot.user, snapshot.password) != me.rerere.rikkahub.data.email.EmailSaveResult.STORE_UNAVAILABLE
    }

    /**
     * Skill secrets: the API keys typed on a skill's page. The skill_secrets prefs file is sealed
     * with this phone's Keystore key and is never archived, so the credentials toggle carries them
     * opened (same trust level as secrets.json); the next launch re-seals them through
     * [SkillSecretsStore]. Plain archives never carry them, and an untrusted (WebDAV/S3) restore
     * drops the entry.
     */
    const val SKILL_SECRETS_ENTRY = "portable-datastore/skill_secrets.json"

    @Serializable
    internal data class SkillSecret(val skill: String, val name: String, val value: String) {
        override fun toString(): String = "SkillSecret(skill=$skill, name=$name)"
    }

    @Serializable
    internal data class SkillSecretsSnapshot(val secrets: List<SkillSecret> = emptyList())

    /** Every secret [store] can open; one this phone cannot open is left out, with a log line. */
    internal fun skillSecretsSnapshot(store: SkillSecretsStore): SkillSecretsSnapshot {
        val pairs = store.list()
        val opened = pairs.mapNotNull { (skill, name) -> store.get(skill, name)?.let { SkillSecret(skill, name, it) } }
        if (opened.size < pairs.size) {
            Log.w(TAG, "${pairs.size - opened.size} skill secret(s) could not be opened and are not in this backup")
        }
        return SkillSecretsSnapshot(opened)
    }

    /**
     * What [applySkillSecrets] did. [refused]: the Keystore would not seal at least one secret, so
     * the snapshot is kept for the next launch. [missingSkill]: "skill/secret" names (never
     * values) left out because that skill is not installed.
     */
    internal data class SkillSecretsApplied(val refused: Boolean, val missingSkill: List<String>)

    /**
     * Re-saves [snapshot] through [store], which seals each value under the local key. A secret
     * the store can already open is left as it is: on the same phone that is the newer key, and
     * after a reinstall nothing opens, so everything comes back. A secret whose skill folder is
     * missing ([skillInstalled] false) is left out: a later install of a skill with that name
     * would otherwise inherit it.
     */
    internal fun applySkillSecrets(
        snapshot: SkillSecretsSnapshot,
        store: SkillSecretsStore,
        skillInstalled: (String) -> Boolean,
    ): SkillSecretsApplied {
        var refused = false
        val missing = mutableListOf<String>()
        for (secret in snapshot.secrets) {
            when {
                store.get(secret.skill, secret.name) != null -> Unit
                !skillInstalled(secret.skill) -> missing += "${secret.skill}/${secret.name}"
                !store.set(secret.skill, secret.name, secret.value) -> refused = true
            }
        }
        return SkillSecretsApplied(refused, missing)
    }

    const val DIRECTORY = "portable-datastore"

    private const val TAG = "PortableCredentials"

    /**
     * Seal snapshot bytes for at-rest storage on the restore path. Exposed (with an
     * injectable [SecretKeyProvider]) so the envelope contract is unit-testable without
     * AndroidKeyStore.
     */
    internal fun sealSnapshot(
        plain: ByteArray,
        keyProvider: SecretKeyProvider = AndroidKeystoreSecretKeyProvider,
    ): ByteArray = PrefsFileCipher.wrap(plain, keyProvider)

    /** Inverse of [sealSnapshot]; legacy plaintext bytes pass through unchanged. */
    internal fun unsealSnapshot(
        bytes: ByteArray,
        keyProvider: SecretKeyProvider = AndroidKeystoreSecretKeyProvider,
    ): ByteArray = PrefsFileCipher.unwrap(bytes, keyProvider)

    @Serializable
    internal data class TelegramSnapshot(
        val token: String = "",
        val enabled: Boolean = false,
        val defaultChatId: Long? = null,
        val whitelist: List<Long> = emptyList(),
        val assistantId: String? = null,
        val customCommands: List<List<String>> = emptyList(),
        val streamScreenshots: Boolean = false,
        val proxyEnabled: Boolean = false,
        val proxyType: String = "SOCKS5",
        val proxyHost: String = "",
        val proxyPort: Int = 0,
        val proxyUsername: String = "",
        val proxyPassword: String = "",
    )

    @Serializable
    internal data class VideoGenSnapshot(
        val provider: String = "minimax",
        val apiKeys: Map<String, String> = emptyMap(),
        val models: Map<String, String> = emptyMap(),
        /** Image and music service entries from the same store (image_*, music_*). */
        val media: Map<String, String> = emptyMap(),
    )

    internal fun telegramSnapshot(config: TelegramBotConfig): TelegramSnapshot = TelegramSnapshot(
        token = config.token,
        enabled = config.enabled,
        defaultChatId = config.defaultChatId,
        whitelist = config.whitelist.toList().sorted(),
        assistantId = config.assistantId,
        customCommands = config.customCommands.map { listOf(it.first, it.second) },
        streamScreenshots = config.streamScreenshots,
        proxyEnabled = config.proxyEnabled,
        proxyType = config.proxyType,
        proxyHost = config.proxyHost,
        proxyPort = config.proxyPort,
        proxyUsername = config.proxyUsername,
        proxyPassword = config.proxyPassword,
    )

    /** Merges a portable snapshot over [config]; field-by-field, null-safe. Pure - unit-tested. */
    internal fun mergeTelegram(
        config: TelegramBotConfig,
        snapshot: TelegramSnapshot,
    ): TelegramBotConfig = config.copy(
        token = snapshot.token,
        enabled = snapshot.enabled,
        defaultChatId = snapshot.defaultChatId,
        whitelist = snapshot.whitelist.toSet(),
        assistantId = snapshot.assistantId,
        customCommands = snapshot.customCommands.mapNotNull { pair ->
            if (pair.size == 2) pair[0] to pair[1] else null
        },
        streamScreenshots = snapshot.streamScreenshots,
        proxyEnabled = snapshot.proxyEnabled,
        proxyType = snapshot.proxyType,
        proxyHost = snapshot.proxyHost,
        proxyPort = snapshot.proxyPort,
        proxyUsername = snapshot.proxyUsername,
        proxyPassword = snapshot.proxyPassword,
    )

    internal fun videoGenSnapshot(config: VideoGenConfig): VideoGenSnapshot = VideoGenSnapshot(
        provider = config.provider.storageKey,
        apiKeys = config.apiKeys.mapKeys { it.key.storageKey }.filterValues { it.isNotBlank() },
        models = config.models.mapKeys { it.key.storageKey }.filterValues { it.isNotBlank() },
    )

    /** Applies a snapshot through the store's own setters (re-wrapped under the local key). */
    internal suspend fun applyVideoGen(prefs: VideoGenPreferences, snapshot: VideoGenSnapshot) {
        VideoGenProvider.entries.firstOrNull { it.storageKey == snapshot.provider }
            ?.let { prefs.setProvider(it) }
        VideoGenProvider.entries.forEach { provider ->
            snapshot.apiKeys[provider.storageKey]?.takeIf { it.isNotBlank() }
                ?.let { prefs.setApiKey(provider, it) }
            snapshot.models[provider.storageKey]?.takeIf { it.isNotBlank() }
                ?.let { prefs.setModel(provider, it) }
        }
        prefs.applyMediaEntries(snapshot.media)
    }

    /**
     * Applies any snapshots left under filesDir/portable-datastore by the restore installer,
     * then deletes them after each successful write. Idempotent; a failure keeps the file so
     * the next launch retries. Returns the number of stores applied.
     *
     * Reads the sealed envelope (with a legacy-plaintext
     * fallback); a snapshot that cannot be decrypted (lost keystore key) is deleted with a
     * log line instead of being retried on every launch forever.
     */
    internal suspend fun applyPending(
        context: Context,
        telegram: TelegramBotPreferences,
        videoGen: VideoGenPreferences,
        json: Json,
        sshHosts: me.rerere.rikkahub.data.db.dao.SshHostDao? = null,
        httpKeys: HttpKeyStore? = null,
        emailAccounts: me.rerere.rikkahub.data.email.EmailAccountStore? = null,
        skillSecrets: SkillSecretsStore? = null,
    ): Int {
        val dir = File(context.filesDir, DIRECTORY)
        if (!dir.isDirectory) return 0
        var applied = 0
        File(dir, "telegram_bot.json").takeIf { it.isFile }?.let { file ->
            val snapshot = decodeSnapshot(file) {
                json.decodeFromString(TelegramSnapshot.serializer(), it.decodeToString())
            } ?: return@let
            telegram.update { current -> mergeTelegram(current, snapshot) }
            file.delete()
            applied++
        }
        File(dir, "video_gen.json").takeIf { it.isFile }?.let { file ->
            val snapshot = decodeSnapshot(file) {
                json.decodeFromString(VideoGenSnapshot.serializer(), it.decodeToString())
            } ?: return@let
            applyVideoGen(videoGen, snapshot)
            file.delete()
            applied++
        }
        if (sshHosts != null) File(dir, "ssh_hosts.json").takeIf { it.isFile }?.let { file ->
            val snapshot = decodeSnapshot(file) {
                json.decodeFromString(SshSecretsSnapshot.serializer(), it.decodeToString())
            } ?: return@let
            for (secret in snapshot.hosts) {
                val host = sshHosts.getByName(secret.name) ?: continue
                sshHosts.upsert(withSecrets(host, secret))
            }
            file.delete()
            applied++
        }
        if (httpKeys != null) File(dir, "http_keys.json").takeIf { it.isFile }?.let { file ->
            val snapshot = decodeSnapshot(file) {
                json.decodeFromString(HttpKeysSnapshot.serializer(), it.decodeToString())
            } ?: return@let
            if (applyHttpKeys(snapshot) { name, value, hosts -> httpKeys.save(name, value, hosts) }) {
                file.delete()
                applied++
            } else {
                runCatching { Log.w(TAG, "Keys snapshot not applied: the keystore refused; will retry") }
            }
        }
        if (emailAccounts != null) File(dir, "email_account.json").takeIf { it.isFile }?.let { file ->
            val snapshot = decodeSnapshot(file) {
                json.decodeFromString(EmailAccountSecret.serializer(), it.decodeToString())
            } ?: return@let
            if (applyEmail(snapshot) { host, port, security, user, password -> emailAccounts.save(host, port, security, user, password) }) {
                file.delete()
                applied++
            } else {
                Log.w(TAG, "Email snapshot not applied: the keystore refused; will retry")
            }
        }
        // Last: the skill folders the restore installed are checked here, and a folder that
        // cannot be read must not keep the snapshots above from applying.
        if (skillSecrets != null) File(dir, "skill_secrets.json").takeIf { it.isFile }?.let { file ->
            val snapshot = decodeSnapshot(file) {
                json.decodeFromString(SkillSecretsSnapshot.serializer(), it.decodeToString())
            } ?: return@let
            val skillsRoot = File(context.filesDir, FileFolders.SKILLS)
            val result = applySkillSecrets(snapshot, skillSecrets) { skill ->
                SkillPaths.resolveSkillDir(skillsRoot, skill)?.isDirectory == true
            }
            if (result.refused) {
                Log.w(TAG, "Skill secrets snapshot not applied: the keystore refused; will retry")
            } else {
                if (result.missingSkill.isNotEmpty()) {
                    Log.w(TAG, "Skill secrets left out, their skill is not installed: ${result.missingSkill}")
                }
                file.delete()
                applied++
            }
        }
        runCatching { dir.delete() }
        return applied
    }

    /**
     * Unseal + decode one snapshot file. Returns null (and deletes the file) when the
     * envelope cannot be decrypted - a lost keystore key means it can never apply.
     */
    internal fun <T> decodeSnapshot(file: File, decode: (ByteArray) -> T): T? = try {
        decode(unsealSnapshot(file.readBytes()))
    } catch (e: UndecryptableStoreException) {
        runCatching { Log.w(TAG, "Portable credential snapshot ${file.name} is undecryptable; dropping it", e) }
        file.delete()
        null
    } catch (e: StoreUnavailableException) {
        // The keystore may answer next time: keep the file, and let the other snapshot apply.
        runCatching { Log.w(TAG, "Portable credential snapshot ${file.name} unreadable for now; will retry", e) }
        null
    } catch (e: IllegalArgumentException) {
        // A decoding failure (kotlinx SerializationException) can never succeed later.
        runCatching { Log.w(TAG, "Portable credential snapshot ${file.name} cannot be decoded; dropping it", e) }
        file.delete()
        null
    }
}
