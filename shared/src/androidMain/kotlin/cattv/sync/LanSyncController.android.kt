package cattv.sync

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.origin
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.serialization.kotlinx.json.json
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val NSD_SERVICE_TYPE = "_cattv-lan-sync._tcp."

private fun acquireMulticastLock(appContext: Context, tag: String): WifiManager.MulticastLock? {
  return runCatching {
    val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return@runCatching null
    wm.createMulticastLock(tag).apply {
      setReferenceCounted(false)
      acquire()
    }
  }.getOrNull()
}

private fun releaseMulticastLock(lock: WifiManager.MulticastLock?) {
  if (lock == null) return
  runCatching { if (lock.isHeld) lock.release() }
}

private fun formatUrlHost(addr: InetAddress): String? {
  val raw = addr.hostAddress?.substringBefore('%')?.trim()?.takeIf { it.isNotEmpty() } ?: return null
  return if (addr is Inet6Address || ':' in raw) "[$raw]" else raw
}

private val serverJson = Json {
  ignoreUnknownKeys = true
  isLenient = true
}

private data class RunningServer(
  val engine: ApplicationEngine,
  val payload: LanSyncPayload,
  val token: String,
  val port: Int,
  val hosts: List<String>,
  val nsdManager: NsdManager,
  val registrationListener: NsdManager.RegistrationListener?,
  val multicastLock: WifiManager.MulticastLock?,
)

private object AndroidLanSyncRuntime {
  private val lock = Any()
  private var running: RunningServer? = null

  suspend fun start(context: Context, payload: LanSyncPayload, token: String): LanSyncServerInfo {
    stop()

    val appContext = context.applicationContext
    val hosts = buildHosts()

    val desiredPort = LAN_SYNC_FIXED_PORT
    val (engine, port) = runCatching { startEngine(payload = payload, token = token, port = desiredPort) to desiredPort }
      .getOrElse {
        val fallback = pickFreePort()
        startEngine(payload = payload, token = token, port = fallback) to fallback
      }

    val multicastLock = acquireMulticastLock(appContext, "CatTV-mDNS-Server")
    val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    val registrationListener = registerMdns(nsdManager = nsdManager, port = port, token = token)

    synchronized(lock) {
      running = RunningServer(
        engine = engine,
        payload = payload,
        token = token,
        port = port,
        hosts = hosts,
        nsdManager = nsdManager,
        registrationListener = registrationListener,
        multicastLock = multicastLock,
      )
    }

    return LanSyncServerInfo(port = port, hosts = hosts, token = token)
  }

  suspend fun stop() {
    val previous = synchronized(lock) { running.also { running = null } } ?: return
    runCatching {
      withContext(Dispatchers.Main) {
        previous.registrationListener?.let { listener ->
          runCatching { previous.nsdManager.unregisterService(listener) }
        }
      }
    }
    releaseMulticastLock(previous.multicastLock)
    runCatching { previous.engine.stop(250, 750) }
  }

  fun status(): LanSyncServerInfo? {
    val r = synchronized(lock) { running } ?: return null
    return LanSyncServerInfo(port = r.port, hosts = r.hosts, token = r.token)
  }

  // --- engine wiring ---
  private fun startEngine(payload: LanSyncPayload, token: String, port: Int): ApplicationEngine {
    val engine = embeddedServer(CIO, host = "0.0.0.0", port = port) {
      install(ContentNegotiation) { json(serverJson) }
      routing {
        get(LAN_SYNC_HTTP_PATH) {
          if (!checkAuth(call, token)) return@get
          call.respond(buildManifest(payload))
        }
        get(LAN_SYNC_PAYLOAD_PATH) {
          if (!checkAuth(call, token)) return@get
          call.respond(payload)
        }
      }
    }
    engine.start(wait = false)
    return engine
  }

  private suspend fun checkAuth(call: ApplicationCall, expectedToken: String): Boolean {
    val provided = call.request.queryParameters["token"].orEmpty()
    if (provided != expectedToken) {
      call.respond(HttpStatusCode.Unauthorized, "Unauthorized.")
      return false
    }

    val host = call.request.origin.remoteHost
    val ip = runCatching { InetAddress.getByName(host) }.getOrNull()
    if (ip == null || !isPrivateIp(ip)) {
      call.respond(HttpStatusCode.Forbidden, "Forbidden: non-private network.")
      return false
    }

    return true
  }

