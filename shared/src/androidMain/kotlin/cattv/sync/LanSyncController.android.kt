package cattv.sync

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import cattv.util.AppLog
import cattv.util.suspendRunCatching
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray

private const val TAG = "CatTV-Sync"
private const val NSD_SERVICE_TYPE = "_cattv-lan-sync._tcp."
private val NSD_SERVICE_TYPE_NORMALIZED = NSD_SERVICE_TYPE.trim('.')
private const val MAX_REQUEST_HEADER_BYTES = 8 * 1024
private const val SOCKET_TIMEOUT_MS = 5_000
private const val MAX_CONCURRENT_REQUESTS = 16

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

/** 6-digit numeric pairing PIN (easy to type on TV remote; protected by 5-attempt lockout). */
private fun generatePairingPin(): String {
  val pin = SecureRandom().nextInt(1_000_000)
  return "%06d".format(Locale.ROOT, pin)
}

private val serverJson = Json {
  ignoreUnknownKeys = true
  isLenient = true
}

/**
 * Pure-JVM lightweight HTTP/1.1 server over [ServerSocket] serving strictly `/cattv-sync` and
 * `/cattv-sync/payload`. Replaces `ktor-server-core` + `ktor-server-cio` (eliminating ~1,250 DEX
 * classes including all of `kotlin.reflect.jvm` from the release APK).
 */
