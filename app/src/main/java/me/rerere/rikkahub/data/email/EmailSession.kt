package me.rerere.rikkahub.data.email

import jakarta.mail.AuthenticationFailedException
import jakarta.mail.MessagingException
import jakarta.mail.Session
import jakarta.mail.Store
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertificateException
import java.util.Properties
import javax.net.ssl.SSLException

/** The mail session's properties: read-only, bounded and never traced. */
internal object EmailSession {
    const val TIMEOUT_MS = 20_000

    fun protocolOf(security: EmailSecurity): String = if (security == EmailSecurity.TLS) "imaps" else "imap"

    /**
     * What every read sets, for [protocol]: messages are fetched with BODY.PEEK (`peek`), every
     * connect and read gives up after [TIMEOUT_MS], one connection, no SASL, and no protocol trace
     * (`mail.debug` off), so the login never reaches a log.
     */
    fun readOnlyProperties(protocol: String, host: String, port: Int): Properties = Properties().apply {
        val p = "mail.$protocol"
        setProperty("mail.store.protocol", protocol)
        setProperty("$p.host", host)
        setProperty("$p.port", port.toString())
        setProperty("$p.connectiontimeout", TIMEOUT_MS.toString())
        setProperty("$p.timeout", TIMEOUT_MS.toString())
        setProperty("$p.peek", "true")
        setProperty("$p.connectionpoolsize", "1")
        setProperty("$p.sasl.enable", "false")
        setProperty("mail.debug", "false")
        setProperty("mail.debug.auth", "false")
    }

    /**
     * [readOnlyProperties] plus TLS: the server's certificate must name the account's host
     * (`checkserveridentity`), and STARTTLS is required, never optional, so a server (or someone in
     * between) that offers no TLS gets no login.
     */
    fun properties(info: EmailAccountInfo): Properties {
        val protocol = protocolOf(info.security)
        return readOnlyProperties(protocol, info.host, info.port).apply {
            val p = "mail.$protocol"
            setProperty("$p.ssl.checkserveridentity", "true")
            if (info.security == EmailSecurity.STARTTLS) {
                setProperty("$p.starttls.enable", "true")
                setProperty("$p.starttls.required", "true")
            } else {
                setProperty("$p.ssl.enable", "true")
            }
        }
    }

    fun session(properties: Properties): Session = Session.getInstance(properties).also { it.debug = false }

    /** A store for [protocol] with [properties], logged in. */
    fun connect(properties: Properties, protocol: String, host: String, port: Int, user: String, password: String): Store =
        session(properties).getStore(protocol).apply { connect(host, port, user, password) }
}

/** Why a connection or a read failed: in his words on the Email page, as a code for the tools. */
enum class EmailFailure(val code: String) {
    WRONG_PASSWORD("wrong_app_password"),
    IMAP_OFF("imap_off"),
    TLS("tls_problem"),
    UNREACHABLE("server_unreachable"),
    FAILED("mail_error"),
}

/** [failure] as one of [EmailFailure], never the exception's text (the server wrote it). */
internal fun classifyEmailFailure(failure: Throwable): EmailFailure {
    val chain = generateSequence(failure) { it.cause.takeIf { cause -> cause !== it } }.take(10).toList()
    if (chain.any { it is AuthenticationFailedException }) {
        val text = chain.joinToString(" ") { it.message.orEmpty() }.lowercase()
        // Gmail: "Your account is not enabled for IMAP use"; others say IMAP access is disabled.
        val imapOff = "imap" in text && ("not enabled" in text || "disabled" in text)
        return if (imapOff) EmailFailure.IMAP_OFF else EmailFailure.WRONG_PASSWORD
    }
    if (chain.any { it is SSLException || it is CertificateException }) return EmailFailure.TLS
    if (chain.any { it is MessagingException && it.message.orEmpty().contains("STARTTLS", ignoreCase = true) }) return EmailFailure.TLS
    if (chain.any { it is UnknownHostException || it is ConnectException || it is NoRouteToHostException || it is SocketTimeoutException }) {
        return EmailFailure.UNREACHABLE
    }
    return EmailFailure.FAILED
}
