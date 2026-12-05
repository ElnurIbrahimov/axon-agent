package me.rerere.rikkahub.data.email

import java.util.Properties
import jakarta.mail.Session
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The mail library is on the classpath and finds its IMAP store from its own provider files. */
class AngusMailSmokeTest {

    @Test
    fun imapsSessionOpens() {
        val props = Properties().apply {
            setProperty("mail.store.protocol", "imaps")
            setProperty("mail.imaps.host", "imap.example.invalid")
            setProperty("mail.imaps.port", "993")
            setProperty("mail.imaps.ssl.checkserveridentity", "true")
        }
        val session = Session.getInstance(props)
        assertFalse("no protocol trace", session.debug)
        // Read from META-INF/javamail.default.providers: what R8 and packaging must keep.
        assertEquals("org.eclipse.angus.mail.imap.IMAPSSLStore", session.getProvider("imaps").className)
        val store = session.getStore("imaps")
        assertTrue(store is org.eclipse.angus.mail.imap.IMAPSSLStore)
        assertFalse("nothing is opened until connect", store.isConnected)
    }
}
