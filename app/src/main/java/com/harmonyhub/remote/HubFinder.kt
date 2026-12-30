package com.harmonyhub.remote

import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.net.URLConnection
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONException
import org.json.JSONObject

/**
 * "Find hub": asks every address next to the phone's own (its /24) whether a hub is there. Only
 * reads the session, and never sends a cookie: most of what is asked is not a hub. Blocking; run
 * it off the main thread. Pure JVM so it can be tested.
 */
object HubFinder {
    const val PORT = 8080
    private const val PARALLEL = 64
    private const val CONNECT_MS = 1000
    private const val READ_MS = 2000
    private const val TOTAL_MS = 20_000L
    private const val MAX_BODY = 16 * 1024

    /** The other hosts of the /24 an IPv4 address is in (.1 to .254); none if it isn't one. */
    fun subnetHosts(own: String): List<String> {
        val parts = own.split('.')
        if (parts.size != 4 || parts.any { (it.toIntOrNull() ?: -1) !in 0..255 }) return emptyList()
        val prefix = parts.take(3).joinToString(".")
        return (1..254).map { "$prefix.$it" }.filter { it != own }
    }

    /** Whether a reply to GET api/v1/session came from a hub. */
    fun isHub(body: String): Boolean = try {
        (JSONObject(body).opt("platform") as? String)?.startsWith("Harmony Hub") == true
    } catch (e: JSONException) {
        false
    }

    /** Asks one host. [open] lets the caller say which network the connection goes over. */
    fun answers(host: String, port: Int = PORT, open: (URL) -> URLConnection = { it.openConnection(Proxy.NO_PROXY) }): Boolean {
        return try {
            val connection = open(URL("http://$host:$port/api/v1/session")) as HttpURLConnection
            try {
                connection.connectTimeout = CONNECT_MS
                connection.readTimeout = READ_MS
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                val stream = if (connection.responseCode >= 400) connection.errorStream else connection.inputStream
                stream?.use { input ->
                    // Whatever else listens there may send anything, so only so much is read.
                    val buffer = ByteArray(MAX_BODY + 1)
                    var size = 0
                    while (size < buffer.size) {
                        val n = input.read(buffer, size, buffer.size - size)
                        if (n < 0) break
                        size += n
                    }
                    size <= MAX_BODY && isHub(String(buffer, 0, size))
                } ?: false
            } finally {
                connection.disconnect()
            }
        } catch (e: java.io.IOException) {
            false
        }
    }

    /** The [hosts] that are hubs, in the order given, asked many at a time. */
    fun search(hosts: List<String>, cancelled: () -> Boolean = { false }, isHubAt: (String) -> Boolean): List<String> {
        val pool = Executors.newFixedThreadPool(PARALLEL)
        try {
            val asks = hosts.map { host -> Callable { if (!cancelled() && isHubAt(host)) host else null } }
            return pool.invokeAll(asks, TOTAL_MS, TimeUnit.MILLISECONDS).mapNotNull {
                try {
                    if (it.isCancelled) null else it.get()
                } catch (e: ExecutionException) {
                    null   // one host that could not be asked must not end the search
                }
            }
        } finally {
            pool.shutdownNow()
        }
    }
}
