package me.rerere.rikkahub.web

import android.app.Application
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.datastore.secure.SecretKeyProvider
import me.rerere.rikkahub.webserver.startWebServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.Date
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory

/**
 * Wi-Fi mode is HTTPS: a TLS front on the Wi-Fi port pipes each connection to the loopback
 * server. Its key and self-signed certificate are made once and sealed, so a restart keeps the
 * fingerprint the owner checked; a keystore that cannot answer is an error, never a new
 * certificate; plain HTTP on the port gets no answer; and the server learns each browser's real
 * address for the login throttle.
 *
 * Conscrypt is switched off for this class: its server side cannot run on the desktop JDK (see
 * WebFetchKeysTest), so the handshake runs on the JDK's own TLS. The code under test asks only
 * for standard JCA/JSSE algorithms (EC, SHA256withECDSA, PKCS12, TLS), which the phone's
 * Conscrypt provides as well.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class WebTlsTest {
    @get:Rule val temporary = TemporaryFolder()

    private val key: SecretKey by lazy { newKey() }

    private fun newKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private fun tlsFile() = File(temporary.root, "web_tls.enc")

    @Test
    fun `the certificate is made once and a restart reads the same one back, sealed`() {
        val first = WebTlsStore(tlsFile(), SecretKeyProvider { key }).loadOrCreate()
        val again = WebTlsStore(tlsFile(), SecretKeyProvider { key }).loadOrCreate()

        assertEquals("the fingerprint he checked stays valid", first.fingerprint, again.fingerprint)
        assertArrayEquals(first.certificate.encoded, again.certificate.encoded)
        val signed = Signature.getInstance("SHA256withECDSA").run {
            initSign(again.privateKey)
            update("Dana".toByteArray())
            sign()
        }
        val matches = Signature.getInstance("SHA256withECDSA").run {
            initVerify(first.certificate.publicKey)
            update("Dana".toByteArray())
            verify(signed)
        }
        assertTrue("the key read back belongs to the certificate", matches)
        val onDisk = tlsFile().readBytes()
        assertFalse("the private key never lies on disk in the clear", onDisk.containsRun(first.privateKey.encoded))
        assertFalse("the whole file is sealed", onDisk.containsRun(first.certificate.encoded))
    }

    @Test
    fun `the certificate is a ten-year EC server certificate for Axon Agent and not a CA`() {
        val identity = createWebTlsIdentity(now = Instant.parse("2026-12-07T10:00:00Z"))
        val certificate = identity.certificate

        assertEquals("CN=Axon Agent", certificate.subjectX500Principal.name)
        assertEquals("self-signed", certificate.subjectX500Principal, certificate.issuerX500Principal)
        assertEquals(3, certificate.version)
        assertEquals("ecdsa-with-SHA256", "1.2.840.10045.4.3.2", certificate.sigAlgOID)
        assertEquals(256, (certificate.publicKey as ECPublicKey).params.curve.field.fieldSize)
        assertEquals("a CA certificate on a server is an error Firefox will not let him pass", -1, certificate.basicConstraints)
        assertEquals(listOf("1.3.6.1.5.5.7.3.1"), certificate.extendedKeyUsage)
        val days = Duration.between(certificate.notBefore.toInstant(), certificate.notAfter.toInstant()).toDays()
        assertTrue("valid ten years, was $days days", days >= 3650)
        certificate.checkValidity(Date.from(Instant.parse("2030-01-01T00:00:00Z")))
        certificate.verify(certificate.publicKey)

        val digest = MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
        assertEquals(formatFingerprint(digest), identity.fingerprint)
        assertTrue(identity.fingerprint, Regex("^([0-9A-F]{2}:){31}[0-9A-F]{2}$").matches(identity.fingerprint))
    }

    @Test
    fun `dates after 2049 are written the way RFC 5280 asks and still read back`() {
        val certificate = createWebTlsIdentity(now = Instant.parse("2045-06-01T00:00:00Z")).certificate
        assertEquals(2045, certificate.notBefore.toInstant().atOffset(ZoneOffset.UTC).year)
        assertEquals(2055, certificate.notAfter.toInstant().atOffset(ZoneOffset.UTC).year)
        certificate.verify(certificate.publicKey)
    }

    @Test
    fun `a keystore that cannot answer right now is an error, never a new certificate`() {
        val first = WebTlsStore(tlsFile(), SecretKeyProvider { key }).loadOrCreate()
        val sealed = tlsFile().readBytes()
        val busy = object : SecretKeyProvider {
            override fun get(): SecretKey = throw KeyStoreException("keystore busy")
            override fun existing(): SecretKey? = throw KeyStoreException("keystore busy")
        }

        assertThrows(WebTlsUnavailableException::class.java) { WebTlsStore(tlsFile(), busy).loadOrCreate() }

        assertArrayEquals("the sealed file is left alone", sealed, tlsFile().readBytes())
        assertEquals("nothing was put aside", listOf("web_tls.enc"), temporary.root.list()!!.sorted())
        assertEquals(
            "it opens again once the keystore answers",
            first.fingerprint,
            WebTlsStore(tlsFile(), SecretKeyProvider { key }).loadOrCreate().fingerprint,
        )
    }

    @Test
    fun `a certificate whose key is really gone is put aside and replaced`() {
        val first = WebTlsStore(tlsFile(), SecretKeyProvider { key }).loadOrCreate()
        val otherKey = newKey()

        val replaced = WebTlsStore(tlsFile(), SecretKeyProvider { otherKey }).loadOrCreate()

        assertNotEquals(first.fingerprint, replaced.fingerprint)
        assertTrue(temporary.root.list()!!.any { it.startsWith("web_tls.enc.unreadable-") })
        assertEquals(replaced.fingerprint, WebTlsStore(tlsFile(), SecretKeyProvider { otherKey }).loadOrCreate().fingerprint)
    }

    @Test
    fun `an expired certificate is replaced`() {
        val day = 24L * 60 * 60 * 1000
        val madeAt = Instant.parse("2026-12-07T10:00:00Z").toEpochMilli()
        val first = WebTlsStore(tlsFile(), SecretKeyProvider { key }) { madeAt }.loadOrCreate()

        val stillValid = WebTlsStore(tlsFile(), SecretKeyProvider { key }) { madeAt + 3000 * day }.loadOrCreate()
        val afterExpiry = WebTlsStore(tlsFile(), SecretKeyProvider { key }) { madeAt + 3651 * day }.loadOrCreate()

        assertEquals(first.fingerprint, stillValid.fingerprint)
        assertNotEquals(first.fingerprint, afterExpiry.fingerprint)
    }

    @Test
    fun `a browser reaches the server through TLS and the server learns who it is`() {
        withFront { identity, front ->
            val socket = clientTrusting(identity).socketFactory.createSocket("127.0.0.1", front.port) as SSLSocket
            socket.use { tls ->
                tls.soTimeout = 10_000
                tls.startHandshake()
                assertTrue(tls.session.protocol, tls.session.protocol in setOf("TLSv1.2", "TLSv1.3"))
                assertArrayEquals(
                    "the phone presents its own certificate",
                    identity.certificate.encoded,
                    tls.session.peerCertificates.first().encoded,
                )
                tls.outputStream.write("GET /whoami HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".toByteArray())
                tls.outputStream.flush()
                val reply = readReply(tls.inputStream)
                assertTrue(reply, reply.startsWith("HTTP/1.1 200"))
                assertTrue("the server is told the real client: $reply", reply.endsWith("\r\n\r\n127.0.0.1"))
            }
            assertEquals("a connection the front never made shares one key", UNKNOWN_WEB_CLIENT, webClientKey(front, 1))
            assertEquals(UNKNOWN_WEB_CLIENT, webClientKey(null, 1))
        }
    }

    @Test
    fun `plain http on the wifi port gets no answer`() {
        withFront { _, front ->
            Socket().use { plain ->
                plain.connect(InetSocketAddress("127.0.0.1", front.port), 5_000)
                plain.soTimeout = 10_000
                plain.getOutputStream().write("GET /whoami HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray())
                plain.getOutputStream().flush()
                val answer = String(readUntilClosed(plain.getInputStream()), Charsets.ISO_8859_1)
                assertFalse(answer, answer.startsWith("HTTP/"))
                assertFalse(answer, answer.contains("127.0.0.1"))
            }
        }
    }

    @Test
    fun `a client that never finishes its handshake is dropped`() {
        withFront(handshakeTimeoutMillis = 300) { _, front ->
            Socket().use { silent ->
                silent.connect(InetSocketAddress("127.0.0.1", front.port), 5_000)
                silent.soTimeout = 10_000
                val started = System.nanoTime()
                readUntilClosed(silent.getInputStream())
                assertTrue("dropped by the front, not by this test's own limit", System.nanoTime() - started < 8_000_000_000L)
            }
        }
    }

    @Test
    fun `connections over the limit are refused while the others are served`() {
        withFront(maxConnections = 1) { _, front ->
            Socket().use { first ->
                first.connect(InetSocketAddress("127.0.0.1", front.port), 5_000)
                Socket().use { second ->
                    second.connect(InetSocketAddress("127.0.0.1", front.port), 5_000)
                    second.soTimeout = 10_000
                    val started = System.nanoTime()
                    readUntilClosed(second.getInputStream())
                    assertTrue("the second is closed at once", System.nanoTime() - started < 8_000_000_000L)
                }
                first.soTimeout = 300
                assertThrows("the first is still waited on", SocketTimeoutException::class.java) {
                    first.getInputStream().read()
                }
            }
        }
    }

    @Test
    fun `the session cookie is marked Secure only when served over https`() {
        assertTrue(webSessionCookieFlags(secure = true).endsWith("; Secure"))
        assertFalse(webSessionCookieFlags(secure = false).contains("Secure"))
        for (secure in listOf(true, false)) {
            val flags = webSessionCookieFlags(secure)
            assertTrue(flags, flags.contains("; HttpOnly"))
            assertTrue(flags, flags.contains("; SameSite=Strict"))
        }
    }

    /** A loopback server answering /whoami with what the front recorded, behind a real front. */
    private fun withFront(
        maxConnections: Int = 64,
        handshakeTimeoutMillis: Int = 10_000,
        block: (WebTlsIdentity, WebTlsFront) -> Unit,
    ): Unit = runBlocking {
        val identity = WebTlsStore(tlsFile(), SecretKeyProvider { key }).loadOrCreate()
        val frontRef = AtomicReference<WebTlsFront?>()
        val server = startWebServer(port = 0, host = "127.0.0.1") {
            routing {
                get("/whoami") {
                    call.respondText(frontRef.get()?.clientAddress(call.request.local.remotePort) ?: "not recorded")
                }
            }
        }.start(wait = false)
        try {
            val upstreamPort = server.engine.resolvedConnectors().first().port
            val front = WebTlsFront(
                sslContext = identity.sslContext(),
                host = "127.0.0.1",
                port = 0,
                upstreamPort = upstreamPort,
                maxConnections = maxConnections,
                handshakeTimeoutMillis = handshakeTimeoutMillis,
            ).start()
            frontRef.set(front)
            try {
                block(identity, front)
            } finally {
                front.close()
            }
        } finally {
            server.stop(200, 500)
        }
    }

    /** A browser that has accepted exactly this certificate. */
    private fun clientTrusting(identity: WebTlsIdentity): SSLContext {
        val trusted = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("axon", identity.certificate)
        }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trusted) }
        return SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
    }

    private fun readReply(input: InputStream): String {
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) {
            val next = input.read()
            if (next < 0) break
            head.append(next.toChar())
        }
        val length = Regex("(?i)content-length: *(\\d+)").find(head)?.groupValues?.get(1)?.toInt()
            ?: return head.toString() + String(readUntilClosed(input), Charsets.UTF_8)
        val body = ByteArray(length)
        var read = 0
        while (read < length) {
            val count = input.read(body, read, length - read)
            if (count < 0) break
            read += count
        }
        return head.toString() + String(body, 0, read, Charsets.UTF_8)
    }

    private fun readUntilClosed(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(1024)
        try {
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                out.write(buffer, 0, count)
            }
        } catch (e: SocketException) {
            // The front may reset the connection instead of closing it: either way it ended.
        }
        return out.toByteArray()
    }

    private fun ByteArray.containsRun(run: ByteArray): Boolean =
        (0..size - run.size).any { start -> run.indices.all { this[start + it] == run[it] } }
}
