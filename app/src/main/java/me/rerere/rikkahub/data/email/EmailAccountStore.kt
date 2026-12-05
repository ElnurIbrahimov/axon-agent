package me.rerere.rikkahub.data.email

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.datastore.secure.KeystoreAesGcm

private const val TAG = "EmailAccountStore"

/**
 * How the connection is encrypted. There is no plain mode: [TLS] is IMAP over TLS from the first
 * byte (imaps, port 993); [STARTTLS] connects on IMAP's port and must upgrade to TLS before the
 * login, or nothing is sent.
 */
enum class EmailSecurity(val defaultPort: Int) {
    TLS(993),
    STARTTLS(143),
}

/** The account as the page and the tools see it. Never the password. */
data class EmailAccountInfo(val host: String, val port: Int, val security: EmailSecurity, val user: String)

/** The account opened for one connection. Its password is never printed. */
class EmailAccount(val host: String, val port: Int, val security: EmailSecurity, val user: String, val password: String) {
    val info: EmailAccountInfo get() = EmailAccountInfo(host, port, security, user)
    override fun toString(): String = "EmailAccount(host=$host, port=$port, security=$security, user=$user)"
}

/**
 * [PLAINTEXT_PORT]: TLS asked for on 143, IMAP's unencrypted port (use 993, or STARTTLS).
 * [PASSWORD_AGAIN]: a new host, port or user with the password left empty; the saved password is
 * never sent to a server it wasn't typed for.
 */
enum class EmailSaveResult { SAVED, BAD_HOST, BAD_PORT, PLAINTEXT_PORT, BAD_USER, BAD_PASSWORD, PASSWORD_AGAIN, STORE_UNAVAILABLE }

/** What the email tools read: the one account, opened at run time. */
interface EmailAccountLookup {
    fun info(): EmailAccountInfo?
    fun account(): EmailAccount?
}

/**
 * Settings › Connections › Email: one IMAP account. The app password is sealed with
 * [KeystoreAesGcm] under [KEY_ALIAS], bound to the host, port, security and user it was saved with
 * (GCM associated data), so an account edited outside this store opens nothing. With no Keystore
 * nothing is saved: there is no plain-text fallback. The [PREFS_NAME] file is excluded from
 * Android backup (data_extraction_rules.xml excludes every shared pref); a credentials backup
 * carries the account opened, and the next launch re-seals it (PortableCredentials).
 */
class EmailAccountStore internal constructor(
    private val prefs: SharedPreferences,
    private val crypto: KeystoreAesGcm,
) : EmailAccountLookup {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        KeystoreAesGcm(KEY_ALIAS),
    )

    @Serializable
    private data class Stored(val host: String, val port: Int, val security: String, val user: String, val ct: String, val iv: String)

    /**
     * Saves the account. A null [password] keeps the one already saved for the same host, port and
     * user (a change of security re-seals it under the new binding); a new account, or a new host,
     * port or user, needs it typed again ([EmailSaveResult.PASSWORD_AGAIN]).
     */
    fun save(host: String, port: Int, security: EmailSecurity, user: String, password: String?): EmailSaveResult {
        val cleanHost = normalizeHost(host) ?: return EmailSaveResult.BAD_HOST
        if (port !in 1..65535) return EmailSaveResult.BAD_PORT
        if (security == EmailSecurity.TLS && port == PLAINTEXT_IMAP_PORT) return EmailSaveResult.PLAINTEXT_PORT
        val cleanUser = user.trim().takeIf { it.isNotEmpty() && it.length <= MAX_USER_CHARS && it.none(Char::isISOControl) }
            ?: return EmailSaveResult.BAD_USER
        val plain = if (password == null) {
            val old = read() ?: return EmailSaveResult.BAD_PASSWORD
            // A new or mistyped server (imap.gmial.com can be anyone's) never gets the saved password.
            if (old.host != cleanHost || old.port != port || old.user != cleanUser) return EmailSaveResult.PASSWORD_AGAIN
            crypto.decrypt(old.ct, old.iv, aad(old.host, old.port, old.security, old.user))
                ?: return EmailSaveResult.STORE_UNAVAILABLE
        } else {
            password.trim().takeIf { passwordIsUsable(it) } ?: return EmailSaveResult.BAD_PASSWORD
        }
        val sealed = crypto.encrypt(plain, aad(cleanHost, port, security.name, cleanUser))
            ?: return EmailSaveResult.STORE_UNAVAILABLE
        val stored = Stored(cleanHost, port, security.name, cleanUser, sealed.ciphertext, sealed.iv)
        prefs.edit { putString(ACCOUNT_KEY, json.encodeToString(Stored.serializer(), stored)) }
        return EmailSaveResult.SAVED
    }

    override fun info(): EmailAccountInfo? {
        val stored = read() ?: return null
        val security = securityOf(stored.security) ?: return null
        return EmailAccountInfo(stored.host, stored.port, security, stored.user)
    }

    /**
     * The opened account, or null when there is none or it can't be opened: the phone's key is
     * gone, a field was changed outside this store, or it names no known encryption.
     */
    override fun account(): EmailAccount? {
        val stored = read() ?: return null
        val security = securityOf(stored.security) ?: return null
        if (security == EmailSecurity.TLS && stored.port == PLAINTEXT_IMAP_PORT) return null
        val password = crypto.decrypt(stored.ct, stored.iv, aad(stored.host, stored.port, stored.security, stored.user)) ?: return null
        return EmailAccount(stored.host, stored.port, security, stored.user, password)
    }

    fun delete() {
        prefs.edit { remove(ACCOUNT_KEY) }
    }

    private fun aad(host: String, port: Int, security: String, user: String): String = "$host|$port|$security|$user"

    private fun read(): Stored? {
        val raw = prefs.getString(ACCOUNT_KEY, null) ?: return null
        return try {
            json.decodeFromString(Stored.serializer(), raw)
        } catch (e: SerializationException) {
            Log.w(TAG, "Unreadable email account entry", e)
            null
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Unreadable email account entry", e)
            null
        }
    }

    companion object {
        const val KEY_ALIAS = "axon_email_v1"
        const val PREFS_NAME = "email_account"
        private const val ACCOUNT_KEY = "account"
        /** IMAP without encryption. */
        const val PLAINTEXT_IMAP_PORT = 143
        private const val MAX_USER_CHARS = 320
        private const val MAX_PASSWORD_CHARS = 1024
        private val json = Json { ignoreUnknownKeys = true }
        private val HOST_PATTERN = Regex("^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)*$")

        /** Only the two encrypted modes: anything else (a crafted or older entry) opens nothing. */
        fun securityOf(raw: String): EmailSecurity? = EmailSecurity.entries.firstOrNull { it.name == raw }

        /** No line breaks or control characters (the login sends it as one IMAP string). */
        fun passwordIsUsable(password: String): Boolean =
            password.isNotEmpty() && password.length <= MAX_PASSWORD_CHARS && password.none(Char::isISOControl)

        /** [raw] as a host name: lower case, no scheme, port or trailing dot. Null when it is not one. */
        fun normalizeHost(raw: String): String? {
            val text = raw.trim().lowercase().removePrefix("imaps://").removePrefix("imap://").trimEnd('.')
            return text.takeIf { it.length in 1..253 && HOST_PATTERN.matches(it) }
        }
    }
}
