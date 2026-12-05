package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.rikkahub.data.ai.tools.withEffect
import android.content.Context
import android.util.Log
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.Session
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.repository.SshHostRepository
import java.io.File
import java.util.concurrent.atomic.AtomicReference

private const val TAG_SFTP = "SshSftpTool"

private fun openSftp(session: Session): ChannelSftp {
    val channel = session.openChannel("sftp") as ChannelSftp
    channel.connect()
    return channel
}

/**
 * Open a connected SSH session to a saved host with the same probe → bind → cancel logic
 * SSH exec uses. Stashes the live Session in [sessionRef] so the outer cancellable wrapper
 * can disconnect it on coroutine cancellation. Returns the [block]'s envelope, or a
 * connect-error envelope if the handshake failed before [block] could run.
 */
private suspend fun withSavedHostSession(
    context: Context,
    repo: SshHostRepository,
    name: String,
    timeoutMs: Int,
    sessionRef: AtomicReference<Session?>,
    block: (Session) -> JsonObject,
): JsonObject {
    val h = repo.getByName(name)
        ?: return buildJsonObject { put("error", "no saved host: $name") }
    val auth = SshAuth(password = h.password, privateKey = h.privateKey, passphrase = h.passphrase)
    if (!auth.isUsable()) {
        return buildJsonObject {
            put("error", "saved host has no usable credentials")
            put("recovery", SSH_SECRETS_GUIDANCE)
        }
    }
    // Same probe-then-bind path the exec tool uses. Without this, SFTP traffic is left to
    // Android's default-network selection, which on adaptive-routing devices routes the
    // app's outgoing connections away from WiFi LAN even though WiFi is up — meaning every
    // recent fix that gave SSH exec the WiFi-binding behaviour was bypassed for SFTP.
    val outcome = probeReachability(context, h.host, h.port)
    if (outcome.winningNetwork == null && outcome.failures.isNotEmpty()) {
        return unreachableEnvelope(h.host, h.port, outcome)
    }
    return runInterruptible(Dispatchers.IO) {
        val jsch = newJSch(context)
        val session = try {
            openSshSession(jsch, h.host, h.port, h.user, auth, timeoutMs, network = outcome.winningNetwork)
        } catch (e: Throwable) {
            Log.w(TAG_SFTP, "ssh handshake failed", e)
            return@runInterruptible wrapConnectError(h.host, e)
        }
        sessionRef.set(session)
        try {
            block(session)
        } finally {
            sessionRef.set(null)
            try { session.disconnect() } catch (_: Throwable) {}
        }
    }
}

