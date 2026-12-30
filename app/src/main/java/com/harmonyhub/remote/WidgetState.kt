package com.harmonyhub.remote

/**
 * What the home-screen widget shows: the activity that is on with those of its volume and mute
 * buttons the hub offers (and Stop), or that nothing is running. Kept free of Android classes
 * so it can be unit-tested on the JVM.
 */
sealed class WidgetState {
    object NothingRunning : WidgetState()

    /** [buttons] has only keys from [KEYS], each at most once. */
    data class Running(val name: String, val buttons: Map<String, LockButton>) : WidgetState()

    companion object {
        /** The buttons the widget has room for besides Stop, in the order shown. */
        val KEYS = listOf("volumedown", "mute", "volumeup")

        fun of(running: RunningActivity?): WidgetState =
            if (running == null) NothingRunning
            else Running(running.name, KEYS.mapNotNull { key -> running.button(key)?.let { key to it } }.toMap())
    }
}