private class LightweightLanSyncHttpServer(
  private val serverSocket: ServerSocket,
  private val manifestBodyBytes: ByteArray,
  private val payloadBodyBytes: ByteArray,
  private val expectedToken: String,
  private val lastActivityMs: AtomicLong,
  private val onLockedOut: (LightweightLanSyncHttpServer) -> Unit,
) {
  private val closed = AtomicBoolean(false)
  private val failedAuthCount = AtomicInteger(0)
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val requestGate = Semaphore(MAX_CONCURRENT_REQUESTS)

  val localPort: Int get() = serverSocket.localPort

  fun start() {
    scope.launch {
      while (isActive && !closed.get()) {
        val socket = try {
          serverSocket.accept()
        } catch (_: SocketException) {
          break
        } catch (_: Throwable) {
          if (closed.get()) break
          continue
        }
        val child = launch {
          try {
            requestGate.withPermit {
              handleClient(socket)
            }
          } finally {
            runCatching { socket.close() }
          }
        }
        child.invokeOnCompletion {
          runCatching { socket.close() }
        }
      }
    }
  }

  fun stop() {
    if (!closed.compareAndSet(false, true)) return
    runCatching { serverSocket.close() }
    scope.cancel()
  }

  private fun handleClient(socket: Socket) {
    socket.use { sock ->
      runCatching {
        sock.soTimeout = SOCKET_TIMEOUT_MS
        val remoteIp = sock.inetAddress?.hostAddress.orEmpty()
        val out = sock.getOutputStream()

        // Enforce private LAN peer only (reject loopback 127.0.0.0/8, ::1, and public IPs).
        if (!isLanPrivateIpLiteral(remoteIp, allowLinkLocalIpv4 = true)) {
          AppLog.w(TAG, "rejected non-LAN sync peer remote='$remoteIp'")
          writeResponse(out, 403, "Forbidden", "text/plain; charset=utf-8", "Forbidden: non-private network.".toByteArray())
          return
        }

        val input = BufferedInputStream(sock.getInputStream(), 4096)
        val headerBlock = readHeaderBlock(input) ?: run {
          writeResponse(out, 400, "Bad Request", "text/plain; charset=utf-8", "Bad Request.".toByteArray())
          return
        }

        val lines = headerBlock.split("\r\n")
        val requestLine = lines.firstOrNull()?.trim().orEmpty()
        val parts = requestLine.split(' ')
        if (parts.size < 2) {
          writeResponse(out, 400, "Bad Request", "text/plain; charset=utf-8", "Bad Request.".toByteArray())
          return
        }
        val method = parts[0].uppercase(Locale.ROOT)
        if (method != "GET" && method != "HEAD") {
          writeResponse(out, 405, "Method Not Allowed", "text/plain; charset=utf-8", "Method Not Allowed.".toByteArray())
          return
        }

        val target = parts[1]
        val qIdx = target.indexOf('?')
        val path = if (qIdx >= 0) target.substring(0, qIdx) else target
        val query = if (qIdx >= 0) target.substring(qIdx + 1) else ""

        if (path != LAN_SYNC_HTTP_PATH && path != LAN_SYNC_PAYLOAD_PATH) {
          writeResponse(out, 404, "Not Found", "text/plain; charset=utf-8", "Not Found.".toByteArray())
          return
        }

        val headers = HashMap<String, String>(8)
        for (i in 1 until lines.size) {
          val line = lines[i]
          val colon = line.indexOf(':')
          if (colon > 0) {
            val k = line.substring(0, colon).trim().lowercase(Locale.ROOT)
            val v = line.substring(colon + 1).trim()
            headers[k] = v
          }
        }

        val providedToken = extractBearerToken(headers["authorization"])
          ?: extractQueryToken(query)
          ?: ""

        if (failedAuthCount.get() >= LAN_SYNC_MAX_FAILED_AUTH) {
          writeResponse(out, 429, "Too Many Requests", "text/plain; charset=utf-8", "Too Many Failed Attempts.".toByteArray())
          return
        }

        val tokenOk = MessageDigest.isEqual(
          providedToken.toByteArray(Charsets.UTF_8),
          expectedToken.toByteArray(Charsets.UTF_8),
        )
        if (!tokenOk) {
          val failures = failedAuthCount.incrementAndGet()
          AppLog.w(TAG, "LAN sync auth failed ($failures/$LAN_SYNC_MAX_FAILED_AUTH) from $remoteIp")
          if (failures >= LAN_SYNC_MAX_FAILED_AUTH) {
            writeResponse(
              out,
              429,
              "Too Many Requests",
              "text/plain; charset=utf-8",
              "Too many failed attempts; sharing stopped.".toByteArray(),
              extraHeader = "X-CatTV-Sync-Auth: bearer\r\n",
            )
            onLockedOut(this)
          } else {
            writeResponse(
              out,
              401,
              "Unauthorized",
              "text/plain; charset=utf-8",
              "Unauthorized.".toByteArray(),
              extraHeader = "X-CatTV-Sync-Auth: bearer\r\n",
            )
          }
          return
        }

        failedAuthCount.set(0)
        lastActivityMs.set(SystemClock.elapsedRealtime())
        val body = if (path == LAN_SYNC_HTTP_PATH) manifestBodyBytes else payloadBodyBytes
        writeResponse(
          out = out,
          statusCode = 200,
          reason = "OK",
          contentType = "application/json; charset=utf-8",
          body = if (method == "HEAD") ByteArray(0) else body,
          declaredLength = body.size,
        )
      }
    }
  }

  private fun readHeaderBlock(input: BufferedInputStream): String? {
    val buf = ByteArray(MAX_REQUEST_HEADER_BYTES)
    var len = 0
    while (len < buf.size) {
      val b = input.read()
      if (b < 0) break
      buf[len++] = b.toByte()
      if (len >= 4 &&
        buf[len - 4] == '\r'.code.toByte() &&
        buf[len - 3] == '\n'.code.toByte() &&
        buf[len - 2] == '\r'.code.toByte() &&
        buf[len - 1] == '\n'.code.toByte()
      ) {
        return String(buf, 0, len - 4, Charsets.UTF_8)
      }
    }
    return null
  }

  private fun extractBearerToken(authHeader: String?): String? {
    val raw = authHeader?.trim().orEmpty()
    if (!raw.startsWith("Bearer ", ignoreCase = true)) return null
    return raw.substring(7).trim().takeIf { it.isNotEmpty() }
  }

  private fun extractQueryToken(query: String): String? {
    if (query.isEmpty()) return null
    for (pair in query.split('&')) {
      val eq = pair.indexOf('=')
      if (eq <= 0) continue
      val key = pair.substring(0, eq)
      if (key == "token") {
        val rawVal = pair.substring(eq + 1)
        return runCatching { URLDecoder.decode(rawVal, "UTF-8") }.getOrDefault(rawVal).trim()
      }
    }
    return null
  }

  private fun writeResponse(
    out: OutputStream,
    statusCode: Int,
    reason: String,
    contentType: String,
    body: ByteArray,
    declaredLength: Int = body.size,
    extraHeader: String = "",
  ) {
    val head = buildString {
      append("HTTP/1.1 ").append(statusCode).append(' ').append(reason).append("\r\n")
      append("Content-Type: ").append(contentType).append("\r\n")
      append("Content-Length: ").append(declaredLength).append("\r\n")
      append("Cache-Control: no-store\r\n")
      append("Connection: close\r\n")
      if (extraHeader.isNotEmpty()) append(extraHeader)
      append("\r\n")
    }
    out.write(head.toByteArray(Charsets.US_ASCII))
    if (body.isNotEmpty()) out.write(body)
    out.flush()
  }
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
  val server: LightweightLanSyncHttpServer,
  val token: String,
  val port: Int,
  val hosts: List<String>,
  val mdnsHandle: MdnsRegistrationHandle?,
  val multicastLock: WifiManager.MulticastLock?,
  val watchdogJob: Job,
)

