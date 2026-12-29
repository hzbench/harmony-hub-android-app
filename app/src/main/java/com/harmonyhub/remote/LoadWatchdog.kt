package com.harmonyhub.remote

/**
 * Keeps the app's loading screen from waiting on a hub that has gone quiet: gives up on a load
 * after a few seconds, and asks for another one every few seconds while the screen is in front.
 * Kept free of Android classes so it can be unit-tested on the JVM.
 *
 * The hub gets [ANSWER_MS] to answer at all, and [PAGE_MS] from its answer to deliver the rest of
 * the page, so a slow link isn't mistaken for a missing hub.
 *
 * WebView also reports a *cancelled* load as finished, possibly after the load that replaced it
 * has begun, so its callbacks alone prove nothing. The screen asks the document itself
 * ([MARK_OLD_JS], [IS_NEW_JS]); that reply arrives later, so it carries the [attempt] it was
 * asked for and counts for nothing once that attempt is over.
 */
class LoadWatchdog(
    private val timer: Timer,
    /** The load ran out of time; [Boolean] says whether the hub had answered. Stop it and say so. */
    private val onTimeout: (Boolean) -> Unit,
    /** Load the hub's page again. */
    private val onRetry: () -> Unit
) {
    /** One pending action at a time: starting another replaces it. */
    interface Timer {
        fun start(delayMs: Long, action: () -> Unit)
        fun cancel()
    }

    private enum class Phase { IDLE, ASKED, ANSWERED, WAITING }

    private var phase = Phase.IDLE
    private var inFront = false

    /** Changes whenever a load starts or fails. */
    var attempt = 0
        private set

    val awaitingAnswer: Boolean get() = phase == Phase.ASKED

    /** The app asked for the page; any load before it is over. */
    fun started() = enter(Phase.ASKED, newAttempt = true)

    /** The hub's page began to arrive. */
    fun answered(attempt: Int) {
        if (attempt == this.attempt && phase == Phase.ASKED) enter(Phase.ANSWERED)
    }

    /** The page is there. Returns false when that was about a load that is already over. */
    fun finished(attempt: Int): Boolean {
        if (attempt != this.attempt) return false
        enter(Phase.IDLE)
        return true
    }

    /** The load failed. An error the hub itself sent is not worth repeating ([retry] false). */
    fun failed(retry: Boolean) = enter(if (retry) Phase.WAITING else Phase.IDLE, newAttempt = true)

    /** The screen came to the front: a load still under way gets its full time, a failed one is repeated now. */
    fun foreground() {
        inFront = true
        if (phase == Phase.WAITING) onRetry() else arm()
    }

    /** The screen left: no timeouts and no retries until it is back. */
    fun background() {
        inFront = false
        timer.cancel()
    }

    private fun enter(next: Phase, newAttempt: Boolean = false) {
        phase = next
        if (newAttempt) attempt++
        arm()
    }

    private fun arm() {
        timer.cancel()
        if (!inFront) return
        when (phase) {
            Phase.IDLE -> Unit
            Phase.ASKED -> timer.start(ANSWER_MS) { timedOut(false) }
            Phase.ANSWERED -> timer.start(PAGE_MS) { timedOut(true) }
            Phase.WAITING -> timer.start(RETRY_MS) { onRetry() }
        }
    }

    private fun timedOut(answered: Boolean) {
        failed(retry = true)
        onTimeout(answered)
    }

    companion object {
        const val ANSWER_MS = 8_000L
        const val PAGE_MS = 30_000L
        const val RETRY_MS = 5_000L

        /** Run just before a load: marks the document that load is to replace. */
        const val MARK_OLD_JS = "document.harmonyOld = true"

        /**
         * "true" only in a page that arrived since: not in the marked one a cancelled load leaves
         * behind, nor in the browser's own blank and error pages.
         */
        const val IS_NEW_JS = "!document.harmonyOld && /^https?:$/.test(location.protocol)"
    }
}
