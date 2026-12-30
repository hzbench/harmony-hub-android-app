package com.harmonyhub.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LoadWatchdogTest {
    private class FakeTimer : LoadWatchdog.Timer {
        var delay: Long? = null
        private var action: (() -> Unit)? = null
        override fun start(delayMs: Long, action: () -> Unit) { delay = delayMs; this.action = action }
        override fun cancel() { delay = null; action = null }
        fun fire() { val due = action!!; cancel(); due() }
    }

    private val timer = FakeTimer()
    private val timeouts = mutableListOf<Boolean>()
    private var retries = 0
    // Like the activity: a retry is a new load.
    private val dog: LoadWatchdog = LoadWatchdog(timer, { timeouts += it }, { retry() })
    private fun retry() { retries++; dog.started() }

    @Test fun aSilentHubTimesOutAndIsAskedAgainForAsLongAsItTakes() {
        dog.foreground()
        dog.started()
        repeat(3) { n ->
            assertEquals(LoadWatchdog.ANSWER_MS, timer.delay)
            timer.fire()
            assertEquals(n + 1, timeouts.size)
            assertEquals(LoadWatchdog.RETRY_MS, timer.delay)
            timer.fire()
            assertEquals(n + 1, retries)
        }
        assertFalse(timeouts.any { it })
    }

    @Test fun aLoadedPageStopsEverything() {
        dog.foreground()
        dog.started()
        assertTrue(dog.finished(dog.attempt))
        assertNull(timer.delay)
    }

    @Test fun anAnswerGivesTheRestOfThePageLonger() {
        dog.foreground()
        dog.started()
        assertTrue(dog.awaitingAnswer)
        dog.answered(dog.attempt)
        assertFalse(dog.awaitingAnswer)
        assertEquals(LoadWatchdog.PAGE_MS, timer.delay)
        timer.fire()
        assertEquals(listOf(true), timeouts)
        assertEquals(LoadWatchdog.RETRY_MS, timer.delay)
    }

    @Test fun aReplyAboutAReplacedLoadLeavesTheNewLoadsTimeoutRunning() {
        dog.foreground()
        dog.started()
        val replaced = dog.attempt
        dog.started()   // "Try again" or a new address during an automatic retry
        dog.answered(replaced)
        assertFalse(dog.finished(replaced))
        assertTrue(dog.awaitingAnswer)
        assertEquals(LoadWatchdog.ANSWER_MS, timer.delay)
    }

    @Test fun aReplyThatArrivesAfterTheTimeoutDoesNotStopTheRetry() {
        dog.foreground()
        dog.started()
        val late = dog.attempt
        timer.fire()
        dog.answered(late)
        assertFalse(dog.finished(late))
        assertEquals(LoadWatchdog.RETRY_MS, timer.delay)
    }

    @Test fun aReportedErrorIsRetriedWithoutATimeout() {
        dog.foreground()
        dog.started()
        dog.failed(retry = true)
        assertTrue(timeouts.isEmpty())
        assertEquals(LoadWatchdog.RETRY_MS, timer.delay)
    }

    @Test fun anErrorTheHubSentIsNotRetriedEvenOnReturning() {
        dog.foreground()
        dog.started()
        dog.failed(retry = false)
        assertNull(timer.delay)
        dog.background()
        dog.foreground()
        assertEquals(0, retries)
        assertNull(timer.delay)
    }

    @Test fun nothingRunsInTheBackground() {
        dog.foreground()
        dog.started()
        dog.background()
        assertNull(timer.delay)
        dog.failed(retry = true)   // the load under way failed after the screen left
        assertNull(timer.delay)
        assertEquals(0, retries)
    }

    @Test fun comingBackRetriesAFailedLoadAtOnce() {
        dog.foreground()
        dog.started()
        timer.fire()
        dog.background()
        dog.foreground()
        assertEquals(1, retries)
        assertEquals(LoadWatchdog.ANSWER_MS, timer.delay)
    }

    @Test fun aLoadUnderWayGetsItsFullTimeWhenTheScreenComesToTheFront() {
        dog.started()   // onCreate, before onStart
        assertNull(timer.delay)
        dog.foreground()
        assertEquals(LoadWatchdog.ANSWER_MS, timer.delay)
        assertEquals(0, retries)
    }

    @Test fun aPageThatFinishedInTheBackgroundIsLeftAlone() {
        dog.foreground()
        dog.started()
        dog.background()
        assertTrue(dog.finished(dog.attempt))
        dog.foreground()
        assertNull(timer.delay)
        assertEquals(0, retries)
    }
}
