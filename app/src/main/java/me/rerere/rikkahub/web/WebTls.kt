package me.rerere.rikkahub.web

import android.content.Context
import android.os.SystemClock
import android.util.Log
import me.rerere.rikkahub.data.datastore.secure.AndroidKeystoreSecretKeyProvider
import me.rerere.rikkahub.data.datastore.secure.PrefsFileCipher
import me.rerere.rikkahub.data.datastore.secure.SecretKeyProvider
import me.rerere.rikkahub.data.datastore.secure.StoreUnavailableException
import me.rerere.rikkahub.data.security.CredentialFile
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

private const val TAG = "WebTls"

/** Sealed key and certificate, in no_backup: no backup, export or file route ever carries it. */
private const val WEB_TLS_FILE = "web_tls.enc"
private const val WEB_TLS_FORMAT = 1
internal const val WEB_TLS_COMMON_NAME = "Axon Agent"
private const val WEB_TLS_VALID_DAYS = 3650L
private const val WEB_TLS_KEY_ALIAS = "axon-web"

private const val WEB_TLS_MAX_CONNECTIONS = 64
private const val WEB_TLS_HANDSHAKE_TIMEOUT_MS = 10_000
private const val WEB_TLS_UPSTREAM_HOST = "127.0.0.1"
private const val WEB_TLS_UPSTREAM_CONNECT_MS = 5_000
private const val WEB_TLS_ACCEPT_BACKLOG = 50
private const val WEB_TLS_ACCEPT_RETRY_MS = 100L
private const val WEB_TLS_PUMP_BYTES = 16 * 1024
private val WEB_TLS_PROTOCOLS = setOf("TLSv1.2", "TLSv1.3")

/** The throttle key shared by every call whose real client is not known. */
internal const val UNKNOWN_WEB_CLIENT = "unknown"

private const val OID_ECDSA_SHA256 = "1.2.840.10045.4.3.2"
private const val OID_COMMON_NAME = "2.5.4.3"
private const val OID_EXTENDED_KEY_USAGE = "2.5.29.37"
private const val OID_SERVER_AUTH = "1.3.6.1.5.5.7.3.1"

/** The web server's TLS key and its self-signed certificate. */
internal class WebTlsIdentity(val privateKey: PrivateKey, val certificate: X509Certificate) {
    /** SHA-256 of the certificate as browsers show it: upper-case hex pairs joined by colons. */
    val fingerprint: String = formatFingerprint(MessageDigest.getInstance("SHA-256").digest(certificate.encoded))

    /** A server-side TLS context that presents this certificate. */
    fun sslContext(): SSLContext {
        // Only an in-memory store to hand the key to the platform's key manager; never written.
        val password = UUID.randomUUID().toString().toCharArray()
        val store = KeyStore.getInstance("PKCS12").apply { load(null, null) }
        store.setKeyEntry(WEB_TLS_KEY_ALIAS, privateKey, password, arrayOf(certificate))
        val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            .apply { init(store, password) }
            .keyManagers
        password.fill('\u0000')
        return SSLContext.getInstance("TLS").apply { init(keyManagers, null, null) }
    }
}

/** Upper-case hex pairs joined by colons, without the locale's help. */
internal fun formatFingerprint(digest: ByteArray): String {
    val hex = "0123456789ABCDEF"
    return digest.joinToString(":") { byte ->
        val value = byte.toInt() and 0xFF
        "${hex[value ushr 4]}${hex[value and 0x0F]}"
    }
}

/** The key the login throttle counts a call under: its real client, or one shared key when unknown. */
internal fun webClientKey(front: WebTlsFront?, upstreamPort: Int): String =
    front?.clientAddress(upstreamPort) ?: UNKNOWN_WEB_CLIENT

/** The keystore could not open the stored certificate right now; nothing about it is lost. */
internal class WebTlsUnavailableException(cause: Throwable) :
    IOException("the web server's certificate cannot be opened right now", cause)

/**
 * Makes the key and certificate the first time and reads the same ones back on every later start,
 * so the fingerprint he checked once stays valid. Sealed like the safe-backup passphrase: device
 * key, `no_backup`. A keystore that cannot answer right now is an error, never a new certificate;
 * a file whose key is really gone is moved aside and replaced.
 */
