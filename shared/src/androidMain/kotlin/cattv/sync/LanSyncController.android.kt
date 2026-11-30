package cattv.sync

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import cattv.util.suspendRunCatching
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.origin
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json

private const val NSD_SERVICE_TYPE = "_cattv-lan-sync._tcp."
private val NSD_SERVICE_TYPE_NORMALIZED = NSD_SERVICE_TYPE.trim('.')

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

private fun generateSessionToken(): String {
  val bytes = ByteArray(3)
  SecureRandom().nextBytes(bytes)
  return bytes.joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xFF) }
}

private val serverJson = Json {
  ignoreUnknownKeys = true
  isLenient = true
}

/**
 * Tracks NSD registration lifecycle so that even if [unregister] is called before
 * [NsdManager.RegistrationListener.onServiceRegistered] completes, the service is unregistered
 * immediately upon registration callback with zero leaked mDNS advertisements.
 */
private class MdnsRegistrationHandle(
  private val nsdManager: NsdManager,
  private val onTerminalState: (Boolean) -> Unit,
) {
  private val stateLock = Any()
  private var registered = false
  private var failed = false
  private var stopRequested = false
  private var unregistered = false

  val listener: NsdManager.RegistrationListener = object : NsdManager.RegistrationListener {
    override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
      synchronized(stateLock) { failed = true }
      onTerminalState(false)
    }

    override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
      val shouldUnregisterNow = synchronized(stateLock) {
        registered = true
        if (stopRequested && !unregistered) {
          unregistered = true
          true
        } else {
          false
        }
      }
      onTerminalState(true)
      if (shouldUnregisterNow) {
        runCatching { nsdManager.unregisterService(this) }
      }
    }

    override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) = Unit

    override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
  }

  fun unregister() {
    val shouldUnregisterNow = synchronized(stateLock) {
      stopRequested = true
      if (registered && !failed && !unregistered) {
        unregistered = true
        true
      } else {
        false
      }
    }
    if (shouldUnregisterNow) {
      runCatching { nsdManager.unregisterService(listener) }
    }
  }
}

private data class RunningServer(
  val engine: ApplicationEngine,
  val payload: LanSyncPayload,
  val token: String,
  val port: Int,
  val hosts: List<String>,
  val mdnsHandle: MdnsRegistrationHandle?,
  val multicastLock: WifiManager.MulticastLock?,
  val idleTimerJob: Job,
)

private object AndroidLanSyncRuntime {
  private val lifecycleMutex = Mutex()
  private val idleScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  @Volatile private var running: RunningServer? = null

  suspend fun start(context: Context, payload: LanSyncPayload, token: String = ""): LanSyncServerInfo {
    return withContext(Dispatchers.IO) {
      lifecycleMutex.withLock {
        withContext(NonCancellable) {
          stopLocked()
        }

        val effectiveToken = if (token.isBlank() || token == LAN_SYNC_DEFAULT_TOKEN) {
          generateSessionToken()
        } else {
          token.trim()
        }

        val appContext = context.applicationContext
        val hosts = buildHosts()
        val lastActivityMs = AtomicLong(SystemClock.elapsedRealtime())

        var engine: ApplicationEngine? = null
        var multicastLock: WifiManager.MulticastLock? = null
        var mdnsHandle: MdnsRegistrationHandle? = null
        var idleTimerJob: Job? = null

        try {
          val desiredPort = LAN_SYNC_FIXED_PORT
          val (startedEngine, port) = runCatching {
            startEngine(payload = payload, token = effectiveToken, port = desiredPort, lastActivityMs = lastActivityMs) to desiredPort
          }.getOrElse {
            val fallback = pickFreePort()
            startEngine(payload = payload, token = effectiveToken, port = fallback, lastActivityMs = lastActivityMs) to fallback
          }
          engine = startedEngine

          multicastLock = acquireMulticastLock(appContext, "CatTV-mDNS-Server")
          val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
          if (nsdManager != null) {
            val (handle, registeredDeferred) = beginRegisterMdns(
              nsdManager = nsdManager,
              port = port,
              token = effectiveToken,
            )
            mdnsHandle = handle
            // Await registration briefly without unregistering on timeout; external cancellation cleans up in catch.
            withTimeoutOrNull(1_500L) { registeredDeferred.await() }
          }

          val serverHolder = RunningServer(
            engine = startedEngine,
            payload = payload,
            token = effectiveToken,
            port = port,
            hosts = hosts,
            mdnsHandle = mdnsHandle,
            multicastLock = multicastLock,
            idleTimerJob = launchIdleWatchdog(lastActivityMs),
          ).also { idleTimerJob = it.idleTimerJob }

          running = serverHolder
          LanSyncServerInfo(port = port, hosts = hosts, token = effectiveToken)
        } catch (t: Throwable) {
          withContext(NonCancellable) {
            idleTimerJob?.cancel()
            cleanupResources(engine, mdnsHandle, multicastLock)
          }
          throw t
        }
      }
    }
  }

