package com.harmonyhub.remote

import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

/**
 * Presses a saved command, or stops the activity, on the hub without the web page: the same two calls
 * the page makes (read the session's request token, then send the request), using the pairing
 * cookie the WebView already holds. In between it can check that the activity the button
 * belongs to is still the one that is on. Pure JVM so it can be tested against a local server.
 */
class HubClient(hubUrl: String, private val cookie: String?, private val budgetMs: Long = 8000) {
    sealed class Result {
        object Sent : Result()
        /** Another activity (or none) is on now, so nothing was sent. */
        object ActivityChanged : Result()
        data class Failed(val message: String) : Result()
    }

    private val http = HubHttp(hubUrl, cookie)

    /** Presses [button]. With an [activityId], nothing is sent if the hub says something else is on. */
    fun press(button: LockButton, activityId: String? = null): Result =
        send("api/v1/commands/send", activityId, JSONObject().put("deviceId", button.deviceId).put("command", button.command)
            .put("transport", button.transport).put("mode", "tap"))

    /** Stops the activity [activityId]. Sent only if the hub confirms that it is the one on. */
    fun stop(activityId: String): Result =
        send("api/v1/activities/run", activityId, JSONObject().put("activityId", STOP_ID), mustConfirm = true)

    /**
     * The POST is sent at most once, whatever happens to its answer. All the calls share one budget,
     * so a button press never outlasts the ~10 s a broadcast is allowed.
     */
    private fun send(path: String, activityId: String?, body: JSONObject, mustConfirm: Boolean = false): Result {
        val deadline = System.nanoTime() + budgetMs * 1_000_000
        return try {
            // Reading the session changes nothing, so it gets one more try. The command never does.
            val session = try {
                request("GET", "api/v1/session", null, null, deadline)
            } catch (e: java.io.IOException) {
                request("GET", "api/v1/session", null, null, deadline)
            }
            if (session.status != 200) return failed(session.status)
            val info = JSONObject(session.body)
            val role = info.optString("role")
            if (role == "pending") return Result.Failed("Waiting for the hub's owner to approve this phone.")
            if (role != "owner" && role != "control") return Result.Failed("This phone isn't paired with the hub yet.")
            if (activityId != null) {
                val current = currentActivity(deadline)
                if (current != null && current != activityId) return Result.ActivityChanged
                // Stop ends whatever is on, so "can't say" is not good enough for it.
                if (current == null && mustConfirm) return Result.Failed("Can't tell what is on. Open the app to stop it.")
            }
            val sent = request("POST", path, body.toString(), info.optString("csrf"), deadline)
            if (sent.status in 200..299) Result.Sent else failed(sent.status)
        } catch (e: java.io.IOException) {
            Result.Failed("Couldn't reach the hub.")
        } catch (e: org.json.JSONException) {
            Result.Failed("The hub sent something unexpected.")
        }
    }

    /**
     * The id of the activity that is on, or null if the hub can't say (which it does with an empty id,
     * after a restart or a failed switch; after a Stop it reports "power-off"). It is asked
     * once, with only part of the time left, so a silent answer still leaves time for the command.
     */
    private fun currentActivity(deadline: Long): String? = try {
        val reply = request("GET", "api/v1/activities/state", null, null, deadline, STATE_MAX_MS)
        // Only a text counts: a missing or null id is no answer, not "nothing is on".
        val id = if (reply.status == 200) JSONObject(reply.body).opt("activityId") as? String else null
        // Cleaned the same way as the remembered id (RunningActivity.parse).
        id?.filter { !it.isISOControl() }?.trim()?.takeIf { it.isNotEmpty() }
    } catch (e: java.io.IOException) {
        null
    } catch (e: org.json.JSONException) {
        null
    }

    private fun failed(status: Int) = Result.Failed(when (status) {
        401 -> "This phone isn't paired with the hub yet."
        403 -> "The hub refused the request."
        409, 429 -> "The hub is busy. Try again in a moment."
        else -> "The hub answered with an error ($status)."
    })

    private fun request(method: String, path: String, body: String?, csrf: String?, deadline: Long, maxMs: Long = Long.MAX_VALUE): HubHttp.Reply {
        val left = (deadline - System.nanoTime()) / 1_000_000
        if (left <= 0) throw java.net.SocketTimeoutException("out of time")
        // The timeout applies to connecting and to reading separately, so a quarter each leaves at least
        // half of what is left after a capped request. Never 0, which means no timeout.
        val timeout = if (maxMs == Long.MAX_VALUE) left else minOf(maxMs, left / 4).coerceAtLeast(1)
        return http.request(method, path, body, csrf, timeout)
    }

    private companion object {
        const val STATE_MAX_MS = 2000L
        /** The hub's id for "nothing on": running it stops whatever is. */
        const val STOP_ID = "-1"
    }
}

/** One request to the hub with the pairing cookie: JSON in, status and body out. Pure JVM. */
class HubHttp(hubUrl: String, private val cookie: String?) {
    class Reply(val status: Int, val body: String)

    private val base = if (hubUrl.endsWith("/")) hubUrl else "$hubUrl/"

    fun request(method: String, path: String, body: String?, csrf: String?, timeoutMs: Long): Reply {
        val connection = URL(base + path).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.connectTimeout = minOf(3000L, timeoutMs).toInt()
            connection.readTimeout = timeoutMs.toInt()
            connection.instanceFollowRedirects = false
            if (!cookie.isNullOrBlank()) connection.setRequestProperty("Cookie", cookie)
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.setRequestProperty("X-Harmony-CSRF", csrf ?: "")
                val bytes = body.toByteArray()
                // Without this HttpURLConnection may send a POST a second time by itself when the
                // hub hangs up unanswered. A streamed body can't be replayed.
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
            }
            val status = connection.responseCode
            val stream = if (status >= 400) connection.errorStream else connection.inputStream
            return Reply(status, stream?.bufferedReader()?.use { it.readText() } ?: "")
        } finally {
            connection.disconnect()
        }
    }
}
