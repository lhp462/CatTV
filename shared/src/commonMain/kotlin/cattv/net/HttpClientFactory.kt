package cattv.net

import io.ktor.client.HttpClient

expect fun createHttpClient(): HttpClient

/**
 * Process-scoped long-lived [HttpClient] configured for direct LAN requests (bypasses system proxy/VPN).
 * Callers MUST NOT close this client because it shares the process OkHttp dispatcher.
 */
expect fun getLanSyncHttpClient(): HttpClient


