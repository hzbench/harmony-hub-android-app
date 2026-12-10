package com.harmonyhub.remote

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import org.json.JSONObject

/**
 * "Run connection test": walks the way to the hub one step at a time and times each, so a
 * report says where it stops or slows: finding the address, opening a connection, the hub's
 * own answer. Blocking; run it off the main thread. Pure JVM so it can be tested.
 */
object ConnectionProbe {
    const val REPEATS = 3

    fun run(hubUrl: String, cookie: String?, say: (String) -> Unit) {
        val url = try { URL(hubUrl) } catch (e: java.net.MalformedURLException) { say("The saved hub address is not valid."); return }
        val port = if (url.port > 0) url.port else url.defaultPort
        say("Testing ${HubAddress.label(hubUrl)} (${if (cookie.isNullOrBlank()) "this phone is not paired yet" else "paired"})")

        val addresses = try {
            val started = now()
            InetAddress.getAllByName(url.host).also { say("address lookup: ${it.joinToString { a -> a.hostAddress ?: "?" }} in ${since(started)} ms") }
        } catch (e: java.io.IOException) {
            say("address lookup FAILED: ${describe(e)}"); return
        }

        var connected = false
        for (address in addresses) {
            val started = now()
            try {
                Socket().use { it.connect(InetSocketAddress(address, port), 5000) }
                say("connection to ${address.hostAddress}:$port: opened in ${since(started)} ms"); connected = true
            } catch (e: java.io.IOException) {
                say("connection to ${address.hostAddress}:$port: FAILED after ${since(started)} ms: ${describe(e)}")
            }
        }
        if (!connected) { say("The hub's address was found but nothing answers on port $port."); return }

        val http = HubHttp(hubUrl, cookie)
        repeat(REPEATS) { n ->
            request(http, "api/v1/session", "request ${n + 1}/$REPEATS", say) { body ->
                try { JSONObject(body).let { " role=${it.optString("role")}" } } catch (e: org.json.JSONException) { " (not JSON)" }
            }
        }
        request(http, HubAddress.ENTRY_PATH, "the remote page", say) { body -> " ${body.length} bytes" }
        say("test finished")
    }

    private fun request(http: HubHttp, path: String, label: String, say: (String) -> Unit, detail: (String) -> String) {
        val started = now()
        try {
            val reply = http.request("GET", path, null, null, 10_000)
            say("GET /$path ($label): ${reply.status} in ${since(started)} ms${detail(reply.body)}")
        } catch (e: java.io.IOException) {
            say("GET /$path ($label): FAILED after ${since(started)} ms: ${describe(e)}")
        }
    }

    private fun describe(e: Exception) = "${e.javaClass.simpleName}${e.message?.let { ": $it" } ?: ""}"
    private fun now() = System.nanoTime()
    private fun since(started: Long) = (System.nanoTime() - started) / 1_000_000
}
