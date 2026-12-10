package com.harmonyhub.remote

import android.content.Context
import android.os.Build
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * A size-capped text log in a file. When it grows past the cap the oldest half is dropped, so it
 * can be left on for days. Pure JVM so it can be tested.
 */
class LogFile(private val file: File, private val maxBytes: Long = 256 * 1024, private val now: () -> Long = System::currentTimeMillis) {
    private val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    @Synchronized fun append(tag: String, message: String) {
        try {
            file.parentFile?.mkdirs()
            if (file.length() > maxBytes) trim()
            // One line per entry, so a multi-line message can't pass for several events.
            file.appendText("${stamp.format(Date(now()))} $tag ${message.replace('\n', ' ').replace('\r', ' ')}\n")
        } catch (e: java.io.IOException) {
            // A log that can't be written must never take the remote down with it.
        }
    }

    private fun trim() {
        val text = file.readText()
        val cut = text.indexOf('\n', text.length / 2)
        file.writeText(if (cut < 0) "" else text.substring(cut + 1))
    }

    @Synchronized fun read(): String = try { if (file.exists()) file.readText() else "" } catch (e: java.io.IOException) { "" }
    @Synchronized fun clear() { file.delete() }
    val path: File get() = file
}

/**
 * The app's debug log (Settings > Troubleshooting). Off by default and then costs nothing: every
 * call returns at once. When on, the connection's story goes in the file: the page loading, its
 * failures with their reasons, what the page's own requests did, the phone's network, and the
 * result of a connection test. Never logs the pairing cookie or the part of an address after "?".
 */
object DebugLog {
    @Volatile var enabled = false
        private set
    private var sink: LogFile? = null
    private var settings: UpdateSettings? = null

    /** Safe to call from any screen, any number of times. */
    @Synchronized fun init(context: Context) {
        if (sink != null) return
        val app = context.applicationContext
        sink = LogFile(File(File(app.filesDir, "logs"), "debug.log"))
        settings = UpdateSettings(app)
        enabled = settings!!.debugLogging
        if (enabled) header(app)
    }

    @Synchronized fun setEnabled(context: Context, on: Boolean) {
        init(context)
        if (on == enabled) return
        if (on) { enabled = true; header(context.applicationContext) } else log("app", "debug logging turned off")
        enabled = on
        settings?.debugLogging = on
    }

    fun log(tag: String, message: String) {
        if (enabled) sink?.append(tag, message)
    }

    fun text(): String = sink?.read() ?: ""
    fun clear() { sink?.clear() }
    val file: File? get() = sink?.path

    /** An address as the log may show it: no query string or fragment (they can hold tokens). */
    fun scrub(url: String?): String = url?.substringBefore('#')?.substringBefore('?') ?: "?"

    private fun header(app: Context) {
        val version = try { app.packageManager.getPackageInfo(app.packageName, 0).versionName } catch (e: Exception) { "?" }
        sink?.append("app", "--- session: Hub Remote $version, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}, " +
            "hub ${HubAddress.label(app.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE).getString(MainActivity.KEY_HUB_URL, null))}, " +
            "time zone ${java.util.TimeZone.getDefault().id}")
    }
}
