package me.rerere.rikkahub.data.email

import android.app.Application
import android.content.Context
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import me.rerere.rikkahub.data.datastore.secure.KeystoreAesGcm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Settings › Email: one IMAP account, its app password sealed with the Keystore under
 * `axon_email_v1` and bound to the server it was saved for. Only TLS or required STARTTLS; with no
 * Keystore nothing is saved.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class EmailAccountStoreTest {

    private val keys = mutableMapOf<String, SecretKey>()
    private val keyFor: (String) -> SecretKey = { alias ->
        keys.getOrPut(alias) { KeyGenerator.getInstance("AES").apply { init(256) }.generateKey() }
    }
    private val prefs by lazy {
        RuntimeEnvironment.getApplication().getSharedPreferences(EmailAccountStore.PREFS_NAME, Context.MODE_PRIVATE)
    }
    private lateinit var store: EmailAccountStore

    @Before
    fun setUp() {
        prefs.edit().clear().commit()
        store = EmailAccountStore(prefs, KeystoreAesGcm(EmailAccountStore.KEY_ALIAS, keyFor))
    }

    @Test
    fun plaintextPortRefused() {
        assertEquals("axon_email_v1", EmailAccountStore.KEY_ALIAS)
        // TLS on 143 (IMAP's unencrypted port) is refused, and nothing is kept.
        assertEquals(EmailSaveResult.PLAINTEXT_PORT, store.save("imap.example.com", 143, EmailSecurity.TLS, "me@example.com", "app-pass-1234"))
        assertNull(store.info())
        assertTrue(prefs.all.isEmpty())

        // STARTTLS on 143 is fine: the session refuses to log in unless TLS starts first.
        assertEquals(EmailSaveResult.SAVED, store.save("imap.example.com", 143, EmailSecurity.STARTTLS, "me@example.com", "app-pass-1234"))
        val starttls = EmailSession.properties(store.info()!!)
        assertEquals("imap", EmailSession.protocolOf(EmailSecurity.STARTTLS))
        assertEquals("true", starttls.getProperty("mail.imap.starttls.enable"))
        assertEquals("true", starttls.getProperty("mail.imap.starttls.required"))
        assertEquals("true", starttls.getProperty("mail.imap.ssl.checkserveridentity"))

        val tls = EmailSession.properties(EmailAccountInfo("imap.gmail.com", 993, EmailSecurity.TLS, "me@gmail.com"))
        assertEquals("imaps", tls.getProperty("mail.store.protocol"))
        assertEquals("true", tls.getProperty("mail.imaps.ssl.checkserveridentity"))
        assertEquals("false", tls.getProperty("mail.debug"))
        assertEquals("true", tls.getProperty("mail.imaps.peek"))
        assertEquals("20000", tls.getProperty("mail.imaps.timeout"))
        assertFalse("no protocol trace", EmailSession.session(tls).debug)

        // An entry naming no known encryption (planted, or written by something else) opens nothing.
        val stored = prefs.getString("account", null)!!
        prefs.edit().putString("account", stored.replace("\"STARTTLS\"", "\"NONE\"")).commit()
        assertNull(store.info())
        assertNull(store.account())
    }

    @Test
    fun keystoreUnavailableRefusesSave() {
        val broken = EmailAccountStore(prefs, KeystoreAesGcm(EmailAccountStore.KEY_ALIAS) { error("no AndroidKeyStore") })

        assertEquals(
            EmailSaveResult.STORE_UNAVAILABLE,
            broken.save("imap.gmail.com", 993, EmailSecurity.TLS, "me@gmail.com", "abcd efgh ijkl mnop"),
        )
        assertTrue("no plain-text fallback", prefs.all.isEmpty())
        assertNull(broken.account())
    }

    @Test
    fun accountRoundTripsAndThePasswordNeverShows() {
        assertEquals(EmailSaveResult.SAVED, store.save(" IMAP.Gmail.com ", 993, EmailSecurity.TLS, "me@gmail.com", "abcd efgh ijkl mnop"))

        val account = store.account()!!
        assertEquals("imap.gmail.com", account.host)
        assertEquals("abcd efgh ijkl mnop", account.password)
        assertFalse(account.toString().contains("abcd"))
        assertEquals(EmailAccountInfo("imap.gmail.com", 993, EmailSecurity.TLS, "me@gmail.com"), store.info())
        assertFalse("sealed at rest", prefs.all.values.joinToString().contains("abcd efgh"))

        // An edit of the same server with no password keeps the saved one, re-sealed for the new fields.
        assertEquals(EmailSaveResult.SAVED, store.save("imap.gmail.com", 993, EmailSecurity.STARTTLS, "me@gmail.com", null))
        assertEquals("abcd efgh ijkl mnop", store.account()!!.password)

        store.delete()
        assertNull(store.info())
    }

    @Test
    fun changedServerNeedsPasswordAgain() {
        // A new or mistyped server (imap.gmial.com can be anyone's) never gets the saved password.
        store.save("imap.gmail.com", 993, EmailSecurity.TLS, "me@gmail.com", "abcd efgh ijkl mnop")
        listOf(
            Triple("imap.gmial.com", 993, "me@gmail.com"),
            Triple("imap.gmail.com", 994, "me@gmail.com"),
            Triple("imap.gmail.com", 993, "other@gmail.com"),
        ).forEach { (host, port, user) ->
            assertEquals("$host $port $user", "PASSWORD_AGAIN", store.save(host, port, EmailSecurity.TLS, user, null).name)
        }
        assertEquals("nothing changed", EmailAccountInfo("imap.gmail.com", 993, EmailSecurity.TLS, "me@gmail.com"), store.info())
        assertEquals("typed again, it saves", EmailSaveResult.SAVED, store.save("imap.gmial.com", 993, EmailSecurity.TLS, "me@gmail.com", "new-app-pass"))
    }

    @Test
    fun accountMovedToAnotherServerOpensNothing() {
        store.save("imap.gmail.com", 993, EmailSecurity.TLS, "me@gmail.com", "abcd efgh ijkl mnop")
        val stored = prefs.getString("account", null)!!
        // Someone points the saved password at their own server: it no longer opens.
        prefs.edit().putString("account", stored.replace("imap.gmail.com", "imap.evil.example")).commit()

        assertNull(store.account())
    }

    @Test
    fun badFieldsAreRefused() {
        assertEquals(EmailSaveResult.BAD_HOST, store.save("imap gmail com", 993, EmailSecurity.TLS, "me@gmail.com", "app-pass"))
        assertEquals(EmailSaveResult.BAD_PORT, store.save("imap.gmail.com", 0, EmailSecurity.TLS, "me@gmail.com", "app-pass"))
        assertEquals(EmailSaveResult.BAD_USER, store.save("imap.gmail.com", 993, EmailSecurity.TLS, " ", "app-pass"))
        assertEquals(EmailSaveResult.BAD_PASSWORD, store.save("imap.gmail.com", 993, EmailSecurity.TLS, "me@gmail.com", "two\nlines"))
        assertEquals("a first save needs a password", EmailSaveResult.BAD_PASSWORD, store.save("imap.gmail.com", 993, EmailSecurity.TLS, "me@gmail.com", null))
        assertTrue(prefs.all.isEmpty())
    }
}
