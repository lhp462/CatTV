package cattv.net

import cattv.util.AppLog
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.logging.LogLevel
import io.ktor.client.plugins.logging.Logger
import io.ktor.client.plugins.logging.Logging
import io.ktor.http.HttpHeaders
import io.ktor.http.headers
import io.ktor.serialization.kotlinx.json.json
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Response

/**
 * Prefers IPv4 (`A`) records ahead of IPv6 (`AAAA`) while retaining IPv6 as fallback.
 * Eliminates 5-10s connection stalls on Chinese dual-stack home routers with broken/throttled IPv6
 * routes (the classic SmartTube TV network compatibility fix) without breaking IPv6-only networks.
 */
private object PreferIpv4Dns : Dns {
  override fun lookup(hostname: String): List<InetAddress> {
    val all = Dns.SYSTEM.lookup(hostname)
    if (all.size <= 1) return all
    val (ipv4, ipv6) = all.partition { it is Inet4Address }
    if (ipv4.isEmpty() || ipv6.isEmpty()) return all
    return ArrayList<InetAddress>(all.size).apply {
      addAll(ipv4)
      addAll(ipv6)
    }
  }
}

/**
 * Process-wide shared OkHttp connection pool & thread dispatcher.
 * Deriving specialized clients via [OkHttpClient.newBuilder] reuses TCP/TLS sockets, DNS cache, and worker threads
 * instead of spawning 6+ separate OkHttp pools on memory-constrained Android TV boxes.
 */
internal object SharedOkHttp {
  val baseClient: OkHttpClient by lazy {
    val dispatcher = Dispatcher().apply {
      maxRequests = 48
      maxRequestsPerHost = 12
    }
    OkHttpClient.Builder()
      .dns(PreferIpv4Dns)
      .dispatcher(dispatcher)
      .connectionPool(ConnectionPool(12, 2, TimeUnit.MINUTES))
      .retryOnConnectionFailure(true)
      .connectTimeout(8, TimeUnit.SECONDS)
      .readTimeout(12, TimeUnit.SECONDS)
      .writeTimeout(10, TimeUnit.SECONDS)
      .build()
  }

  val imageClient: OkHttpClient by lazy {
    baseClient.newBuilder()
      .connectTimeout(7, TimeUnit.SECONDS)
      .readTimeout(10, TimeUnit.SECONDS)
      .build()
  }

  val wsClient: OkHttpClient by lazy {
    baseClient.newBuilder()
      .connectTimeout(10, TimeUnit.SECONDS)
      .readTimeout(0, TimeUnit.MILLISECONDS)
      .writeTimeout(10, TimeUnit.SECONDS)
      .build()
  }

  val flvStreamClient: OkHttpClient by lazy {
    baseClient.newBuilder()
      .connectTimeout(4_500, TimeUnit.MILLISECONDS)
      // Fast 2.8s read timeout detects silent upstream CDN stalls ("假死") while ExoPlayer still holds ~3-4s local buffer,
      // allowing SeamlessFlvRelayDataSource to hot-splice onto a healthy CDN before the user sees a buffering spinner.
      .readTimeout(2_800, TimeUnit.MILLISECONDS)
      .writeTimeout(5, TimeUnit.SECONDS)
      .followRedirects(true)
      .followSslRedirects(true)
      .build()
  }

  val hlsStreamClient: OkHttpClient by lazy {
    baseClient.newBuilder()
      .connectTimeout(5, TimeUnit.SECONDS)
      .readTimeout(8, TimeUnit.SECONDS)
      .writeTimeout(5, TimeUnit.SECONDS)
      .followRedirects(true)
      .followSslRedirects(true)
      .build()
  }

  val directNoProxyClient: OkHttpClient by lazy {
    baseClient.newBuilder()
      .connectTimeout(10, TimeUnit.SECONDS)
      .readTimeout(15, TimeUnit.SECONDS)
      .callTimeout(20, TimeUnit.SECONDS)
      .proxy(Proxy.NO_PROXY)
      .build()
  }
}

private val URL_QUERY_REGEX = Regex("((?:https?|wss?)://[^\\s?#]+)\\?[^\\s#]*")

internal fun redactUrlQuery(text: String): String {
  return text.replace(URL_QUERY_REGEX, "$1?<redacted>")
}

@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun Call.awaitCancellable(): Response {
  return suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation {
      runCatching { cancel() }
    }
    enqueue(
      object : Callback {
        override fun onFailure(call: Call, e: IOException) {
          if (cont.isActive) {
            cont.resumeWithException(e)
          }
        }

        override fun onResponse(call: Call, response: Response) {
          if (cont.isActive) {
            cont.resume(response) {
              runCatching { response.close() }
            }
          } else {
            runCatching { response.close() }
          }
        }
      },
    )
  }
}

private val sharedLanSyncHttpClient: HttpClient by lazy {
  HttpClient(OkHttp) {
    engine {
      preconfigured = SharedOkHttp.directNoProxyClient
    }
    install(HttpTimeout) {
      requestTimeoutMillis = 15_000
      connectTimeoutMillis = 8_000
      socketTimeoutMillis = 15_000
    }
    install(Logging) {
      logger = object : Logger {
        override fun log(message: String) {
          AppLog.d("CatTV-LAN", redactUrlQuery(message))
        }
      }
      level = LogLevel.INFO
    }
  }
}

actual fun getLanSyncHttpClient(): HttpClient = sharedLanSyncHttpClient

actual fun createHttpClient(): HttpClient {
  return HttpClient(OkHttp) {
    engine {
      preconfigured = SharedOkHttp.baseClient
    }
    install(HttpTimeout) {
      requestTimeoutMillis = 12_000
      connectTimeoutMillis = 8_000
      socketTimeoutMillis = 12_000
    }
    install(Logging) {
      logger = object : Logger {
        override fun log(message: String) {
          AppLog.d("CatTV-HTTP", redactUrlQuery(message))
        }
      }
      // Avoid dumping full response/request headers on every live list poll, which stalls low-end TV flash storage.
      level = LogLevel.INFO
    }
    install(ContentNegotiation) {
      json(
        Json {
          ignoreUnknownKeys = true
          isLenient = true
        },
      )
    }
    defaultRequest {
      headers {
        append(HttpHeaders.AcceptLanguage, "zh-CN,zh;q=0.9")
        append(
          HttpHeaders.UserAgent,
          "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36",
        )
      }
    }
  }
}