internal class WebTlsStore(
    private val file: File,
    private val keys: SecretKeyProvider,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    constructor(context: Context) : this(File(context.noBackupFilesDir, WEB_TLS_FILE), AndroidKeystoreSecretKeyProvider)

    private val credential = CredentialFile(file)

    private sealed interface Stored {
        data object Missing : Stored
        class Unavailable(val cause: Exception) : Stored
        class Found(val identity: WebTlsIdentity) : Stored
    }

    @Synchronized
    fun loadOrCreate(): WebTlsIdentity {
        val existed = file.exists()
        when (val stored = credential.read(decode = this::decode, empty = { Stored.Missing })) {
            is Stored.Unavailable -> throw WebTlsUnavailableException(stored.cause)
            is Stored.Found -> {
                if (stored.identity.certificate.notAfter.time > clock()) return stored.identity
                Log.i(TAG, "the web certificate has expired; making a new one")
            }
            Stored.Missing -> if (existed) Log.w(TAG, "the stored web certificate could not be opened; making a new one")
        }
        val identity = createWebTlsIdentity(Instant.ofEpochMilli(clock()))
        save(identity)
        Log.i(TAG, "made the web certificate ${identity.fingerprint}")
        return identity
    }

    private fun save(identity: WebTlsIdentity) {
        val key = identity.privateKey.encoded
        val certificate = identity.certificate.encoded
        val payload = ByteBuffer.allocate(12 + key.size + certificate.size)
            .putInt(WEB_TLS_FORMAT)
            .putInt(key.size).put(key)
            .putInt(certificate.size).put(certificate)
            .array()
        try {
            credential.write(PrefsFileCipher.wrap(payload, keys))
        } finally {
            key.fill(0)
            payload.fill(0)
        }
    }

    private fun decode(bytes: ByteArray): Stored {
        check(PrefsFileCipher.isWrapped(bytes)) { "the web certificate file is not sealed" }
        val plain = try {
            PrefsFileCipher.unwrap(bytes, keys)
        } catch (e: StoreUnavailableException) {
            Log.w(TAG, "the keystore cannot open the web certificate right now", e)
            return Stored.Unavailable(e)
        }
        try {
            val buffer = ByteBuffer.wrap(plain)
            check(buffer.getInt() == WEB_TLS_FORMAT) { "unknown web certificate format" }
            val key = ByteArray(sectionLength(buffer)).also { buffer.get(it) }
            val certificate = ByteArray(sectionLength(buffer)).also { buffer.get(it) }
            try {
                val privateKey = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(key))
                val parsed = CertificateFactory.getInstance("X.509")
                    .generateCertificate(ByteArrayInputStream(certificate)) as X509Certificate
                return Stored.Found(WebTlsIdentity(privateKey, parsed))
            } finally {
                key.fill(0)
            }
        } finally {
            plain.fill(0)
        }
    }

    private fun sectionLength(buffer: ByteBuffer): Int {
        val length = buffer.getInt()
        check(length in 1..buffer.remaining()) { "the web certificate file is damaged" }
        return length
    }
}

/**
 * A new EC P-256 key and a self-signed X.509 v3 certificate for it: CN=Axon Agent, valid ten
 * years, SHA256withECDSA, marked for server use and not as a CA (a CA certificate on a server is
 * an error Firefox will not let him click through).
 */
internal fun createWebTlsIdentity(now: Instant = Instant.now(), random: SecureRandom = SecureRandom()): WebTlsIdentity {
    val pair = KeyPairGenerator.getInstance("EC")
        .apply { initialize(ECGenParameterSpec("secp256r1"), random) }
        .generateKeyPair()
    val name = Der.sequence(Der.set(Der.sequence(Der.oid(OID_COMMON_NAME), Der.utf8(WEB_TLS_COMMON_NAME))))
    val algorithm = Der.sequence(Der.oid(OID_ECDSA_SHA256))
    val serial = BigInteger(1, ByteArray(16).also { random.nextBytes(it) }).setBit(0)
    val tbs = Der.sequence(
        Der.explicit(0, Der.integer(BigInteger.valueOf(2))),
        Der.integer(serial),
        algorithm,
        name,
        Der.sequence(
            Der.time(now.minus(Duration.ofDays(1))),
            Der.time(now.plus(Duration.ofDays(WEB_TLS_VALID_DAYS))),
        ),
        name,
        pair.public.encoded,
        Der.explicit(
            3,
            Der.sequence(
                Der.sequence(Der.oid(OID_EXTENDED_KEY_USAGE), Der.octetString(Der.sequence(Der.oid(OID_SERVER_AUTH)))),
            ),
        ),
    )
    val signature = Signature.getInstance("SHA256withECDSA").run {
        initSign(pair.private)
        update(tbs)
        sign()
    }
    val encoded = Der.sequence(tbs, algorithm, Der.bitString(signature))
    val certificate = CertificateFactory.getInstance("X.509")
        .generateCertificate(ByteArrayInputStream(encoded)) as X509Certificate
    certificate.verify(pair.public)
    return WebTlsIdentity(pair.private, certificate)
}

