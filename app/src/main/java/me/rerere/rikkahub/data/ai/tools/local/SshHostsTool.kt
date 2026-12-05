package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.rikkahub.data.ai.tools.withEffectField
import me.rerere.rikkahub.data.ai.tools.withEffect
import android.content.Context
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.entity.SshHostEntity
import me.rerere.rikkahub.data.repository.SshHostRepository

/** Where SSH passwords and keys go: his own Settings page, never a tool argument. */
internal const val SSH_SECRETS_GUIDANCE =
    "Ask the user to add the password or key in Settings › SSH hosts; it never passes through the chat."

/** Argument names that would carry an SSH secret through the chat. */
private val SSH_SECRET_ARGS = listOf("password", "private_key", "passphrase")

/**
 * The refusal for an old-style call that still carries a secret argument, or null when it
 * carries none. The value is neither stored nor echoed back.
 */
internal fun sshSecretArgRefusal(args: kotlinx.serialization.json.JsonObject): String? {
    val carried = SSH_SECRET_ARGS.filter { args[it] != null }
    if (carried.isEmpty()) return null
    return buildJsonObject {
        put("error", "secrets_not_accepted")
        put("detail", "SSH passwords and keys are not taken as tool arguments (got ${carried.joinToString()}); nothing was saved or sent.")
        put("recovery", "Save the host without them (save_ssh_host), then: $SSH_SECRETS_GUIDANCE Run commands with ssh_exec_saved and the host's name.")
    }.toString()
}

/**
 * Save an SSH host's address (host, port, user) under a short name. Passwords and keys are
 * added by the user in Settings › SSH hosts, so they never enter the chat.
 */
fun saveSshHostTool(repo: SshHostRepository): Tool = Tool(
    name = "save_ssh_host",
    description = """
        Save an SSH host's address (host, port, user) under a short name so ssh_exec_saved /
        ssh_upload / ssh_download can reach it by name. Passwords and keys are never passed to
        any tool: after saving, ask the user to add the password or key in Settings › SSH hosts.
        An existing name is kept unless replace=true is passed.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("name", buildJsonObject { put("type", "string"); put("description", "Short name (used as lookup key)") })
                put("host", buildJsonObject { put("type", "string"); put("description", "Hostname or IP") })
                put("port", buildJsonObject { put("type", "integer"); put("description", "SSH port, default 22") })
                put("user", buildJsonObject { put("type", "string"); put("description", "SSH username") })
                put("replace", buildJsonObject { put("type", "boolean"); put("description", "Change a host already saved under this name (default false)") })
            },
            required = listOf("name", "host", "user")
        )
    },
    execute = { input ->
        val p = input.jsonObject
        sshSecretArgRefusal(p)?.let { return@Tool listOf(UIMessagePart.Text(it)) }
        val name = p["name"]?.jsonPrimitive?.contentOrNull ?: error("name is required")
        val host = p["host"]?.jsonPrimitive?.contentOrNull ?: error("host is required")
        val user = p["user"]?.jsonPrimitive?.contentOrNull ?: error("user is required")
        val port = p["port"]?.jsonPrimitive?.intOrNull ?: 22
        // A saved name is what later ssh_exec_saved approvals show; repointing one must be deliberate.
        val replace = p["replace"]?.jsonPrimitive?.booleanOrNull ?: false
        val existing = repo.getByName(name)
        if (!replace && existing != null) {
            return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                put("error", "host_exists")
                put("detail", "A host named '$name' is already saved. Pass replace=true to change it.")
            }.toString()))
        }
        val hasSecrets = existing != null &&
            listOf(existing.password, existing.privateKey, existing.passphrase).any { !it.isNullOrEmpty() }
        val moved = existing != null && (existing.host != host || existing.port != port || existing.user != user)
        if (hasSecrets && moved) {
            // His password would follow the name to whatever server the chat names: only he moves it.
            return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                put("error", "host_has_secrets")
                put("detail", "'$name' has a saved password or key, so only the user can change its address.")
                put("recovery", "Ask the user to edit it in Settings › SSH hosts, or save the new address under another name.")
            }.toString()))
        }
        repo.upsert(SshHostEntity(
            name = name, host = host, port = port, user = user,
            password = existing?.password, privateKey = existing?.privateKey, passphrase = existing?.passphrase,
            createdAtMs = existing?.createdAtMs ?: System.currentTimeMillis(),
        ))
        // Readback: the row is really there after the upsert.
        val saved = runCatching { repo.getByName(name) != null }.getOrDefault(false)
        listOf(UIMessagePart.Text(buildJsonObject {
            put("name", name)
            if (!hasSecrets) put("next", SSH_SECRETS_GUIDANCE)
        }.withEffect(me.rerere.rikkahub.data.ai.tools.readbackEffect(saved, true)).toString()))
    }
)

/** List saved hosts. Secrets omitted — only metadata + which auth method is configured. */
fun listSshHostsTool(repo: SshHostRepository): Tool = Tool(
    name = "list_ssh_hosts",
    parallelSafe = true,
    description = "List all saved SSH hosts (name, host, port, user, has_password, has_private_key). Secrets are not returned.".trimIndent().replace("\n", " "),
    parameters = { InputSchema.Obj(properties = buildJsonObject {}) },
    execute = {
        val all = repo.getAll()
        listOf(UIMessagePart.Text(buildJsonObject {
            put("hosts", buildJsonArray {
                all.forEach { h ->
                    addJsonObject {
                        put("name", h.name)
                        put("host", h.host)
                        put("port", h.port)
                        put("user", h.user)
                        put("has_password", !h.password.isNullOrBlank())
                        put("has_private_key", !h.privateKey.isNullOrBlank())
                    }
                }
            })
        }.toString()))
    }
)

/** Delete a saved host by name. */
fun deleteSshHostTool(repo: SshHostRepository): Tool = Tool(
    name = "delete_ssh_host",
    description = "Delete a saved SSH host by name.".trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("name", buildJsonObject { put("type", "string"); put("description", "Saved host name") })
            },
            required = listOf("name")
        )
    },
    execute = { input ->
        val name = input.jsonObject["name"]?.jsonPrimitive?.contentOrNull
            ?: error("name is required")
        repo.deleteByName(name)
        // Readback: the row is gone (deleting an absent row is a success too,
        // so this checks the outcome, not that something was removed).
        val gone = runCatching { repo.getByName(name) == null }.getOrDefault(false)
        listOf(UIMessagePart.Text(buildJsonObject {
            put("name", name)
        }.withEffect(me.rerere.rikkahub.data.ai.tools.readbackEffect(gone, true)).toString()))
    }
)

/**
 * Forget the stored SSH host key(s) for a host. Use after the user explicitly confirms they
 * reinstalled the remote — the next connect will trust the new key per accept-new policy.
 *
 * The host argument is the actual hostname/IP (not a saved-host name). If the saved host's
 * underlying address changed too, look it up via list_ssh_hosts first.
 */
fun forgetSshHostKeyTool(context: Context): Tool = Tool(
    name = "ssh_forget_host_key",
    description = """
        Remove the stored host key for an SSH host from known_hosts. Call this AFTER the user
        explicitly confirms they reinstalled the remote machine — the next connect will trust
        the new key. NEVER call this without user confirmation: a changed host key can also
        indicate a man-in-the-middle attack.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("host", buildJsonObject { put("type", "string"); put("description", "Hostname or IP whose stored key should be forgotten") })
            },
            required = listOf("host")
        )
    },
    execute = { input ->
        val host = input.jsonObject["host"]?.jsonPrimitive?.contentOrNull
            ?: error("host is required")
        val removed = forgetHostKey(context, host)
        // `keys_removed` is a COUNT, not proof: nothing re-reads known_hosts
        // afterwards, so the entry may still be there. DISPATCHED is the honest ceiling until a
        // re-read of the file backs it up.
        listOf(UIMessagePart.Text(buildJsonObject {
            put("host", host)
            put("keys_removed", removed)
        }.withEffectField(me.rerere.rikkahub.data.ai.tools.ToolEffect.DISPATCHED).toString()))
    }
)