  suspend fun stop() {
    withContext(NonCancellable + Dispatchers.IO) {
      lifecycleMutex.withLock {
        stopLocked()
      }
    }
  }

  fun status(): LanSyncServerInfo? {
    val r = running ?: return null
    return LanSyncServerInfo(port = r.port, hosts = r.hosts, token = r.token)
  }

  private fun launchIdleWatchdog(lastActivityMs: AtomicLong): Job {
    return idleScope.launch {
      while (isActive) {
        val elapsed = (SystemClock.elapsedRealtime() - lastActivityMs.get()).coerceAtLeast(0L)
        val remaining = LAN_SYNC_IDLE_TIMEOUT_MS - elapsed
        if (remaining <= 0L) {
          stop()
          return@launch
        }
        delay(remaining.coerceAtMost(30_000L))
      }
    }
  }

  private suspend fun stopLocked() {
    val previous = running ?: return
    running = null
    previous.idleTimerJob.cancel()
    cleanupResources(previous.engine, previous.mdnsHandle, previous.multicastLock)
  }

  private suspend fun cleanupResources(
    engine: ApplicationEngine?,
    mdnsHandle: MdnsRegistrationHandle?,
    multicastLock: WifiManager.MulticastLock?,
  ) {
    if (mdnsHandle != null) {
      suspendRunCatching {
        withContext(Dispatchers.Main) {
          mdnsHandle.unregister()
        }
      }
    }
    releaseMulticastLock(multicastLock)
    if (engine != null) {
      runCatching { engine.stop(250, 750) }
    }
  }

  // --- engine wiring ---
  private fun startEngine(
    payload: LanSyncPayload,
    token: String,
    port: Int,
    lastActivityMs: AtomicLong,
  ): ApplicationEngine {
    val engine = embeddedServer(CIO, host = "0.0.0.0", port = port) {
      install(ContentNegotiation) { json(serverJson) }
      routing {
        get(LAN_SYNC_HTTP_PATH) {
          if (!checkAuth(call, token)) return@get
          lastActivityMs.set(SystemClock.elapsedRealtime())
          call.respond(buildManifest(payload))
        }
        get(LAN_SYNC_PAYLOAD_PATH) {
          if (!checkAuth(call, token)) return@get
          lastActivityMs.set(SystemClock.elapsedRealtime())
          call.respond(payload)
        }
      }
    }
    engine.start(wait = false)
    return engine
  }

