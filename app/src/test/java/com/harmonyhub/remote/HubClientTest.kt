package com.harmonyhub.remote

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** A one-thread HTTP server on a plain socket (the JDK's own is not on the unit-test classpath). */
internal class TinyServer(private val respond: (method: String, path: String, headers: Map<String, String>, body: String) -> Pair<Int, String>) {
    private val socket = java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
    val port get() = socket.localPort
    private val thread = Thread {
        try {
            while (!socket.isClosed) {
                val client = socket.accept()
                client.use {
                    val input = it.getInputStream().bufferedReader()
                    val line = input.readLine() ?: return@use
                    val (method, path) = line.split(" ").let { p -> p[0] to p[1] }
                    val headers = mutableMapOf<String, String>()
                    while (true) {
                        val header = input.readLine()
                        if (header.isNullOrEmpty()) break
                        headers[header.substringBefore(":").lowercase()] = header.substringAfter(":").trim()
                    }
                    val length = headers["content-length"]?.toInt() ?: 0
                    val body = CharArray(length).also { buf -> input.read(buf, 0, length) }.concatToString()
                    val (status, reply) = respond(method, path, headers, body)
                    if (status == DROP) return@use   // hang up without answering
                    val bytes = reply.toByteArray()
                    it.getOutputStream().write("HTTP/1.1 $status X\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray() + bytes)
                }
            }
        } catch (e: java.io.IOException) {
            // closed
        }
    }.apply { isDaemon = true; start() }
    // Waits for the accept loop to end, so a request sent right after stop() finds nothing listening (not a half-closed server).
    fun stop() { socket.close(); thread.join(2000) }
    companion object { const val DROP = 0 }
}

class HubClientTest {
    private lateinit var server: TinyServer
    private val seen = mutableListOf<Triple<String, String, Map<String, String>>>()   // method, path, headers
    private val bodies = mutableListOf<String>()
    private var sessionStatus = 200
    private var sessionBody = """{"ok":true,"role":"owner","csrf":"token-123"}"""
    private var sendStatus = 202
    private var sessionDelayMs = 0L
    private var sessionDrops = 0   // how many session requests are hung up on before one is answered
    private var stateStatus = 200
    private var stateBody = """{"activityId":"watch"}"""
    private var stateDelayMs = 0L
    private val button = LockButton("volumeup", "Volume up", "1", "VolumeUp", "ir")

    @Before fun start() {
        server = TinyServer { method, path, headers, body ->
            seen.add(Triple(method, path, headers))
            if (sessionDelayMs > 0) Thread.sleep(sessionDelayMs)
            bodies.add(body)
            if (path == "/api/v1/session" && sessionDrops > 0) { sessionDrops--; TinyServer.DROP to "" }
            else if (path == "/api/v1/session") sessionStatus to sessionBody
            else if (path == "/api/v1/activities/state") { Thread.sleep(stateDelayMs); stateStatus to stateBody }
            else sendStatus to """{"id":"op1"}"""
        }
    }

    @After fun stop() = server.stop()

    private fun url() = "http://127.0.0.1:${server.port}/"

    @Test fun readsTheTokenThenSendsTheCommandWithTheCookie() {
        val result = HubClient(url(), "harmony=secret").press(button)
        assertEquals(HubClient.Result.Sent, result)
        assertEquals(listOf("GET" to "/api/v1/session", "POST" to "/api/v1/commands/send"), seen.map { it.first to it.second })
        assertTrue(seen.all { it.third["cookie"] == "harmony=secret" })
        assertEquals("token-123", seen[1].third["x-harmony-csrf"])
        assertEquals("application/json", seen[1].third["content-type"])
        val sent = org.json.JSONObject(bodies[1])
        assertEquals(listOf("1", "VolumeUp", "ir", "tap"), listOf("deviceId", "command", "transport", "mode").map { sent.getString(it) })
    }

    @Test fun worksWithoutACookieHeaderWhenThereIsNone() {
        assertEquals(HubClient.Result.Sent, HubClient(url(), null).press(button))
        assertTrue(seen.none { it.third.containsKey("cookie") })
    }

    @Test fun anUnpairedPhoneIsToldSoAndSendsNothing() {
        sessionStatus = 401
        val result = HubClient(url(), "harmony=old").press(button) as HubClient.Result.Failed
        assertTrue(result.message.contains("paired"))
        assertEquals(1, seen.size)
        sessionStatus = 200; sessionBody = """{"role":"pending","csrf":"x"}"""
        seen.clear()
        assertTrue("a phone waiting for approval is told so", (HubClient(url(), "harmony=x").press(button) as HubClient.Result.Failed).message.contains("approve"))
        assertEquals(1, seen.size)
    }

    @Test fun aRefusedCommandIsAFailure() {
        sendStatus = 403
        assertEquals("The hub refused the request.", (HubClient(url(), "harmony=a").press(button) as HubClient.Result.Failed).message)
        sendStatus = 500
        assertTrue((HubClient(url(), "harmony=a").press(button) as HubClient.Result.Failed).message.contains("500"))
    }

    @Test fun aBusyHubIsToldPlainly() {
        for (status in listOf(409, 429)) {
            sendStatus = status
            assertEquals("The hub is busy. Try again in a moment.", (HubClient(url(), "harmony=a").press(button) as HubClient.Result.Failed).message)
        }
    }

    @Test fun aSlowHubFailsWithinTheBudgetInsteadOfHanging() {
        sessionDelayMs = 2000
        val started = System.nanoTime()
        val result = HubClient(url(), "harmony=a", budgetMs = 400).press(button)
        val tookMs = (System.nanoTime() - started) / 1_000_000
        assertEquals("Couldn't reach the hub.", (result as HubClient.Result.Failed).message)
        assertTrue("gave up after $tookMs ms", tookMs < 1500)
    }

    @Test fun anUnreachableHubIsAFailureNotACrash() {
        val dead = url()
        server.stop()
        assertEquals("Couldn't reach the hub.", (HubClient(dead, "harmony=a").press(button) as HubClient.Result.Failed).message)
    }

    @Test fun findHubAsksForTheSessionWithoutACookie() {
        sessionBody = """{"platform":"Harmony Hub"}"""
        assertTrue(HubFinder.answers("127.0.0.1", server.port))
        assertEquals(listOf("GET" to "/api/v1/session"), seen.map { it.first to it.second })
        assertTrue(seen.none { it.third.containsKey("cookie") })
    }

    @Test fun findHubPassesOverWhatIsNotAHub() {
        assertTrue("another service", !HubFinder.answers("127.0.0.1", server.port))
        sessionBody = """{"platform":"Harmony Hub","padding":"${"x".repeat(20_000)}"}"""
        assertTrue("an oversized reply", !HubFinder.answers("127.0.0.1", server.port))
        val port = server.port
        server.stop()
        assertTrue("nothing listening", !HubFinder.answers("127.0.0.1", port))
    }

    @Test fun anUnexpectedReplyIsAFailure() {
        sessionBody = "<html>nope</html>"
        assertEquals("The hub sent something unexpected.", (HubClient(url(), null).press(button) as HubClient.Result.Failed).message)
    }

    // The JDK's HttpURLConnection resends a GET once by itself when the server hangs up, so one
    // attempt by HubClient is two requests here: two drops fail the first attempt, four fail both.
    @Test fun aFailedSessionReadIsTriedAgainOnce() {
        sessionDrops = 2
        assertEquals(HubClient.Result.Sent, HubClient(url(), "harmony=a").press(button))
        assertEquals(listOf("GET", "GET", "GET", "POST"), seen.map { it.first })
    }

    @Test fun aSessionReadThatFailsTwiceGivesUpAndSendsNothing() {
        sessionDrops = 100
        assertEquals("Couldn't reach the hub.", (HubClient(url(), "harmony=a").press(button) as HubClient.Result.Failed).message)
        assertEquals(List(4) { "GET" }, seen.map { it.first })
    }

    @Test fun aCommandThatGetsNoAnswerIsNeverSentAgain() {
        sendStatus = TinyServer.DROP
        assertEquals("Couldn't reach the hub.", (HubClient(url(), "harmony=a").press(button) as HubClient.Result.Failed).message)
        assertEquals(listOf("GET", "POST"), seen.map { it.first })
    }

    private val checkedPress = listOf("GET" to "/api/v1/session", "GET" to "/api/v1/activities/state", "POST" to "/api/v1/commands/send")

    @Test fun theSameActivityStillOnSendsTheCommand() {
        assertEquals(HubClient.Result.Sent, HubClient(url(), "harmony=secret").press(button, "watch"))
        assertEquals(checkedPress, seen.map { it.first to it.second })
        assertEquals("harmony=secret", seen[1].third["cookie"])
    }

    @Test fun aChangedOrStoppedActivitySendsNothing() {
        for (body in listOf("""{"activityId":"music"}""", """{"activityId":"power-off"}""")) {
            stateBody = body
            seen.clear()
            assertEquals(HubClient.Result.ActivityChanged, HubClient(url(), "harmony=a").press(button, "watch"))
            assertEquals(listOf("GET", "GET"), seen.map { it.first })
        }
    }

    @Test fun aStateThatCannotBeReadSendsTheCommandAsBefore() {
        val unreadable = listOf(
            401 to """{"activityId":"music"}""", 404 to "", 500 to "oops", 200 to "<html>nope</html>",
            200 to "{}", 200 to """{"activityId":null}""", 200 to """{"activityId":7}""", 200 to """{"activityId":""}""",
        )
        for ((status, body) in unreadable) {
            stateStatus = status; stateBody = body
            seen.clear()
            assertEquals("$status $body", HubClient.Result.Sent, HubClient(url(), "harmony=a").press(button, "watch"))
            assertEquals(checkedPress, seen.map { it.first to it.second })
        }
        stateStatus = TinyServer.DROP
        seen.clear()
        assertEquals(HubClient.Result.Sent, HubClient(url(), "harmony=a").press(button, "watch"))
        assertEquals(1, seen.count { it.first == "POST" })
    }

    @Test fun aSilentStateReadLeavesTimeForTheCommand() {
        stateDelayMs = 1500   // the one-thread server only gets to the command after this
        val started = System.nanoTime()
        assertEquals(HubClient.Result.Sent, HubClient(url(), "harmony=a", budgetMs = 2500).press(button, "watch"))
        val tookMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("took $tookMs ms", tookMs < 2500)
    }

    @Test fun theStateReadAndCommandShareTheBudget() {
        stateDelayMs = 3000
        val started = System.nanoTime()
        val result = HubClient(url(), "harmony=a", budgetMs = 800).press(button, "watch")
        val tookMs = (System.nanoTime() - started) / 1_000_000
        assertEquals("Couldn't reach the hub.", (result as HubClient.Result.Failed).message)
        assertTrue("gave up after $tookMs ms", tookMs < 2000)
    }

    @Test fun aCheckedCommandThatGetsNoAnswerIsNeverSentAgain() {
        sendStatus = TinyServer.DROP
        assertEquals("Couldn't reach the hub.", (HubClient(url(), "harmony=a").press(button, "watch") as HubClient.Result.Failed).message)
        assertEquals(checkedPress, seen.map { it.first to it.second })
    }

    private val checkedStop = checkedPress.dropLast(1) + ("POST" to "/api/v1/activities/run")

    @Test fun stopRunsTheOffActivityWithTheSameHeaders() {
        assertEquals(HubClient.Result.Sent, HubClient(url(), "harmony=secret").stop("watch"))
        assertEquals(checkedStop, seen.map { it.first to it.second })
        assertTrue(seen.all { it.third["cookie"] == "harmony=secret" })
        assertEquals("token-123", seen[2].third["x-harmony-csrf"])
        assertEquals("application/json", seen[2].third["content-type"])
        assertEquals("""{"activityId":"-1"}""", bodies[2])
    }

    @Test fun stopSendsNothingWhenSomethingElseIsOn() {
        for (body in listOf("""{"activityId":"music"}""", """{"activityId":"power-off"}""")) {
            stateBody = body
            seen.clear()
            assertEquals(HubClient.Result.ActivityChanged, HubClient(url(), "harmony=a").stop("watch"))
            assertEquals(listOf("GET", "GET"), seen.map { it.first })
        }
    }

    @Test fun stopNeedsTheHubToConfirmWhatIsOn() {
        for ((status, body) in listOf(200 to """{"activityId":""}""", 500 to "oops", TinyServer.DROP to "")) {
            stateStatus = status; stateBody = body
            seen.clear()
            val result = HubClient(url(), "harmony=a").stop("watch")
            assertEquals("Can't tell what is on. Open the app to stop it.", (result as HubClient.Result.Failed).message)
            assertEquals(0, seen.count { it.first == "POST" })
        }
    }

    @Test fun aStopThatFailsOrGetsNoAnswerIsNeverSentAgain() {
        for ((status, message) in listOf(TinyServer.DROP to "Couldn't reach the hub.", 409 to "The hub is busy. Try again in a moment.", 403 to "The hub refused the request.")) {
            sendStatus = status
            seen.clear()
            assertEquals(message, (HubClient(url(), "harmony=a").stop("watch") as HubClient.Result.Failed).message)
            assertEquals(checkedStop, seen.map { it.first to it.second })
        }
    }

    @Test fun anUnpairedPhoneCannotStop() {
        sessionStatus = 401
        assertTrue((HubClient(url(), null).stop("watch") as HubClient.Result.Failed).message.contains("paired"))
        assertEquals(listOf("GET"), seen.map { it.first })
    }

    @Test fun addsTheTrailingSlashItNeeds() {
        assertEquals(HubClient.Result.Sent, HubClient(url().removeSuffix("/"), null).press(button))
    }
}