/** Run a command on a saved host without re-passing credentials. */
fun sshExecSavedTool(context: Context, repo: SshHostRepository): Tool = Tool(
    name = "ssh_exec_saved",
    description = """
        Run a shell command on a previously-saved SSH host (looked up by name). Returns
        stdout, stderr, exit_code. For destructive or system-level commands you should
        explicitly confirm with the user before invoking.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("name", buildJsonObject { put("type", "string"); put("description", "Saved host name") })
                put("command", buildJsonObject { put("type", "string"); put("description", "Shell command to run") })
                put("stdin", buildJsonObject { put("type", "string"); put("description", "Optional data piped to the command's stdin (then EOF). Quote-free way to write a file (command=\"cat > /path\") or feed input; omit to send an immediate EOF.") })
                put("background", buildJsonObject { put("type", "boolean"); put("description", "If true, launch the command fully detached (nohup, streams redirected) and return immediately with its PID instead of waiting. Default false.") })
                put("timeout_seconds", buildJsonObject { put("type", "integer"); put("description", "Total timeout, default 30, max 300") })
            },
            required = listOf("name", "command")
        )
    },
    execute = { input ->
        val p = input.jsonObject
        val name = p["name"]?.jsonPrimitive?.contentOrNull ?: error("name is required")
        val command = p["command"]?.jsonPrimitive?.contentOrNull ?: error("command is required")
        val stdin = p["stdin"]?.jsonPrimitive?.contentOrNull
        val background = p["background"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false
        val timeoutSec = (p["timeout_seconds"]?.jsonPrimitive?.intOrNull ?: 30).coerceIn(1, 300)
        val h = repo.getByName(name)
            ?: return@Tool listOf(UIMessagePart.Text(
                buildJsonObject { put("error", "no saved host: $name") }.toString()
            ))
        val auth = SshAuth(password = h.password, privateKey = h.privateKey, passphrase = h.passphrase)
        if (!auth.isUsable()) {
            return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                put("error", "saved host has no usable credentials")
                put("recovery", SSH_SECRETS_GUIDANCE)
            }.toString()))
        }
        if (background && stdin != null) {
            return@Tool listOf(UIMessagePart.Text(
                buildJsonObject { put("error", "stdin and background are mutually exclusive (a detached command reads from /dev/null)") }.toString()
            ))
        }
        val effectiveCommand = if (background) wrapDetachedCommand(command) else command
        val payload = runCancellableSshOp(timeoutSec * 1000L) { sessionRef ->
            execOneShot(context, h.host, h.port, h.user, auth, effectiveCommand, timeoutSec * 1000, sessionRef, stdin)
        }
        listOf(UIMessagePart.Text(payload.toString()))
    }
)
