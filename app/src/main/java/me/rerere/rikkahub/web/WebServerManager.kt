package me.rerere.rikkahub.web

import android.content.Context
import android.util.Log
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.webserver.startWebServer
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket

/** Shown as the server's name; nothing advertises it on the network any more. */
const val DEFAULT_SERVICE_NAME = "axon"

private const val TAG = "WebServerManager"
private const val HOST_LOOPBACK = "127.0.0.1"
private const val WEB_LOGIN_FAILURES_NOTIFICATION_ID = 2011

data class WebServerState(
    val isRunning: Boolean = false,
    val isLoading: Boolean = false,
    val port: Int = 8080,
    val serviceName: String = DEFAULT_SERVICE_NAME,
    val localhostOnly: Boolean = false,
    val hostname: String? = null,
    val address: String? = null,
    val error: String? = null,
    /** SHA-256 of the certificate Wi-Fi mode presents, colon-separated hex; null in localhost-only mode. */
    val tlsFingerprint: String? = null,
    /** Wi-Fi mode is on but the phone has no Wi-Fi: the server starts by itself when it gets one. */
    val waitingForWifi: Boolean = false,
    // Identifies which start() attempt produced this state. StateFlow only keeps the
    // latest value, so a collector sharing a dispatcher with the writer can miss an
    // intermediate emission entirely (see WebServerService.shouldStopOnError); comparing
    // this id against the one seen at subscribe time still detects a genuinely new
    // attempt even when that happens.
    val startId: Long = 0
)

/**
 * Where the server listens. LAN mode used to listen on every interface (0.0.0.0), mobile data and
 * VPNs included, and a phone's mobile-data IPv6 address can be reachable from the internet; it now
 * listens on the phone's Wi-Fi address only. Null when LAN mode has no Wi-Fi to listen on.
 * In LAN mode that address is the TLS front's ([WebTlsFront]); the server itself stays on loopback.
 */
internal fun webServerHost(localhostOnly: Boolean, lanAddress: String?): String? =
    if (localhostOnly) HOST_LOOPBACK else lanAddress

/**
 * Wi-Fi mode answers everyone on the network, and the sign-in throttle only slows guessing down:
 * a password shorter than this does not start it. Localhost-only mode has no minimum.
 */
internal const val WEB_WIFI_MIN_PASSWORD_LENGTH = 12

internal fun wifiModePasswordTooShort(localhostOnly: Boolean, password: String): Boolean =
    !localhostOnly && password.length < WEB_WIFI_MIN_PASSWORD_LENGTH

/** Interface names of Wi-Fi (client or hotspot) and Ethernet; never mobile data or a VPN. */
private val LAN_INTERFACE = Regex("^(wlan|swlan|ap|softap|eth).*")

/** The phone's private IPv4 address on Wi-Fi (or its hotspot, or Ethernet), or null. */
internal fun lanIpv4Address(): String? = try {
    NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        .filter { it.isUp && !it.isLoopback && LAN_INTERFACE.matches(it.name) }
        .sortedBy { if (it.name.startsWith("wlan")) 0 else 1 }
        .firstNotNullOfOrNull { iface ->
            iface.inetAddresses.toList().firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
        }
} catch (e: Exception) {
    Log.w(TAG, "network interfaces could not be read", e)
    null
}