private object AndroidLanSyncRuntime {
  private val lifecycleMutex = Mutex()
  private val watchdogScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  @Volatile private var running: RunningServer? = null

  suspend fun start(context: Context, payload: LanSyncPayload, token: String = ""): LanSyncServerInfo {
    return withContext(Dispatchers.IO) {
      lifecycleMutex.withLock {
        withContext(NonCancellable) {
          stopLocked()
        }

        val effectiveToken = if (token.isBlank() || token == LAN_SYNC_DEFAULT_TOKEN) {
          generatePairingPin()
        } else {
          token.trim()
        }

        val appContext = context.applicationContext
        val hosts = buildHosts()
        val nowMs = SystemClock.elapsedRealtime()
        val lastActivityMs = AtomicLong(nowMs)

        val manifestBytes = serverJson.encodeToString(LanSyncManifest.serializer(), buildManifest(payload))
          .toByteArray(Charsets.UTF_8)
        val payloadBytes = serverJson.encodeToString(LanSyncPayload.serializer(), payload)
          .toByteArray(Charsets.UTF_8)

        var httpServer: LightweightLanSyncHttpServer? = null
        var multicastLock: WifiManager.MulticastLock? = null
        var mdnsHandle: MdnsRegistrationHandle? = null
        var watchdogJob: Job? = null

        try {
          val serverSocket = runCatching {
            val s = ServerSocket()
            try {
              s.reuseAddress = true
              s.bind(InetSocketAddress(LAN_SYNC_FIXED_PORT))
              s
            } catch (t: Throwable) {
              runCatching { s.close() }
              throw t
            }
          }.getOrElse {
            val s = ServerSocket()
            try {
              s.reuseAddress = true
              s.bind(InetSocketAddress(0))
              s
            } catch (t: Throwable) {
              runCatching { s.close() }
              throw t
            }
          }
          val port = serverSocket.localPort
          val startedServer = LightweightLanSyncHttpServer(
            serverSocket = serverSocket,
            manifestBodyBytes = manifestBytes,
            payloadBodyBytes = payloadBytes,
            expectedToken = effectiveToken,
            lastActivityMs = lastActivityMs,
            onLockedOut = { server ->
              watchdogScope.launch { stopIfCurrent(server) }
            },
          )
          startedServer.start()
          httpServer = startedServer

          multicastLock = acquireMulticastLock(appContext, "CatTV-mDNS-Server")
          val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
          if (nsdManager != null) {
            val (handle, registeredDeferred) = beginRegisterMdns(
              nsdManager = nsdManager,
              port = port,
            )
            mdnsHandle = handle
            withTimeoutOrNull(1_500L) { registeredDeferred.await() }
          }

          val serverHolder = RunningServer(
            server = startedServer,
            token = effectiveToken,
            port = port,
            hosts = hosts,
            mdnsHandle = mdnsHandle,
            multicastLock = multicastLock,
            watchdogJob = launchLifetimeWatchdog(
              target = startedServer,
              startedAtMs = nowMs,
              lastActivityMs = lastActivityMs,
            ),
          ).also { watchdogJob = it.watchdogJob }

          running = serverHolder
          LanSyncServerInfo(port = port, hosts = hosts, token = effectiveToken)
        } catch (t: Throwable) {
          withContext(NonCancellable) {
            watchdogJob?.cancel()
            cleanupResources(httpServer, mdnsHandle, multicastLock)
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

  suspend fun stopIfCurrent(target: LightweightLanSyncHttpServer) {
    withContext(NonCancellable + Dispatchers.IO) {
      lifecycleMutex.withLock {
        if (running?.server !== target) return@withLock
        stopLocked()
      }
    }
  }

  fun status(): LanSyncServerInfo? {
    val r = running ?: return null
    return LanSyncServerInfo(port = r.port, hosts = r.hosts, token = r.token)
  }

  private fun launchLifetimeWatchdog(
    target: LightweightLanSyncHttpServer,
    startedAtMs: Long,
    lastActivityMs: AtomicLong,
  ): Job {
    return watchdogScope.launch {
      while (isActive) {
        val now = SystemClock.elapsedRealtime()
        val idleRemaining = LAN_SYNC_IDLE_TIMEOUT_MS - (now - lastActivityMs.get()).coerceAtLeast(0L)
        val maxLifeRemaining = LAN_SYNC_MAX_LIFETIME_MS - (now - startedAtMs).coerceAtLeast(0L)
        val remaining = minOf(idleRemaining, maxLifeRemaining)
        if (remaining <= 0L) {
          stopIfCurrent(target)
          return@launch
        }
        delay(remaining.coerceAtMost(30_000L))
      }
    }
  }

  private suspend fun stopLocked() {
    val previous = running ?: return
    running = null
    previous.watchdogJob.cancel()
    cleanupResources(previous.server, previous.mdnsHandle, previous.multicastLock)
  }

  private suspend fun cleanupResources(
    server: LightweightLanSyncHttpServer?,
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
    if (server != null) {
      runCatching { server.stop() }
    }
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
      (el as? JsonArray)?.size ?: 0
    }.getOrElse { 0 }
  }

  /**
   * Advertises only service discovery metadata (never the pairing PIN/token) over mDNS.
   */
  private fun beginRegisterMdns(
    nsdManager: NsdManager,
    port: Int,
  ): Pair<MdnsRegistrationHandle, CompletableDeferred<Boolean>> {
    val serviceInfo = NsdServiceInfo().apply {
      serviceName = buildInstanceName(port)
      serviceType = NSD_SERVICE_TYPE
      this.port = port
      setAttribute("kind", LAN_SYNC_KIND)
      setAttribute("ver", LAN_SYNC_VERSION.toString())
      setAttribute("path", LAN_SYNC_HTTP_PATH)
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
    val model = Build.MODEL?.ifBlank { null } ?: "android"
    val sanitized = model
      .lowercase(Locale.ROOT)
      .map { c -> if (c.isLetterOrDigit() || c == '-' || c == '_') c else '-' }
      .joinToString("")
    return "cattv-sync-$sanitized-$port"
  }

  private fun buildHosts(): List<String> {
    val out = ArrayList<String>()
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
          val ip = addr.hostAddress ?: continue
          if (isLanPrivateIpLiteral(ip, allowLinkLocalIpv4 = false)) {
            out.add(ip)
          }
        }
      }
    }
    return out.distinct().sorted()
  }
}

private class AndroidLanSyncController(
  private val appContext: Context,
) : LanSyncController {
  override suspend fun discoverPeers(timeoutMs: Long): List<LanSyncDiscoveredPeer> {
    return withContext(Dispatchers.Main) {
      val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
        ?: return@withContext emptyList()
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

private data class ResolvedPeerEndpoint(
  val serviceName: String,
  val address: InetAddress,
  val port: Int,
  val attributes: Map<String, ByteArray?>,
)

private suspend fun resolveNsdServiceOnce(
  nsdManager: NsdManager,
  serviceInfo: NsdServiceInfo,
): ResolvedPeerEndpoint? {
  return withTimeoutOrNull(1_500L) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
      suspendCancellableCoroutine { cont ->
        val unregistered = AtomicBoolean(false)
        lateinit var callback: NsdManager.ServiceInfoCallback
        fun cleanup() {
          if (unregistered.compareAndSet(false, true)) {
            runCatching { nsdManager.unregisterServiceInfoCallback(callback) }
          }
        }
        callback = object : NsdManager.ServiceInfoCallback {
          override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
            if (cont.isActive) cont.resume(null)
          }

          override fun onServiceUpdated(info: NsdServiceInfo) {
            val validLanAddresses = info.hostAddresses.filter { candidate ->
              if (candidate.isLoopbackAddress || candidate.isAnyLocalAddress || candidate.isLinkLocalAddress) {
                return@filter false
              }
              val literal = candidate.hostAddress?.substringBefore('%')?.trim().orEmpty()
              literal.isNotEmpty() && isLanPrivateIpLiteral(literal, allowLinkLocalIpv4 = false)
            }
            val addr = validLanAddresses.firstOrNull { it is Inet4Address }
              ?: validLanAddresses.firstOrNull()
            if (addr != null && info.port > 0) {
              cleanup()
              if (cont.isActive) {
                cont.resume(
                  ResolvedPeerEndpoint(
                    serviceName = info.serviceName ?: addr.hostAddress.orEmpty(),
                    address = addr,
                    port = info.port,
                    attributes = info.attributes,
                  ),
                )
              }
            }
          }

          override fun onServiceLost() = Unit

          override fun onServiceInfoCallbackUnregistered() = Unit
        }
        cont.invokeOnCancellation { cleanup() }
        runCatching {
          nsdManager.registerServiceInfoCallback(serviceInfo, { r -> r.run() }, callback)
        }.onFailure {
          if (cont.isActive) cont.resume(null)
        }
      }
    } else {
      suspendCancellableCoroutine { cont ->
        val listener = object : NsdManager.ResolveListener {
          override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
            if (cont.isActive) cont.resume(null)
          }

          override fun onServiceResolved(info: NsdServiceInfo) {
            @Suppress("DEPRECATION")
            val addr = info.host
            if (addr != null && info.port > 0 && cont.isActive) {
              cont.resume(
                ResolvedPeerEndpoint(
                  serviceName = info.serviceName ?: addr.hostAddress.orEmpty(),
                  address = addr,
                  port = info.port,
                  attributes = info.attributes,
                ),
              )
            } else if (cont.isActive) {
              cont.resume(null)
            }
          }
        }
        @Suppress("DEPRECATION")
        runCatching { nsdManager.resolveService(serviceInfo, listener) }
          .onFailure { if (cont.isActive) cont.resume(null) }
      }
    }
  }
}

private suspend fun discoverPeersInternal(nsdManager: NsdManager, timeoutMs: Long): List<LanSyncDiscoveredPeer> {
  return suspendCancellableCoroutine { cont ->
    val found = ConcurrentHashMap<String, LanSyncDiscoveredPeer>()
    val seenNames = ConcurrentHashMap.newKeySet<String>()
    val resolveMutex = Mutex()
    val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    val discoveryLock = Any()
    var discoveryStarted = false
    var discoveryFailed = false
    var stopRequested = false
    var stopIssued = false

    lateinit var discoveryListener: NsdManager.DiscoveryListener

    fun stopDiscoverySafe() {
      val shouldStopNow = synchronized(discoveryLock) {
        stopRequested = true
        if (discoveryStarted && !discoveryFailed && !stopIssued) {
          stopIssued = true
          true
        } else {
          false
        }
      }
      if (shouldStopNow) {
        runCatching { nsdManager.stopServiceDiscovery(discoveryListener) }
      }
    }

    discoveryListener = object : NsdManager.DiscoveryListener {
      override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
        synchronized(discoveryLock) { discoveryFailed = true }
        scope.cancel()
        if (cont.isActive) cont.resumeWithException(IllegalStateException("mDNS discover failed: $errorCode"))
      }

      override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit

      override fun onDiscoveryStarted(serviceType: String) {
        val shouldStopNow = synchronized(discoveryLock) {
          discoveryStarted = true
          if (stopRequested && !stopIssued) {
            stopIssued = true
            true
          } else {
            false
          }
        }
        if (shouldStopNow) {
          runCatching { nsdManager.stopServiceDiscovery(this) }
        }
      }

      override fun onDiscoveryStopped(serviceType: String) = Unit

      override fun onServiceFound(serviceInfo: NsdServiceInfo) {
        if (serviceInfo.serviceType?.trim('.') != NSD_SERVICE_TYPE_NORMALIZED) return
        val key = serviceInfo.serviceName ?: return
        if (!seenNames.add(key)) return
        scope.launch {
          val resolved = resolveMutex.withLock {
            resolveNsdServiceOnce(nsdManager, serviceInfo)
          } ?: return@launch
          val rawHost = resolved.address.hostAddress?.substringBefore('%') ?: return@launch
          if (!isLanPrivateIpLiteral(rawHost, allowLinkLocalIpv4 = false)) return@launch
          val urlHost = formatUrlHost(resolved.address) ?: return@launch
          val port = resolved.port
          val name = resolved.serviceName.ifBlank { rawHost }
          val kind = resolved.attributes["kind"]?.toString(Charsets.UTF_8)
          val path = resolved.attributes["path"]?.toString(Charsets.UTF_8)
          if (kind != LAN_SYNC_KIND || path != LAN_SYNC_HTTP_PATH) return@launch
          // Legacy desktop peers may still advertise a token; modern Android peers omit it so user enters 6-digit PIN.
          val token = resolved.attributes["token"]?.toString(Charsets.UTF_8)?.takeIf { it.isNotBlank() }
          val baseUrl = "http://$urlHost:$port"
          found[name] = LanSyncDiscoveredPeer(name = name, host = rawHost, port = port, token = token, baseUrl = baseUrl)
        }
      }

      override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit
    }

    runCatching { nsdManager.discoverServices(NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener) }
      .onFailure {
        synchronized(discoveryLock) { discoveryFailed = true }
        scope.cancel()
        cont.resumeWithException(it)
        return@suspendCancellableCoroutine
      }

    cont.invokeOnCancellation {
      scope.cancel()
      stopDiscoverySafe()
    }

    val timeout = timeoutMs.coerceIn(300, 5000)
    scope.launch {
      delay(timeout)
      stopDiscoverySafe()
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