/** Upload a local file to a saved-host's remote path via SFTP. */
fun sshUploadTool(context: Context, repo: SshHostRepository): Tool = Tool(
    name = "ssh_upload",
    description = """
        Upload a local file from the device to a remote path on a saved SSH host using SFTP.
        Both paths are absolute file paths. The remote directory must already exist.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("name", buildJsonObject { put("type", "string"); put("description", "Saved host name") })
                put("local_path", buildJsonObject { put("type", "string"); put("description", "Absolute path on the device") })
                put("remote_path", buildJsonObject { put("type", "string"); put("description", "Absolute remote path (full filename)") })
                put("timeout_seconds", buildJsonObject { put("type", "integer"); put("description", "Total timeout, default 60, max 600") })
            },
            required = listOf("name", "local_path", "remote_path")
        )
    },
    execute = { input ->
        val p = input.jsonObject
        val name = p["name"]?.jsonPrimitive?.contentOrNull ?: error("name is required")
        val localPath = p["local_path"]?.jsonPrimitive?.contentOrNull ?: error("local_path is required")
        val remotePath = p["remote_path"]?.jsonPrimitive?.contentOrNull ?: error("remote_path is required")
        val timeoutSec = (p["timeout_seconds"]?.jsonPrimitive?.intOrNull ?: 60).coerceIn(1, 600)
        // Path-safety floor: the upload reads an arbitrary local file, so traversal and
        // credential-store paths are refused before anything else happens.
        egressPathRefusal(localPath)?.let { return@Tool it }
        val localFile = File(localPath)
        if (!localFile.exists() || !localFile.isFile) {
            return@Tool listOf(UIMessagePart.Text(
                buildJsonObject { put("error", "local file not found: $localPath") }.toString()
            ))
        }
        val payload = runCancellableSshOp(timeoutSec * 1000L) { sessionRef ->
            withSavedHostSession(context, repo, name, timeoutSec * 1000, sessionRef) { session ->
                val sftp = openSftp(session)
                try {
                    localFile.inputStream().use { input -> sftp.put(input, remotePath) }
                    // Stat the remote path back: `bytes` used to be the
                    // LOCAL file length, which says nothing about what landed on the server.
                    val remoteSize = runCatching { sftp.lstat(remotePath).size }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
                    buildJsonObject {
                        put("remote_path", remotePath)
                        put("bytes", localFile.length())
                        if (remoteSize != null) put("remote_bytes", remoteSize)
                    }.withEffect(
                        when {
                            remoteSize == null -> me.rerere.rikkahub.data.ai.tools.ToolEffect.UNKNOWN
                            remoteSize == localFile.length() -> me.rerere.rikkahub.data.ai.tools.ToolEffect.VERIFIED
                            else -> me.rerere.rikkahub.data.ai.tools.ToolEffect.DISPATCHED
                        },
                    )
                } catch (e: Throwable) {
                    buildJsonObject { put("error", "sftp put failed: ${e.message ?: "unknown"}") }
                } finally {
                    try { sftp.disconnect() } catch (_: Throwable) {}
                }
            }
        }
        listOf(UIMessagePart.Text(payload.toString()))
    }
)

/** Download a remote file from a saved host to a local path via SFTP. */
fun sshDownloadTool(context: Context, repo: SshHostRepository): Tool = Tool(
    name = "ssh_download",
    description = """
        Download a remote file from a saved SSH host to a local path on the device using SFTP.
        Both paths are absolute file paths. The local directory must already exist (or be the
        app's cache/files dir). An existing local file is replaced only with overwrite=true, and
        the old one goes to the agent trash for 7 days.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("name", buildJsonObject { put("type", "string"); put("description", "Saved host name") })
                put("remote_path", buildJsonObject { put("type", "string"); put("description", "Absolute remote file path") })
                put("local_path", buildJsonObject { put("type", "string"); put("description", "Absolute local path on the device") })
                put("overwrite", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Replace an existing local file (the old one goes to the agent trash for 7 days). Default false.")
                })
                put("timeout_seconds", buildJsonObject { put("type", "integer"); put("description", "Total timeout, default 60, max 600") })
            },
            required = listOf("name", "remote_path", "local_path")
        )
    },
    execute = { input ->
        val p = input.jsonObject
        val name = p["name"]?.jsonPrimitive?.contentOrNull ?: error("name is required")
        val remotePath = p["remote_path"]?.jsonPrimitive?.contentOrNull ?: error("remote_path is required")
        val localPath = p["local_path"]?.jsonPrimitive?.contentOrNull ?: error("local_path is required")
        val timeoutSec = (p["timeout_seconds"]?.jsonPrimitive?.intOrNull ?: 60).coerceIn(1, 600)
        // A download may not overwrite a credential store, nor a path that loads into later prompts.
        localWritePathRefusal(localPath)?.let { return@Tool it }
        val localFile = File(localPath)
        // An existing local file is replaced only with overwrite=true, and a copy goes to the agent trash first.
        val replacedToTrash = when (val check = localReplaceCheck(localFile, p["overwrite"]?.jsonPrimitive?.booleanOrNull == true)) {
            is ReplaceCheck.Refuse -> return@Tool listOf(UIMessagePart.Text(fmErrEnvelope(check.code, check.detail)))
            is ReplaceCheck.Go -> check.keptAt
        }
        // Ensure the local parent directory exists.
        try { localFile.parentFile?.mkdirs() } catch (_: Throwable) {}
        val payload = runCancellableSshOp(timeoutSec * 1000L) { sessionRef ->
            withSavedHostSession(context, repo, name, timeoutSec * 1000, sessionRef) { session ->
                val sftp = openSftp(session)
                try {
                    // Phase 7.5 - download to a sibling temp file and move into place only
                    // on success. The old direct-to-target write truncated any pre-existing
                    // file, and its failure cleanup then DELETED it - a failed transfer
                    // must never destroy the existing local file.
                    val bytes = writeFileAtomically(localFile) { temp ->
                        temp.outputStream().use { output -> sftp.get(remotePath, output) }
                    }
                    buildJsonObject {
                        put("local_path", localFile.absolutePath)
                        put("bytes", bytes)
                        replacedToTrash?.let { put("replaced_to_trash", it.path) }
                    // Confirm what is on disk matches what the transfer
                    // reported writing; the atomic move guarantees all-or-nothing, so a mismatch
                    // means the write was partial.
                    }.withEffect(
                        if (localFile.isFile && localFile.length() > 0 && localFile.length() == bytes) {
                            me.rerere.rikkahub.data.ai.tools.ToolEffect.VERIFIED
                        } else {
                            me.rerere.rikkahub.data.ai.tools.ToolEffect.DISPATCHED
                        },
                    )
                } catch (e: Throwable) {
                    buildJsonObject { put("error", "sftp get failed: ${e.message ?: "unknown"}") }
                } finally {
                    try { sftp.disconnect() } catch (_: Throwable) {}
                }
            }
        }
        listOf(UIMessagePart.Text(payload.toString()))
    }
)


/**
 * Phase 7.5 - write [target] via a sibling temp file: [write] streams into the temp
 * path, and a successful return moves it over [target] (REPLACE_EXISTING). Any throw
 * deletes ONLY the temp file - a pre-existing [target] is never truncated and never
 * deleted by a failed transfer. Returns the number of bytes written on success.
 */
internal fun writeFileAtomically(target: File, write: (File) -> Unit): Long {
    val temp = File(target.parentFile, "${target.name}.download-${System.nanoTime()}.tmp")
    try {
        write(temp)
        java.nio.file.Files.move(
            temp.toPath(),
            target.toPath(),
            java.nio.file.StandardCopyOption.REPLACE_EXISTING,
        )
        return target.length()
    } catch (t: Throwable) {
        runCatching { if (temp.exists()) temp.delete() }
        throw t
    }
}
