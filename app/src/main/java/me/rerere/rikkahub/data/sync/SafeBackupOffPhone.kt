package me.rerere.rikkahub.data.sync

import android.content.Context
import android.net.ConnectivityManager
import android.text.format.Formatter
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.sync.webdav.WebDavSync
import me.rerere.rikkahub.data.telegram.TelegramBotClient
import me.rerere.rikkahub.data.telegram.TelegramBotConfig
import me.rerere.rikkahub.data.telegram.TelegramBotPreferences
import me.rerere.rikkahub.service.TelegramBotService
import java.io.File
import java.io.IOException
import java.text.DateFormat
import java.util.Date

private const val TAG = "SafeBackupOffPhone"

/**
 * The files/ folders of the smaller copy sent to Telegram when the daily backup is over its
 * 50 MB limit: skills, the agent's own notes and the journal. Uploads, pictures, videos, tool
 * outputs, fonts and workspaces stay out; the database, settings and keys always ride along.
 */
internal val SAFE_BACKUP_CORE_FOLDERS = listOf(FileFolders.SKILLS, FileFolders.AGENT_HOME, FileFolders.JOURNAL)

/** The name the smaller Telegram copy goes under: never a safe backup name, so no folder rotates it. */
internal fun safeBackupCoreName(name: String): String = "axon_core_" + (safeBackupStamp(name) ?: "copy") + ".zip"

/**
 * His own Telegram chat with the bot, the only chat a backup is ever sent to: the bot must be
 * on with a token, and the chat is the default chat he set. A whitelisted person who is not the
 * default chat (even the only one: it may be a friend) or a group never gets it.
 */
internal fun safeBackupTelegramChat(config: TelegramBotConfig): Long? =
    config.takeIf { it.isUsable }?.defaultChatId?.takeIf { it > 0 }

/**
 * Whether Today says no copy has left the phone: the daily backup is on and none has for
 * [SAFE_BACKUP_STALE_MS], counted from the last copy that did ([lastSentAt]) or, while none
 * ever has, from the first try ([firstTriedAt]). Before the first try it says nothing.
 */
internal fun safeBackupOffPhoneStale(enabled: Boolean, lastSentAt: Long, firstTriedAt: Long, now: Long): Boolean {
    if (!enabled) return false
    val since = if (lastSentAt > 0L) lastSentAt else firstTriedAt
    return since > 0L && now - since >= SAFE_BACKUP_STALE_MS
}

/** A server folder safe backups are copied to (WebDAV, S3): what it lists with sizes, upload, delete. */
internal interface RemoteSafeBackupFolder {
    suspend fun sizes(): Map<String, Long>
    suspend fun upload(name: String, file: File)
    suspend fun delete(name: String)
}

/**
 * Uploads [file] as [name], then checks the server lists it at its full size, as the phone
 * folder is checked. A copy it holds cut short is removed and the upload fails; only after a
 * full-size copy is seen are the older safe backups there rotated ([safeBackupsToDelete]), and
 * not at all when [rotate] is false (a shrunk run keeps every older copy). A delete that fails is
 * logged and the rest go on.
 */
internal suspend fun copySafeBackupTo(folder: RemoteSafeBackupFolder, file: File, name: String, keep: Int, rotate: Boolean) {
    try {
        folder.upload(name, file)
    } catch (e: Throwable) {
        // Some servers keep what arrived of a broken upload; a cut-short copy must never be
        // counted as a backup there. Removed even when the run is being stopped.
        withContext(NonCancellable) {
            try {
                folder.delete(name)
            } catch (d: Exception) {
                Log.w(TAG, "could not remove the broken upload $name from the server", d)
            }
        }
        throw e
    }
    val listed = folder.sizes()
    val stored = listed[name]
    if (stored != file.length()) {
        try {
            folder.delete(name)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "could not remove the incomplete $name from the server", e)
        }
        throw IOException("the copy on the server is incomplete (${stored ?: 0} of ${file.length()} bytes)")
    }
    if (!rotate) return
    safeBackupsToDelete(listed.keys.toList(), keep).filter { it != name }.forEach { stale ->
        try {
            folder.delete(stale)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "could not delete the old safe backup $stale from the server", e)
        }
    }
}

