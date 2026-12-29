package com.harmonyhub.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ScreenOnTest {
    private class FakeTimer : LoadWatchdog.Timer {
        var delay: Long? = null
        var starts = 0
        private var action: (() -> Unit)? = null
        override fun start(delayMs: Long, action: () -> Unit) { delay = delayMs; this.action = action; starts++ }
        override fun cancel() { delay = null; action = null }
        fun fire() { val due = action!!; cancel(); due() }
    }

    private val timer = FakeTimer()
    private val changes = mutableListOf<Boolean>()
    private val screen = ScreenOn(timer) { changes += it }

    @Test fun onlyARemoteKeepsTheScreenOn() {
        screen.foreground()
        assertEquals(emptyList<Boolean>(), changes)
        screen.remoteShown(true)
        assertEquals(listOf(true), changes)
        screen.remoteShown(false)
        assertEquals(listOf(true, false), changes)
    }

    @Test fun fiveMinutesWithoutATouchLetsGo() {
        screen.foreground()
        screen.remoteShown(true)
        assertEquals(5 * 60_000L, timer.delay)
        timer.fire()
        assertEquals(listOf(true, false), changes)
    }

    @Test fun aTouchStartsTheTimeOverAndTakesTheScreenBack() {
        screen.foreground()
        screen.remoteShown(true)
        screen.interaction()
        assertEquals(2, timer.starts)
        assertEquals(listOf(true), changes)
        timer.fire()
        screen.interaction()
        assertEquals(listOf(true, false, true), changes)
        assertEquals(ScreenOn.IDLE_MS, timer.delay)
    }

    @Test fun thePageSayingRemoteAgainGivesNoMoreTime() {
        screen.foreground()
        screen.remoteShown(true)
        screen.remoteShown(true)
        assertEquals(1, timer.starts)
        timer.fire()
        screen.remoteShown(true)
        screen.remoteShown(false)
        screen.remoteShown(true)
        assertEquals(listOf(true, false), changes)
        assertNull(timer.delay)
    }

    @Test fun leavingLetsGoAndComingBackStartsOver() {
        screen.foreground()
        screen.remoteShown(true)
        timer.fire()
        screen.background()
        screen.foreground()
        assertEquals(listOf(true, false, true), changes)
        screen.background()
        assertEquals(listOf(true, false, true, false), changes)
        assertNull(timer.delay)
    }

    @Test fun aBusyPageKeepsTheScreenOnWithoutARemoteOrATouch() {
        screen.foreground()
        screen.pageBusy(true)
        timer.fire()
        assertEquals(listOf(true), changes)
        screen.pageBusy(false)
        assertEquals(listOf(true, false), changes)
    }

    @Test fun nothingRunsInTheBackground() {
        screen.remoteShown(true)
        screen.interaction()
        assertNull(timer.delay)
        assertEquals(emptyList<Boolean>(), changes)
    }
}
