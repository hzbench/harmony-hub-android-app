package com.harmonyhub.remote

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.os.Build

/**
 * The notification of remote buttons (volume, play, mute, OK) that stays on the lock screen while an
 * activity is on. The hub's page says what is running (see MainActivity's bridge); a
 * button press goes to [LockScreenReceiver], which works with or without the app open.
 */
object LockScreen {
    // Silent notifications are hidden from many lock screens, so this channel is a normal
    // one that never makes a sound, buzz or light. (A channel's importance can't be raised
    // after it exists, hence a new id; the old silent one is removed.)
    private const val CHANNEL_ID = "remote_controls_lock"
    private const val OLD_CHANNEL_ID = "remote_controls"
    private const val NOTIFICATION_ID = 1
    const val ACTION_PRESS = "com.harmonyhub.remote.PRESS"
    const val EXTRA_INDEX = "index"
    /** The running activity, kept so a button still works after the app's process has gone. */
    const val KEY_RUNNING = "running_activity"
    private const val KEY_CHANNEL_MIGRATED = "lock_channel_migrated"

    fun canNotify(context: Context): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    /** Shows the buttons for [running] (here and on the home-screen widget), or removes them when nothing is. */
    @Synchronized
    fun update(context: Context, running: RunningActivity?) {
        val prefs = context.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
        val manager = context.getSystemService(NotificationManager::class.java)
        val json = running?.toJson()
        // The page may announce the same thing again; nothing to redo while it is already showing.
        if (json != null && json == prefs.getString(KEY_RUNNING, null) &&
            manager.activeNotifications.any { it.id == NOTIFICATION_ID }) return
        prefs.edit().apply { if (json == null) remove(KEY_RUNNING) else putString(KEY_RUNNING, json) }.apply()
        // Before the permission check: the widget needs no permission.
        RemoteWidget.show(context, running)
        if (running == null || !canNotify(context)) {
            manager.cancel(NOTIFICATION_ID)
            return
        }
        if (!prefs.getBoolean(KEY_CHANNEL_MIGRATED, false)) {
            manager.deleteNotificationChannel(OLD_CHANNEL_ID)
            prefs.edit().putBoolean(KEY_CHANNEL_MIGRATED, true).apply()
        }
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getString(R.string.lock_screen_channel), NotificationManager.IMPORTANCE_DEFAULT).apply {
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
                setShowBadge(false)
            }
        )
        manager.notify(NOTIFICATION_ID, build(context, running))
    }

    /** Opens the app, or brings it back as it was. */
    fun openApp(context: Context): PendingIntent = PendingIntent.getActivity(
        context, 0,
        Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_IMMUTABLE,
    )

    private fun build(context: Context, running: RunningActivity): Notification {
        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_remote)
            .setContentTitle(running.name)
            .setContentText(context.getString(R.string.lock_screen_text))
            .setContentIntent(openApp(context))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setStyle(Notification.MediaStyle().setShowActionsInCompactView(*running.compactButtons().toIntArray()))
        running.buttons.forEachIndexed { index, button ->
            val press = PendingIntent.getBroadcast(
                context, index,
                Intent(ACTION_PRESS).setComponent(ComponentName(context, LockScreenReceiver::class.java)).putExtra(EXTRA_INDEX, index),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            builder.addAction(Notification.Action.Builder(Icon.createWithResource(context, iconFor(button.key)), button.label, press).build())
        }
        return builder.build()
    }

    private fun iconFor(key: String) = when (key) {
        "volumedown" -> R.drawable.ic_lock_volume_down
        "volumeup" -> R.drawable.ic_lock_volume_up
        "mute" -> R.drawable.ic_lock_mute
        "ok" -> R.drawable.ic_lock_ok
        else -> R.drawable.ic_lock_play
    }

    /** Removes the buttons, unless the app has remembered something else since [json] was read. */
    @Synchronized
    private fun forget(context: Context, json: String?) {
        val prefs = context.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getString(KEY_RUNNING, null) == json) update(context, null)
    }

    /** Presses button [index] of the remembered running activity. Blocking: call off the main thread. */
    fun press(context: Context, index: Int, cookie: String?, budgetMs: Long): HubClient.Result =
        press(context, cookie, budgetMs) { it.buttons.getOrNull(index) }

    /** Presses the button called [key] (the widget's way to name one). Blocking, like the other. */
    fun press(context: Context, key: String, cookie: String?, budgetMs: Long): HubClient.Result =
        press(context, cookie, budgetMs) { it.button(key) }

    private fun press(context: Context, cookie: String?, budgetMs: Long, pick: (RunningActivity) -> LockButton?): HubClient.Result =
        send(context, cookie, budgetMs) { hub, running ->
            pick(running)?.let { hub.press(it, running.id) }
                ?: HubClient.Result.Failed(context.getString(R.string.lock_screen_nothing_running))
        }

    /** Stops the remembered running activity, and removes its buttons once the hub has accepted. Blocking. */
    fun stop(context: Context, cookie: String?, budgetMs: Long): HubClient.Result =
        send(context, cookie, budgetMs, forgetWhenSent = true) { hub, running -> hub.stop(running.id) }

    private fun send(
        context: Context, cookie: String?, budgetMs: Long, forgetWhenSent: Boolean = false,
        request: (HubClient, RunningActivity) -> HubClient.Result,
    ): HubClient.Result {
        val prefs = context.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
        val remembered = prefs.getString(KEY_RUNNING, null)
        val running = RunningActivity.parse(remembered)
            ?: return HubClient.Result.Failed(context.getString(R.string.lock_screen_nothing_running))
        val hub = prefs.getString(MainActivity.KEY_HUB_URL, null) ?: return HubClient.Result.Failed(context.getString(R.string.lock_screen_no_hub))
        val result = request(HubClient(hub, cookie, budgetMs), running)
        if (result == HubClient.Result.ActivityChanged || (forgetWhenSent && result == HubClient.Result.Sent)) forget(context, remembered)
        return if (result == HubClient.Result.ActivityChanged) HubClient.Result.Failed(context.getString(R.string.lock_screen_changed)) else result
    }
}