/** Where a copy went. [TELEGRAM_CORE] is the smaller copy, without pictures, videos and files. */
internal enum class OffPhonePlace { WEBDAV, S3, TELEGRAM, TELEGRAM_CORE }

/** Why a copy, or one of its places, did not get it. */
internal sealed interface OffPhoneProblem {
    data class Failed(val place: OffPhonePlace, val message: String) : OffPhoneProblem

    /** Even the smaller copy is over Telegram's limit; it was not sent. */
    data class TooBigForTelegram(val bytes: Long) : OffPhoneProblem

    /** The file is not one the backup cipher wrote, so it never leaves the phone. */
    data object NotEncrypted : OffPhoneProblem

    /** The nightly run is on a network with data limits; "Back up now" sends anyway. */
    data object WaitingForWifi : OffPhoneProblem

    /** No Telegram chat of his, no WebDAV and no S3 is set up. */
    data object Nowhere : OffPhoneProblem
}

internal data class OffPhoneOutcome(
    val sent: List<OffPhonePlace> = emptyList(),
    val problems: List<OffPhoneProblem> = emptyList(),
)

/**
 * The places a copy goes, each null when not set up. [telegram] sends a file to his own chat;
 * its flag says whether it is the smaller copy.
 */
internal class OffPhonePlaces(
    val webDav: (suspend (File) -> Unit)? = null,
    val s3: (suspend (File) -> Unit)? = null,
    val telegram: (suspend (file: File, core: Boolean) -> Unit)? = null,
)

/**
 * Sends the encrypted daily backup [file] as it is: to WebDAV and S3 first, then to his Telegram
 * chat. Over [telegramLimitBytes] Telegram gets the smaller copy [buildCoreCopy] makes (deleted
 * once sent), or nothing when even that is over the limit. A file the backup cipher does not
 * recognise as its own never leaves. One place failing never stops the others. [mayLeave] is
 * false for the nightly run on a network with data limits.
 */
internal suspend fun sendSafeBackupOffPhone(
    file: File,
    places: OffPhonePlaces,
    mayLeave: Boolean,
    telegramLimitBytes: Long,
    buildCoreCopy: suspend () -> File,
): OffPhoneOutcome {
    if (!BackupCipher.isEncrypted(file)) {
        Log.w(TAG, "refused to send ${file.name}: it is not an encrypted backup")
        return OffPhoneOutcome(problems = listOf(OffPhoneProblem.NotEncrypted))
    }
    if (places.webDav == null && places.s3 == null && places.telegram == null) {
        return OffPhoneOutcome(problems = listOf(OffPhoneProblem.Nowhere))
    }
    if (!mayLeave) return OffPhoneOutcome(problems = listOf(OffPhoneProblem.WaitingForWifi))
    val sent = mutableListOf<OffPhonePlace>()
    val problems = mutableListOf<OffPhoneProblem>()
    suspend fun attempt(place: OffPhonePlace, block: suspend () -> Unit) {
        try {
            block()
            sent.add(place)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "$place did not take the safe backup", e)
            problems.add(OffPhoneProblem.Failed(place, problemText(e)))
        }
    }
    val webDav = places.webDav
    if (webDav != null) attempt(OffPhonePlace.WEBDAV) { webDav(file) }
    val s3 = places.s3
    if (s3 != null) attempt(OffPhonePlace.S3) { s3(file) }
    val telegram = places.telegram
    if (telegram != null && file.length() <= telegramLimitBytes) {
        attempt(OffPhonePlace.TELEGRAM) { telegram(file, false) }
    } else if (telegram != null) {
        // Built last, after the servers, so its time and space are spent only for Telegram.
        var core: File? = null
        try {
            val built = buildCoreCopy().also { core = it }
            if (!BackupCipher.isEncrypted(built)) {
                Log.w(TAG, "refused to send the smaller copy: it is not an encrypted backup")
                problems.add(OffPhoneProblem.NotEncrypted)
            } else if (built.length() > telegramLimitBytes) {
                problems.add(OffPhoneProblem.TooBigForTelegram(built.length()))
            } else {
                attempt(OffPhonePlace.TELEGRAM_CORE) { telegram(built, true) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "the smaller copy for Telegram could not be made", e)
            problems.add(OffPhoneProblem.Failed(OffPhonePlace.TELEGRAM_CORE, problemText(e)))
        } finally {
            core?.delete()
        }
    }
    return OffPhoneOutcome(sent, problems)
}