class WebServerManager(
    private val context: Context,
    private val appScope: AppScope,
    private val chatService: ChatService,
    private val conversationRepo: ConversationRepository,
    private val folderRepo: FolderRepository,
    private val settingsStore: SettingsStore,
    private val filesManager: FilesManager,
    private val webSessions: WebSessions,
    /** Crew: the board a running crew task's card lists in the browser. */
    private val roomTaskStore: me.rerere.rikkahub.room.RoomTaskStore,
    /** The phone's Wi-Fi address; tests pass their own network. */
    private val wifiAddress: () -> String? = ::lanIpv4Address,
) {
    private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null

    // Wi-Fi mode only: the TLS socket on the Wi-Fi address in front of the loopback server.
    @Volatile private var tlsFront: WebTlsFront? = null

    private val tlsStore by lazy { WebTlsStore(context) }

    private val _state = MutableStateFlow(WebServerState())
    val state: StateFlow<WebServerState> = _state.asStateFlow()

    private var nextStartId = 0L

    // LAN mode: restarts the server on the new address when Wi-Fi changes it.
    private var addressWatch: android.net.ConnectivityManager.NetworkCallback? = null
    @Volatile private var watchedAddress: String? = null

    fun start(
        port: Int = 8080,
        serviceName: String = DEFAULT_SERVICE_NAME,
        localhostOnly: Boolean = false
    ) {
        if (server != null) {
            Log.w(TAG, "Server already running")
            return
        }

        // Assigned synchronously (before the async body below runs) so a caller that reads
        // state.value.startId right before calling start() gets a baseline that's guaranteed
        // to differ from every state this attempt writes, regardless of coroutine scheduling.
        val startId = ++nextStartId

        appScope.launch {
            startInternal(startId, port, serviceName, localhostOnly)
        }
    }

    /**
     * The start body, extracted so [restart] can run stop+start in
     * ONE coroutine (the old stop();start() pair raced: stop nulled the server inside its
     * own coroutine, so start()'s guard read the stale non-null server, skipped the
     * start, and the pending stop then left the server down).
     */
    private suspend fun startInternal(
        startId: Long,
        port: Int,
        serviceName: String,
        localhostOnly: Boolean,
    ) {
            // 仅本机模式绑定回环地址
            val lanAddress = if (localhostOnly) null else wifiAddress()
            val host = webServerHost(localhostOnly, lanAddress)
            val baseState = WebServerState(
                port = port,
                serviceName = serviceName,
                localhostOnly = localhostOnly,
                startId = startId
            )
            try {
                _state.value = _state.value.copy(isLoading = true, startId = startId)
                if (!localhostOnly &&
                    wifiModePasswordTooShort(localhostOnly, settingsStore.settingsFlowRaw.first().webServerAccessPassword)
                ) {
                    Log.w(TAG, "Wi-Fi mode refused: the access password is too short")
                    _state.value = baseState.copy(error = context.getString(me.rerere.rikkahub.R.string.web_password_too_short))
                    return
                }
                if (host == null) {
                    // A Wi-Fi drop or a roam used to end the server until he opened the app again.
                    // It now waits: the watch stays on and starts it when Wi-Fi comes back.
                    Log.w(TAG, "LAN mode without Wi-Fi: waiting for it")
                    _state.value = baseState.copy(
                        error = context.getString(me.rerere.rikkahub.R.string.web_server_no_wifi),
                        waitingForWifi = true,
                    )
                    watchAddress(null)
                    return
                }
                Log.i(TAG, "Starting web server on $host:$port")
                if (!isPortAvailable(port)) {
                    Log.w(TAG, "Port $port is already in use")
                    _state.value = baseState.copy(error = "Port $port is already in use")
                    return
                }
                // Sign tokens with a salted key from the first start, not only after a revoke.
                runCatching { ensureWebAuthSalt(context.filesDir) }
                    .onFailure { Log.w(TAG, "web auth salt could not be created", it) }
                if (localhostOnly) {
                    server = startWebServer(port = port, host = host) {
                        configureWebApi(
                            context, chatService, conversationRepo, folderRepo, settingsStore, filesManager, webSessions, roomTaskStore,
                            onManyLoginFailures = ::notifyLoginFailures,
                        )
                    }.start(wait = false)
                    _state.value = baseState.copy(isRunning = true, address = lanAddress)
                } else {
                    // Wi-Fi mode is HTTPS: the server listens on a loopback port of its own and
                    // the TLS front on the Wi-Fi address and his port pipes every connection to it.
                    val identity = withContext(Dispatchers.IO) { tlsStore.loadOrCreate() }
                    val started = startWebServer(port = 0, host = HOST_LOOPBACK) {
                        configureWebApi(
                            context, chatService, conversationRepo, folderRepo, settingsStore, filesManager, webSessions, roomTaskStore,
                            secureCookies = true,
                            clientAddress = { call -> webClientKey(tlsFront, call.request.local.remotePort) },
                            onManyLoginFailures = ::notifyLoginFailures,
                        )
                    }.start(wait = false)
                    server = started
                    val upstreamPort = started.engine.resolvedConnectors().first().port
                    tlsFront = withContext(Dispatchers.IO) {
                        WebTlsFront(identity.sslContext(), host, port, upstreamPort).start()
                    }
                    _state.value = baseState.copy(isRunning = true, address = lanAddress, tlsFingerprint = identity.fingerprint)
                }
                if (lanAddress != null) watchAddress(lanAddress)
                // LAN mode deliberately does not announce itself (no mDNS): the address is
                // shown on the settings page, and nothing on the network learns the app is there.
                Log.i(TAG, "Web server started successfully on $host:$port")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start web server", e)
                // Never leave half of Wi-Fi mode running: the loopback server without its front.
                closeTlsFront()
                server?.let { halfStarted ->
                    try {
                        halfStarted.stop(0, 500)
                    } catch (stopError: Exception) {
                        Log.w(TAG, "the half-started web server did not stop cleanly", stopError)
                    }
                }
                server = null
                val message = if (e is WebTlsUnavailableException) {
                    context.getString(me.rerere.rikkahub.R.string.web_tls_unavailable)
                } else {
                    e.message
                }
                _state.value = baseState.copy(error = message)
            }
    }

    /** Closes the TLS front (off the main thread: closing a TLS socket writes to the network). */
    private suspend fun closeTlsFront() {
        val front = tlsFront ?: return
        tlsFront = null
        withContext(Dispatchers.IO) { front.close() }
    }

    fun reportError(message: String) {
        _state.value = _state.value.copy(isRunning = false, isLoading = false, error = message, waitingForWifi = false)
    }

    /** Wrong passwords keep coming to the sign-in: say so on the phone (once an hour, see LoginThrottle). */
    private fun notifyLoginFailures() {
        try {
            me.rerere.rikkahub.utils.NotificationUtil.notify(
                context,
                me.rerere.rikkahub.WEB_SERVER_NOTIFICATION_CHANNEL_ID,
                WEB_LOGIN_FAILURES_NOTIFICATION_ID,
            ) {
                title = context.getString(me.rerere.rikkahub.R.string.web_login_failures_title)
                content = context.getString(me.rerere.rikkahub.R.string.web_login_failures_body)
                autoCancel = true
            }
        } catch (e: Exception) {
            Log.w(TAG, "sign-in failures notice not posted", e)
        }
    }

    fun stop() {
        _state.value = _state.value.copy(
            isRunning = false,
            isLoading = true,
            hostname = null,
            address = null,
            error = null,
            tlsFingerprint = null,
            waitingForWifi = false,
        )
        appScope.launch {
            stopInternal()
        }
    }

    private suspend fun stopInternal() {
            unwatchAddress()
            try {
                Log.i(TAG, "Stopping web server")
                // The front first, so no new connection reaches a server that is going away.
                closeTlsFront()
                server?.stop(1000, 2000)
                server = null
                _state.value = _state.value.copy(isLoading = false)
                Log.i(TAG, "Web server stopped")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to stop web server", e)
                _state.value = _state.value.copy(isLoading = false, error = e.message)
            }
    }

    fun restart(
        port: Int = _state.value.port,
        serviceName: String = _state.value.serviceName,
        localhostOnly: Boolean = _state.value.localhostOnly
    ) {
        // One coroutine owns the full sequence; also the only correct
        // way to apply a new port to a RUNNING server (previously a manual stop+start).
        appScope.launch {
            stopInternal()
            startInternal(++nextStartId, port, serviceName, localhostOnly)
        }
    }

    /**
     * Wi-Fi mode watches the network for as long as the server is on, running or waiting for Wi-Fi
     * ([bound] null): a new address restarts it there, losing Wi-Fi puts it back to waiting, and
     * Wi-Fi coming back starts it. Only [stop] (he turned it off) ends the watch.
     */
    private fun watchAddress(bound: String?) {
        unwatchAddress()
        watchedAddress = bound
        val connectivity = context.getSystemService(android.net.ConnectivityManager::class.java) ?: return
        val callback = object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) = recheck()
            override fun onLinkPropertiesChanged(network: android.net.Network, linkProperties: android.net.LinkProperties) = recheck()
            override fun onLost(network: android.net.Network) = recheck()

            private fun recheck() {
                val now = wifiAddress()
                if (now == watchedAddress) return
                val current = _state.value
                if (!current.isRunning && !current.waitingForWifi) return
                watchedAddress = now
                Log.i(TAG, "Wi-Fi address changed to $now: restarting the web server")
                restart()
            }
        }
        val request = android.net.NetworkRequest.Builder()
            .addTransportType(android.net.NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        runCatching { connectivity.registerNetworkCallback(request, callback) }
            .onSuccess { addressWatch = callback }
            .onFailure { Log.w(TAG, "Wi-Fi changes cannot be watched", it) }
    }

    private fun unwatchAddress() {
        val callback = addressWatch ?: return
        addressWatch = null
        val connectivity = context.getSystemService(android.net.ConnectivityManager::class.java) ?: return
        runCatching { connectivity.unregisterNetworkCallback(callback) }
            .onFailure { Log.w(TAG, "Wi-Fi watch could not be removed", it) }
    }

    private fun isPortAvailable(port: Int): Boolean {
        return try {
            ServerSocket(port).use { true }
        } catch (e: Exception) {
            false
        }
    }
}