  private suspend fun checkAuth(call: ApplicationCall, expectedToken: String): Boolean {
    val provided = call.request.queryParameters["token"].orEmpty()
    val tokenOk = MessageDigest.isEqual(
      provided.toByteArray(Charsets.UTF_8),
      expectedToken.toByteArray(Charsets.UTF_8),
    )
    if (!tokenOk) {
      call.respond(HttpStatusCode.Unauthorized, "Unauthorized.")
      return false
    }

    val remoteAddr = runCatching { call.request.origin.remoteAddress }.getOrNull().orEmpty()
    val remoteHost = call.request.origin.remoteHost
    val isPrivate = isPrivateIpLiteral(remoteAddr) ||
      isPrivateIpLiteral(remoteHost) ||
      resolveAndCheckPrivateOffLoop(remoteAddr.ifBlank { remoteHost })
    if (!isPrivate) {
      cattv.util.AppLog.w("CatTV-Sync", "rejected non-private LAN sync peer remoteAddress='$remoteAddr' remoteHost='$remoteHost'")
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
      totalBytes = entries.entries.sumOf { (k, v) ->
        k.toByteArray(Charsets.UTF_8).size + v.toByteArray(Charsets.UTF_8).size
      },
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
    return java.net.ServerSocket(0).use { it.localPort }
  }

  private fun beginRegisterMdns(
    nsdManager: NsdManager,
    port: Int,
    token: String,
  ): Pair<MdnsRegistrationHandle, CompletableDeferred<Boolean>> {
    val serviceInfo = NsdServiceInfo().apply {
      serviceName = buildInstanceName(port)
      serviceType = NSD_SERVICE_TYPE
      this.port = port
      setAttribute("kind", LAN_SYNC_KIND)
      setAttribute("ver", LAN_SYNC_VERSION.toString())
      setAttribute("path", LAN_SYNC_HTTP_PATH)
      setAttribute("token", token)
    }

    val done = CompletableDeferred<Boolean>()
    val handle = MdnsRegistrationHandle(nsdManager) { ok ->
      done.complete(ok)
    }
    android.os.Handler(android.os.Looper.getMainLooper()).post {
      runCatching {
        nsdManager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, handle.listener)
      }.onFailure {
        done.complete(false)
      }
    }
    return handle to done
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

  private suspend fun resolveAndCheckPrivateOffLoop(rawHost: String): Boolean {
    val cleaned = sanitizeHostToken(rawHost)
    if (cleaned.isEmpty() || cleaned == "unknown") return false
    return withContext(Dispatchers.IO) {
      val ip = runCatching { InetAddress.getByName(cleaned) }.getOrNull() ?: return@withContext false
      if (ip.isLoopbackAddress || ip.isLinkLocalAddress || ip.isSiteLocalAddress) return@withContext true
      val hostAddr = ip.hostAddress.orEmpty()
      isPrivateIpLiteral(hostAddr)
    }
  }

  private fun sanitizeHostToken(rawHost: String): String {
    var s = rawHost.trim().removePrefix("/")
    if (s.startsWith("[")) {
      val close = s.indexOf(']')
      if (close > 1) s = s.substring(1, close)
    } else if (s.count { it == ':' } == 1 && '.' in s) {
      // IPv4 with trailing :port (e.g. 192.168.6.100:54321)
      s = s.substringBefore(':')
    }
    return s.substringBefore('%').lowercase(Locale.ROOT)
  }

  /**
   * Pure numeric IP validation (no DNS resolution via `InetAddress.getByName` on Ktor coroutine threads).
   * Permits IPv4 loopback / RFC1918 / link-local and IPv6 loopback / link-local / site-local / ULA / IPv4-mapped private.
   */
  private fun isPrivateIpLiteral(rawHost: String): Boolean {
    val cleaned = sanitizeHostToken(rawHost)
    if (cleaned.isEmpty()) return false
    if (cleaned == "localhost") return true

    if (':' !in cleaned) {
      val ipv4 = parseIpv4Bytes(cleaned) ?: return false
      return isPrivateIpv4Bytes(ipv4)
    }

    val ipv6 = parseIpv6Bytes(cleaned) ?: return false
    // Loopback ::1
    var isLoopback = true
    for (i in 0 until 15) {
      if (ipv6[i].toInt() != 0) {
        isLoopback = false
        break
      }
    }
    if (isLoopback && ipv6[15].toInt() == 1) return true

    // IPv4-mapped ::ffff:a.b.c.d
    var isV4Mapped = true
    for (i in 0 until 10) {
      if (ipv6[i].toInt() != 0) {
        isV4Mapped = false
        break
      }
    }
    if (isV4Mapped && (ipv6[10].toInt() and 0xFF) == 0xFF && (ipv6[11].toInt() and 0xFF) == 0xFF) {
      val mapped = byteArrayOf(ipv6[12], ipv6[13], ipv6[14], ipv6[15])
      return isPrivateIpv4Bytes(mapped)
    }

    val b0 = ipv6[0].toInt() and 0xFF
    val b1 = ipv6[1].toInt() and 0xFF
    val isLinkLocal = b0 == 0xFE && (b1 and 0xC0) == 0x80 // fe80::/10
    val isSiteLocal = b0 == 0xFE && (b1 and 0xC0) == 0xC0 // fec0::/10
    val isUla = (b0 and 0xFE) == 0xFC // fc00::/7
    return isLinkLocal || isSiteLocal || isUla
  }

  private fun parseIpv4Bytes(literal: String): ByteArray? {
    val parts = literal.split('.')
    if (parts.size != 4) return null
    val out = ByteArray(4)
    for (i in 0 until 4) {
      val p = parts[i]
      if (p.isEmpty() || p.length > 3 || !p.all { it.isDigit() }) return null
      val v = p.toIntOrNull() ?: return null
      if (v !in 0..255) return null
      out[i] = v.toByte()
    }
    return out
  }

  private fun isPrivateIpv4Bytes(bytes: ByteArray): Boolean {
    val b0 = bytes[0].toInt() and 0xFF
    val b1 = bytes[1].toInt() and 0xFF
    if (b0 == 127) return true // 127.0.0.0/8 loopback
    if (b0 == 10) return true // 10.0.0.0/8
    if (b0 == 172 && b1 in 16..31) return true // 172.16.0.0/12
    if (b0 == 192 && b1 == 168) return true // 192.168.0.0/16
    if (b0 == 169 && b1 == 254) return true // 169.254.0.0/16 link-local
    return false
  }

  private fun parseIpv6Bytes(literal: String): ByteArray? {
    var working = literal
    var embeddedV4: ByteArray? = null
    if ('.' in working) {
      val lastColon = working.lastIndexOf(':')
      if (lastColon < 0) return null
      embeddedV4 = parseIpv4Bytes(working.substring(lastColon + 1)) ?: return null
      working = working.substring(0, lastColon) + ":0:0"
    }

    val doubleColonIdx = working.indexOf("::")
    if (doubleColonIdx != -1 && working.indexOf("::", doubleColonIdx + 2) != -1) return null

    val leftGroups = if (doubleColonIdx == -1) {
      working.split(':')
    } else {
      val leftPart = working.substring(0, doubleColonIdx)
      if (leftPart.isEmpty()) emptyList() else leftPart.split(':')
    }
    val rightGroups = if (doubleColonIdx == -1) {
      emptyList()
    } else {
      val rightPart = working.substring(doubleColonIdx + 2)
      if (rightPart.isEmpty()) emptyList() else rightPart.split(':')
    }

    val missing = 8 - (leftGroups.size + rightGroups.size)
    if (doubleColonIdx == -1 && missing != 0) return null
    if (doubleColonIdx != -1 && missing < 1) return null

    val groups = IntArray(8)
    var idx = 0
    for (g in leftGroups) {
      val v = parseHexGroup(g) ?: return null
      groups[idx++] = v
    }
    idx += missing
    for (g in rightGroups) {
      val v = parseHexGroup(g) ?: return null
      groups[idx++] = v
    }

    val out = ByteArray(16)
    for (i in 0 until 8) {
      out[i * 2] = ((groups[i] ushr 8) and 0xFF).toByte()
      out[i * 2 + 1] = (groups[i] and 0xFF).toByte()
    }
    if (embeddedV4 != null) {
      embeddedV4.copyInto(out, destinationOffset = 12)
    }
    return out
  }

  private fun parseHexGroup(group: String): Int? {
    if (group.isEmpty() || group.length > 4) return null
    val v = group.toIntOrNull(16) ?: return null
    return if (v in 0..0xFFFF) v else null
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
    return AndroidLanSyncRuntime.start(context = appContext, payload = payload)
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
    val discoveryStopped = AtomicBoolean(false)

    val discoveryListener = object : NsdManager.DiscoveryListener {
      override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
        discoveryStopped.set(true)
        scope.cancel()
        if (cont.isActive) cont.resumeWithException(IllegalStateException("mDNS discover failed: $errorCode"))
      }

      override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit

      override fun onDiscoveryStarted(serviceType: String) = Unit

      override fun onDiscoveryStopped(serviceType: String) = Unit

      override fun onServiceFound(serviceInfo: NsdServiceInfo) {
        if (serviceInfo.serviceType?.trim('.') != NSD_SERVICE_TYPE_NORMALIZED) return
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

    fun stopDiscoveryOnce() {
      if (discoveryStopped.compareAndSet(false, true)) {
        runCatching { nsdManager.stopServiceDiscovery(discoveryListener) }
      }
    }

    runCatching { nsdManager.discoverServices(NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener) }
      .onFailure {
        discoveryStopped.set(true)
        scope.cancel()
        cont.resumeWithException(it)
        return@suspendCancellableCoroutine
      }

    cont.invokeOnCancellation {
      scope.cancel()
      stopDiscoveryOnce()
    }

    // Finish after timeout.
    val timeout = timeoutMs.coerceIn(300, 5000)
    scope.launch {
      delay(timeout)
      stopDiscoveryOnce()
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