private fun problemText(e: Exception): String = (e.message ?: e::class.simpleName.orEmpty()).take(MAX_PROBLEM_CHARS)

private const val MAX_PROBLEM_CHARS = 200

/**
 * The copy of the daily safe backup that leaves the phone: the same encrypted, checked file, to
 * WebDAV and S3 when set up and to his own Telegram chat. The outcome lands in
 * [Settings.safeBackupOffPhoneAt] / [Settings.safeBackupOffPhoneNote]; the next run retries.
 * Restoring is the same Import -> file -> passphrase path as the phone copy.
 */
class SafeBackupOffPhone(
    private val context: Context,
    private val settingsStore: SettingsStore,
    private val backupManager: BackupManager,
    private val webDavSync: WebDavSync,
    private val s3Sync: S3Sync,
    private val telegramPreferences: TelegramBotPreferences,
    private val telegramClient: TelegramBotClient,
) {
    /**
     * Sends [encrypted] (the backup just written as [name]) and records what happened.
     * [passphrase] locks the smaller Telegram copy; [rotate] is false after a shrunk run;
     * [anyNetwork] is "Back up now", which does not wait for Wi-Fi.
     */
    internal suspend fun send(
        encrypted: File,
        name: String,
        passphrase: CharArray?,
        settings: Settings,
        rotate: Boolean,
        anyNetwork: Boolean,
    ) {
        val keep = settings.safeBackupKeep
        val webDav = settings.webDavConfig
        val s3 = settings.s3Config
        val telegramChat = try {
            safeBackupTelegramChat(telegramPreferences.current())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "the Telegram settings could not be read; no copy goes to Telegram", e)
            null
        }
        val toWebDav: suspend (File) -> Unit = { file -> webDavSync.uploadSafeBackup(webDav, file, name, keep, rotate) }
        val toS3: suspend (File) -> Unit = { file -> s3Sync.uploadSafeBackup(s3, file, name, keep, rotate) }
        val toTelegram: suspend (File, Boolean) -> Unit = { file, core ->
            telegramClient.sendDocument(
                chatId = telegramChat ?: error("no Telegram chat"),
                file = file,
                caption = telegramCaption(core),
                fileName = if (core) safeBackupCoreName(name) else name,
                silent = true,
                longUpload = true,
            )
        }
        val places = OffPhonePlaces(
            webDav = toWebDav.takeIf { webDav.url.isNotBlank() },
            s3 = toS3.takeIf { s3.endpoint.isNotBlank() && s3.bucket.isNotBlank() },
            telegram = toTelegram.takeIf { telegramChat != null },
        )
        // A copy is owed from the first try on, so a send the phone cuts off every night still
        // shows on Today after three days.
        settingsStore.update {
            if (it.safeBackupOffPhoneSince > 0L) it else it.copy(safeBackupOffPhoneSince = System.currentTimeMillis())
        }
        val outcome = try {
            sendSafeBackupOffPhone(
                file = encrypted,
                places = places,
                mayLeave = anyNetwork || !onMeteredNetwork(),
                telegramLimitBytes = TelegramBotService.MAX_TELEGRAM_DOCUMENT_BYTES,
                buildCoreCopy = { buildCoreCopy(passphrase) },
            )
        } catch (e: CancellationException) {
            // Stopped by the system mid-send: recorded even though the run is being cancelled.
            withContext(NonCancellable) {
                try {
                    settingsStore.update { it.copy(safeBackupOffPhoneNote = context.getString(R.string.offphone_stopped)) }
                } catch (w: Exception) {
                    Log.w(TAG, "could not record the stopped copy off the phone", w)
                }
            }
            throw e
        }
        Log.i(TAG, "off the phone: sent to ${outcome.sent}, problems ${outcome.problems.size}")
        val now = System.currentTimeMillis()
        val note = note(outcome)
        settingsStore.update {
            it.copy(
                safeBackupOffPhoneAt = if (outcome.sent.isNotEmpty()) now else it.safeBackupOffPhoneAt,
                safeBackupOffPhoneNote = note,
                safeBackupOffPhoneSince = if (it.safeBackupOffPhoneSince > 0L) it.safeBackupOffPhoneSince else now,
            )
        }
    }

    /** No active network counts as limited: nothing leaves at night until Wi-Fi is back. */
    private fun onMeteredNetwork(): Boolean =
        context.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered ?: true

    /**
     * The smaller copy for Telegram: database (keyword index and meaning-search vectors left out,
     * a restore rebuilds them), settings, keys, skills, the agent's notes and the journal, locked
     * with the same passphrase and opened back up to check it, like the phone copy.
     */
    private suspend fun buildCoreCopy(passphrase: CharArray?): File {
        val key = passphrase ?: throw IOException("the backup passphrase could not be opened")
        val archive = backupManager.createBackup(
            includeDatabase = true,
            includeFiles = true,
            includeCredentials = true,
            fileFolders = SAFE_BACKUP_CORE_FOLDERS,
            dropDerivedCaches = true,
        )
        try {
            BackupCipher.encrypt(archive, key)
            verifySafeBackup(archive, key)
            return archive
        } catch (e: Throwable) {
            archive.delete()
            throw e
        }
    }

    private fun telegramCaption(core: Boolean): String {
        val at = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date())
        return context.getString(if (core) R.string.offphone_telegram_caption_core else R.string.offphone_telegram_caption, at)
    }

    /** What the Backup page shows for this try, in his language. */
    private fun note(outcome: OffPhoneOutcome): String = buildList {
        if (outcome.sent.isNotEmpty()) {
            add(context.getString(R.string.offphone_sent, outcome.sent.joinToString(", ") { placeName(it) }))
        }
        outcome.problems.forEach { problem ->
            add(
                when (problem) {
                    is OffPhoneProblem.Failed -> context.getString(R.string.offphone_failed, placeName(problem.place), problem.message)
                    is OffPhoneProblem.TooBigForTelegram ->
                        context.getString(R.string.offphone_too_big, Formatter.formatShortFileSize(context, problem.bytes))
                    OffPhoneProblem.NotEncrypted -> context.getString(R.string.offphone_not_encrypted)
                    OffPhoneProblem.WaitingForWifi -> context.getString(R.string.offphone_waiting_wifi)
                    OffPhoneProblem.Nowhere -> context.getString(R.string.offphone_nowhere)
                },
            )
        }
    }.joinToString(" ")

    private fun placeName(place: OffPhonePlace): String = when (place) {
        OffPhonePlace.WEBDAV -> "WebDAV"
        OffPhonePlace.S3 -> "S3"
        OffPhonePlace.TELEGRAM -> "Telegram"
        OffPhonePlace.TELEGRAM_CORE -> context.getString(R.string.offphone_place_telegram_core)
    }
}
