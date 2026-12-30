package com.harmonyhub.remote

/**
 * What the volume keys do. The page's hold hooks get one call when a key goes down
 * (window.harmonyVolumeDown) and one when it is let go (window.harmonyVolumeUp); an older hub only
 * has window.harmonyHardwareVolume, which is called on the press and on each key repeat.
 *
 * A hook that returns false says it has no volume target, and the press changes the phone's own
 * volume instead. The page answers after the key event has already been handled, so the app keeps
 * the key and changes the volume itself. Each press asks again. Kept free of Android classes so it
 * can be unit-tested on the JVM.
 */
class VolumeKeys(
    /** Runs a script in the page; the reply is its result as JSON. */
    private val page: (script: String, reply: (String?) -> Unit) -> Unit,
    /** One step of the phone's own volume. */
    private val phone: (Direction) -> Unit
) {
    enum class Direction(val word: String) { UP("up"), DOWN("down") }

    private class Press { var forPhone = false }

    private val held = mutableMapOf<Direction, Press>()

    /** A key-down event; [repeat] is 0 for the first one and counts up while the key is held. */
    fun keyDown(direction: Direction, repeat: Int) {
        if (repeat == 0) {
            release(direction)   // still held means its key-up never arrived
            val press = Press()
            held[direction] = press
            page(pressScript(direction)) { result ->
                if (result == "false") {
                    press.forPhone = true
                    phone(direction)   // also for a tap that is over by now
                }
            }
            return
        }
        // A repeat of a press that was ended (focus lost, say) does nothing.
        val press = held[direction] ?: return
        if (press.forPhone) phone(direction) else page(repeatScript(direction)) {}
    }

    /** The key was let go. */
    fun keyUp(direction: Direction) = release(direction)

    /** The screen lost focus or left: the key-up may never come, so end every hold now. */
    fun releaseAll() = Direction.values().forEach { release(it) }

    private fun release(direction: Direction) {
        if (held.remove(direction) == null) return
        page(releaseScript(direction)) {}
    }

    companion object {
        /** False only when the hook that was called returned false. */
        fun pressScript(direction: Direction) =
            "(function (d) { var f = window.harmonyVolumeDown || window.harmonyHardwareVolume; " +
                "return !f || f(d) !== false; })('${direction.word}')"

        /** Only older hubs repeat from here; a page with hold hooks times its own. */
        fun repeatScript(direction: Direction) =
            "!window.harmonyVolumeDown && window.harmonyHardwareVolume && " +
                "window.harmonyHardwareVolume('${direction.word}')"

        fun releaseScript(direction: Direction) =
            "window.harmonyVolumeUp && window.harmonyVolumeUp('${direction.word}')"
    }
}
