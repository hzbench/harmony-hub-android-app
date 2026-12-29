package com.harmonyhub.remote

/**
 * Decides whether the screen is to be kept on: only while this screen is in front, a remote is shown,
 * and there was a touch or key in the last [IDLE_MS]. Kept free of Android classes so it can be
 * unit-tested on the JVM.
 */
class ScreenOn(
    private val timer: LoadWatchdog.Timer,
    /** Called only when the answer changes. */
    private val onChange: (Boolean) -> Unit
) {
    private var inFront = false
    private var remote = false
    private var idle = false
    private var busy = false
    private var keepOn = false

    /** The page showed a remote, or left it. Not a touch: saying it again gives no more time. */
    fun remoteShown(shown: Boolean) {
        remote = shown
        update()
    }

    /** The page is uploading a hub update: keep the screen on however long it takes. */
    fun pageBusy(now: Boolean) {
        busy = now
        update()
    }

    /** A touch or key: the time starts over. */
    fun interaction() {
        if (!inFront) return
        idle = false
        timer.start(IDLE_MS) {
            idle = true
            update()
        }
        update()
    }

    /** The screen came to the front, which counts as a touch: someone has just opened it. */
    fun foreground() {
        inFront = true
        interaction()
    }

    /** The screen left: let go, and no timer until it is back. */
    fun background() {
        inFront = false
        timer.cancel()
        update()
    }

    private fun update() {
        val next = inFront && (busy || remote && !idle)
        if (next == keepOn) return
        keepOn = next
        onChange(next)
    }

    companion object {
        const val IDLE_MS = 5 * 60_000L
    }
}