/** The few DER shapes a certificate needs. */
private object Der {
    fun sequence(vararg parts: ByteArray): ByteArray = tlv(0x30, concat(parts))
    fun set(vararg parts: ByteArray): ByteArray = tlv(0x31, concat(parts))
    fun explicit(tagNumber: Int, content: ByteArray): ByteArray = tlv(0xA0 or tagNumber, content)
    fun integer(value: BigInteger): ByteArray = tlv(0x02, value.toByteArray())
    fun utf8(text: String): ByteArray = tlv(0x0C, text.toByteArray(Charsets.UTF_8))
    fun octetString(content: ByteArray): ByteArray = tlv(0x04, content)
    fun bitString(content: ByteArray): ByteArray = tlv(0x03, byteArrayOf(0) + content)

    fun oid(dotted: String): ByteArray {
        val arcs = dotted.split('.').map { it.toLong() }
        val out = ByteArrayOutputStream()
        base128(out, arcs[0] * 40 + arcs[1])
        arcs.drop(2).forEach { base128(out, it) }
        return tlv(0x06, out.toByteArray())
    }

    /** UTCTime up to 2049, GeneralizedTime after, as RFC 5280 asks. */
    fun time(instant: Instant): ByteArray {
        val at = instant.atOffset(ZoneOffset.UTC)
        fun two(value: Int) = value.toString().padStart(2, '0')
        val rest = two(at.monthValue) + two(at.dayOfMonth) + two(at.hour) + two(at.minute) + two(at.second) + "Z"
        return if (at.year in 1950..2049) {
            tlv(0x17, (two(at.year % 100) + rest).toByteArray(Charsets.US_ASCII))
        } else {
            tlv(0x18, (at.year.toString().padStart(4, '0') + rest).toByteArray(Charsets.US_ASCII))
        }
    }

    private fun base128(out: ByteArrayOutputStream, value: Long) {
        val groups = ArrayList<Int>()
        var rest = value
        do {
            groups += (rest and 0x7F).toInt()
            rest = rest ushr 7
        } while (rest > 0)
        for (index in groups.indices.reversed()) {
            out.write(if (index > 0) groups[index] or 0x80 else groups[index])
        }
    }

    private fun tlv(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(content.size + 6)
        out.write(tag)
        if (content.size < 0x80) {
            out.write(content.size)
        } else {
            val digits = ArrayList<Int>()
            var rest = content.size
            while (rest > 0) {
                digits.add(0, rest and 0xFF)
                rest = rest ushr 8
            }
            out.write(0x80 or digits.size)
            digits.forEach { out.write(it) }
        }
        out.write(content)
        return out.toByteArray()
    }

    private fun concat(parts: Array<out ByteArray>): ByteArray {
        val out = ByteArrayOutputStream(parts.sumOf { it.size })
        parts.forEach { out.write(it) }
        return out.toByteArray()
    }
}

/**
 * The encrypted front door of Wi-Fi mode. Ktor's CIO engine cannot serve HTTPS, so it listens on
 * 127.0.0.1 only and this TLS socket on the Wi-Fi address pipes each connection to it: TLS 1.2 or
 * 1.3 only, a handshake must finish within ten seconds, at most 64 connections at once, two
 * daemon threads per connection. Plain HTTP on the Wi-Fi port gets no answer.
 *
 * The server sees every call coming from 127.0.0.1, so the front remembers which real client
 * each of its upstream connections carries ([clientAddress]), for the login throttle.
 */