  private fun buildManifest(payload: LanSyncPayload): LanSyncManifest {
    val entries = payload.entries
    val summary = LanSyncSummary(
      followedStreamers = countJsonArray(entries["followedStreamers"]),
      followFolders = countJsonArray(entries["followFolders"]),
      followListOrder = countJsonArray(entries["followListOrder"]),
      customCategories = countJsonArray(entries["cattv_custom_categories_v1"]),
      totalBytes = entries.entries.sumOf { (k, v) -> k.length + v.length },
    )
    return LanSyncManifest(
      kind = payload.kind,
      version = payload.version,
      exportedAt = payload.exportedAt,
      source = payload.source,
      summary = summary,
    )
  }

  private fun countJsonArray(raw: String?): Int {
    if (raw.isNullOrBlank()) return 0
    return runCatching {
      val el = serverJson.parseToJsonElement(raw)
      (el as? kotlinx.serialization.json.JsonArray)?.size ?: 0
    }.getOrElse { 0 }
  }

  private fun pickFreePort(): Int {
    val socket = java.net.ServerSocket(0)
    val port = socket.localPort
    socket.close()
    return port
  }

  private fun registerMdns(nsdManager: NsdManager, port: Int, token: String): NsdManager.RegistrationListener? {
    val serviceInfo = NsdServiceInfo().apply {
      serviceName = buildInstanceName(port)
      serviceType = NSD_SERVICE_TYPE
      this.port = port
      setAttribute("kind", LAN_SYNC_KIND)
      setAttribute("ver", LAN_SYNC_VERSION.toString())
      setAttribute("path", LAN_SYNC_HTTP_PATH)
      setAttribute("token", token)
    }

    val listener = object : NsdManager.RegistrationListener {
      override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
      override fun onServiceRegistered(serviceInfo: NsdServiceInfo) = Unit
      override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) = Unit
      override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
    }

    runCatching {
      // Must be on main thread.
      android.os.Handler(android.os.Looper.getMainLooper()).post {
        runCatching { nsdManager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener) }
      }
    }
    return listener
  }

  private fun buildInstanceName(port: Int): String {
    val model = android.os.Build.MODEL?.ifBlank { null } ?: "android"
    val sanitized = model
      .lowercase(Locale.ROOT)
      .map { c -> if (c.isLetterOrDigit() || c == '-' || c == '_') c else '-' }
      .joinToString("")
    return "cattv-sync-$sanitized-$port"
  }

  private fun buildHosts(): List<String> {
    val out = ArrayList<String>()
    out.add("127.0.0.1")
    out.add("localhost")

    val ifaces = runCatching { Collections.list(NetworkInterface.getNetworkInterfaces()) }.getOrElse { emptyList() }
    for (iface in ifaces) {
      val name = iface.name?.lowercase(Locale.ROOT).orEmpty()
      val active = runCatching { iface.isUp && !iface.isLoopback && !iface.isVirtual }.getOrDefault(false)
      if (!active) continue
      // Skip VPN, cellular, and dummy interfaces so QR codes advertise the real LAN IP.
      if (name.startsWith("tun") || name.startsWith("ppp") || name.startsWith("rmnet") || name.startsWith("dummy")) {
        continue
      }
      val addrs = runCatching { Collections.list(iface.inetAddresses) }.getOrElse { emptyList() }
      for (addr in addrs) {
        if (addr is Inet4Address && !addr.isLoopbackAddress) {
          out.add(addr.hostAddress ?: continue)
        }
      }
    }
    return out.distinct().sorted()
  }

  private fun isPrivateIp(addr: InetAddress): Boolean {
    if (addr.isLoopbackAddress) return true
    if (addr is Inet4Address) {
      val bytes = addr.address
      val b0 = bytes[0].toInt() and 0xFF
      val b1 = bytes[1].toInt() and 0xFF
      // 10.0.0.0/8
      if (b0 == 10) return true
      // 172.16.0.0/12
      if (b0 == 172 && b1 in 16..31) return true
      // 192.168.0.0/16
      if (b0 == 192 && b1 == 168) return true
      // 169.254.0.0/16
      if (b0 == 169 && b1 == 254) return true
      return false
    }
    // IPv6: allow link-local, site-local, and ULA (fc00::/7).
    val bytes = addr.address
    val isUla = bytes.size == 16 && ((bytes[0].toInt() and 0xFE) == 0xFC)
    return addr.isLinkLocalAddress || addr.isSiteLocalAddress || isUla
  }
}

