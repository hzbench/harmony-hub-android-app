package com.harmonyhub.remote

import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DebugLogTest {
    private lateinit var dir: File

    @Before fun setUp() { dir = java.nio.file.Files.createTempDirectory("debuglog").toFile() }
    @After fun tearDown() { dir.deleteRecursively() }

    @Test fun anEntryIsOneLineWithATimeAndATag() {
        val log = LogFile(File(dir, "a/log.txt"), now = { 0L })
        log.append("page", "started\nsecond line")
        val lines = log.read().lines().filter { it.isNotEmpty() }
        assertEquals(1, lines.size)
        assertTrue(lines[0].contains(" page started second line"))
    }

    @Test fun growingPastTheCapDropsTheOldestEntriesAndKeepsTheNewest() {
        val log = LogFile(File(dir, "log.txt"), maxBytes = 2000)
        for (i in 1..200) log.append("t", "entry number $i")
        val text = log.read()
        assertTrue(text.length < 4000)
        assertTrue(text.contains("entry number 200"))
        assertFalse(text.contains("entry number 1\n"))
        assertTrue(text.lines().filter { it.isNotEmpty() }.all { it.contains(" t entry number ") })   // never a half line
    }

    @Test fun clearEmptiesIt() {
        val log = LogFile(File(dir, "log.txt"))
        log.append("t", "x")
        log.clear()
        assertEquals("", log.read())
    }

    @Test fun aLoggedAddressLosesItsQueryAndFragment() {
        assertEquals("http://hub:8080/go/", DebugLog.scrub("http://hub:8080/go/?token=secret#top"))
        assertEquals("?", DebugLog.scrub(null))
    }

    @Test fun offByDefaultLoggingDoesNothing() {
        DebugLog.log("t", "ignored")   // not initialised, not enabled: must not throw
        assertEquals("", DebugLog.text())
    }
}

class ConnectionProbeTest {
    @Test fun reportsEachStepAgainstAWorkingHub() {
        val server = TinyServer { _, path, _, _ ->
            if (path.startsWith("/api/v1/session")) 200 to """{"ok":true,"role":"owner","csrf":"t"}""" else 200 to "<html></html>"
        }
        val said = mutableListOf<String>()
        ConnectionProbe.run("http://127.0.0.1:${server.port}/", null) { said += it }
        server.stop()
        assertTrue(said.any { it.startsWith("address lookup: 127.0.0.1") })
        assertTrue(said.any { it.contains("opened in") })
        assertEquals(ConnectionProbe.REPEATS, said.count { it.contains("GET /api/v1/session") && it.contains(": 200 in") && it.contains("role=owner") })
        assertTrue(said.any { it.contains("GET /go/") && it.contains(": 200 in") })
        assertEquals("test finished", said.last())
    }

    @Test fun saysSoWhenNothingListens() {
        val port = java.net.ServerSocket(0).use { it.localPort }   // free again once closed
        val said = mutableListOf<String>()
        ConnectionProbe.run("http://127.0.0.1:$port/", null) { said += it }
        assertTrue(said.any { it.contains("FAILED") })
        assertTrue(said.last().contains("nothing answers"))
    }

    @Test fun anHttpErrorIsReportedNotHidden() {
        val server = TinyServer { _, _, _, _ -> 503 to "busy" }
        val said = mutableListOf<String>()
        ConnectionProbe.run("http://127.0.0.1:${server.port}/", null) { said += it }
        server.stop()
        assertTrue(said.any { it.contains("GET /api/v1/session") && it.contains(": 503 in") })
    }
}