internal class WebTlsFront(
    sslContext: SSLContext,
    host: String,
    port: Int,
    private val upstreamPort: Int,
    private val maxConnections: Int = WEB_TLS_MAX_CONNECTIONS,
    private val handshakeTimeoutMillis: Int = WEB_TLS_HANDSHAKE_TIMEOUT_MS,
) : Closeable {
    private val server: SSLServerSocket = bindTlsServerSocket(sslContext, host, port)
    private val sockets: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
    private val clients = ConcurrentHashMap<Int, String>()
    private val open = AtomicInteger()

    @Volatile
    private var closed = false

    /** The port the front listens on (the one asked for, or the one picked for port 0). */
    val port: Int get() = server.localPort

    fun start(): WebTlsFront {
        thread(name = "web-tls-accept", isDaemon = true) { acceptLoop() }
        return this
    }

    /** The real client address behind the upstream connection whose local port is [upstreamLocalPort]. */
    fun clientAddress(upstreamLocalPort: Int): String? = clients[upstreamLocalPort]

    override fun close() {
        closed = true
        closeQuietly(server)
        sockets.forEach { closeQuietly(it) }
        sockets.clear()
        clients.clear()
    }

    private fun acceptLoop() {
        while (!closed) {
            val client = try {
                server.accept()
            } catch (e: Exception) {
                if (closed) break
                Log.w(TAG, "the web TLS front could not accept a connection", e)
                SystemClock.sleep(WEB_TLS_ACCEPT_RETRY_MS)
                continue
            }
            if (open.incrementAndGet() > maxConnections) {
                open.decrementAndGet()
                Log.w(TAG, "the web TLS front is full ($maxConnections connections); one refused")
                closeQuietly(client)
                continue
            }
            sockets += client
            if (closed) closeQuietly(client)
            thread(name = "web-tls-in", isDaemon = true) { serve(client as SSLSocket) }
        }
    }

    private fun serve(client: SSLSocket) {
        var upstream: Socket? = null
        var upstreamLocalPort = -1
        try {
            client.soTimeout = handshakeTimeoutMillis
            client.startHandshake()
            client.soTimeout = 0
            // Streamed replies are many small writes: send each at once, not after the last ack.
            client.tcpNoDelay = true
            val address = client.inetAddress?.hostAddress ?: UNKNOWN_WEB_CLIENT
            val socket = Socket()
            upstream = socket
            sockets += socket
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(InetAddress.getByName(WEB_TLS_UPSTREAM_HOST), upstreamPort), WEB_TLS_UPSTREAM_CONNECT_MS)
            // Recorded before a single byte goes up, so the server can never ask too early.
            upstreamLocalPort = socket.localPort
            clients[upstreamLocalPort] = address
            thread(name = "web-tls-out", isDaemon = true) {
                try {
                    pump(socket.getInputStream(), client.getOutputStream())
                } catch (e: Exception) {
                    Log.d(TAG, "web TLS reply stream ended: ${e.javaClass.simpleName}")
                } finally {
                    // Wakes the reading side below, which forgets the client before its port is freed.
                    closeQuietly(client)
                }
            }
            pump(client.getInputStream(), socket.getOutputStream())
        } catch (e: Exception) {
            // Plain HTTP on this port, a scanner or a browser that went away ends here.
            Log.d(TAG, "web TLS connection ended: ${e.javaClass.simpleName}")
        } finally {
            if (upstreamLocalPort >= 0) clients.remove(upstreamLocalPort)
            upstream?.let { socket ->
                sockets.remove(socket)
                closeQuietly(socket)
            }
            sockets.remove(client)
            closeQuietly(client)
            open.decrementAndGet()
        }
    }

    private fun pump(from: InputStream, to: OutputStream) {
        val buffer = ByteArray(WEB_TLS_PUMP_BYTES)
        while (true) {
            val read = from.read(buffer)
            if (read < 0) return
            to.write(buffer, 0, read)
            to.flush()
        }
    }
}

private fun bindTlsServerSocket(sslContext: SSLContext, host: String, port: Int): SSLServerSocket {
    val socket = sslContext.serverSocketFactory
        .createServerSocket(port, WEB_TLS_ACCEPT_BACKLOG, InetAddress.getByName(host)) as SSLServerSocket
    val protocols = socket.supportedProtocols.filter { it in WEB_TLS_PROTOCOLS }
    if (protocols.isEmpty()) {
        closeQuietly(socket)
        throw IOException("this phone offers neither TLS 1.2 nor TLS 1.3")
    }
    socket.enabledProtocols = protocols.toTypedArray()
    return socket
}

private fun closeQuietly(closeable: Closeable) {
    try {
        closeable.close()
    } catch (e: Exception) {
        Log.d(TAG, "a web TLS socket did not close cleanly: ${e.javaClass.simpleName}")
    }
}