private class AndroidLanSyncController(
  private val appContext: Context,
) : LanSyncController {
  override suspend fun discoverPeers(timeoutMs: Long): List<LanSyncDiscoveredPeer> {
    return withContext(Dispatchers.Main) {
      val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
      val multicastLock = acquireMulticastLock(appContext, "CatTV-mDNS-Discover")
      try {
        discoverPeersInternal(nsdManager = nsdManager, timeoutMs = timeoutMs)
      } finally {
        releaseMulticastLock(multicastLock)
      }
    }
  }

  override suspend fun startServer(payload: LanSyncPayload): LanSyncServerInfo {
    return AndroidLanSyncRuntime.start(context = appContext, payload = payload, token = LAN_SYNC_DEFAULT_TOKEN)
  }

  override suspend fun stopServer() {
    AndroidLanSyncRuntime.stop()
  }

  override suspend fun serverStatus(): LanSyncServerInfo? = AndroidLanSyncRuntime.status()
}

private suspend fun resolveNsdServiceOnce(
  nsdManager: NsdManager,
  serviceInfo: NsdServiceInfo,
): NsdServiceInfo? {
  return withTimeoutOrNull(1_500L) {
    suspendCancellableCoroutine { cont ->
      val listener = object : NsdManager.ResolveListener {
        override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
          if (cont.isActive) cont.resume(null)
        }

        override fun onServiceResolved(info: NsdServiceInfo) {
          if (cont.isActive) cont.resume(info)
        }
      }
      @Suppress("DEPRECATION")
      runCatching { nsdManager.resolveService(serviceInfo, listener) }
        .onFailure { if (cont.isActive) cont.resume(null) }
    }
  }
}

private suspend fun discoverPeersInternal(nsdManager: NsdManager, timeoutMs: Long): List<LanSyncDiscoveredPeer> {
  return suspendCancellableCoroutine { cont ->
    val found = ConcurrentHashMap<String, LanSyncDiscoveredPeer>()
    val seenNames = ConcurrentHashMap.newKeySet<String>()
    val resolveMutex = Mutex()
    val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())

    val discoveryListener = object : NsdManager.DiscoveryListener {
      override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
        runCatching { nsdManager.stopServiceDiscovery(this) }
        scope.cancel()
        if (cont.isActive) cont.resumeWithException(IllegalStateException("mDNS discover failed: $errorCode"))
      }

      override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
        runCatching { nsdManager.stopServiceDiscovery(this) }
      }

      override fun onDiscoveryStarted(serviceType: String) = Unit

      override fun onDiscoveryStopped(serviceType: String) = Unit

      override fun onServiceFound(serviceInfo: NsdServiceInfo) {
        if (serviceInfo.serviceType != NSD_SERVICE_TYPE) return
        val key = serviceInfo.serviceName ?: return
        if (!seenNames.add(key)) return
        // Android NsdManager.resolveService throws FAILURE_ALREADY_ACTIVE when invoked concurrently
        // or with a shared listener; serialize resolutions and create a fresh listener per peer.
        scope.launch {
          val resolved = resolveMutex.withLock {
            resolveNsdServiceOnce(nsdManager, serviceInfo)
          } ?: return@launch
          val addr = resolved.host ?: return@launch
          val rawHost = addr.hostAddress?.substringBefore('%') ?: return@launch
          val urlHost = formatUrlHost(addr) ?: return@launch
          val port = resolved.port
          val name = resolved.serviceName ?: rawHost
          val kind = resolved.attributes["kind"]?.toString(Charsets.UTF_8)
          val path = resolved.attributes["path"]?.toString(Charsets.UTF_8)
          if (kind != LAN_SYNC_KIND || path != LAN_SYNC_HTTP_PATH) return@launch
          val token = resolved.attributes["token"]?.toString(Charsets.UTF_8)
          val baseUrl = "http://$urlHost:$port"
          found[name] = LanSyncDiscoveredPeer(name = name, host = rawHost, port = port, token = token, baseUrl = baseUrl)
        }
      }

      override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit
    }

    runCatching { nsdManager.discoverServices(NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener) }
      .onFailure {
        scope.cancel()
        cont.resumeWithException(it)
        return@suspendCancellableCoroutine
      }

    cont.invokeOnCancellation {
      scope.cancel()
      runCatching { nsdManager.stopServiceDiscovery(discoveryListener) }
    }

    // Finish after timeout.
    val timeout = timeoutMs.coerceIn(300, 5000)
    scope.launch {
      delay(timeout)
      runCatching { nsdManager.stopServiceDiscovery(discoveryListener) }
      val peers = found.values.toList().sortedBy { it.name }
      if (cont.isActive) cont.resume(peers)
      scope.cancel()
    }
  }
}

@Composable
actual fun rememberLanSyncController(): LanSyncController {
  val ctx = LocalContext.current.applicationContext
  return remember(ctx) { AndroidLanSyncController(ctx) }
}
