package com.harmonyhub.remote

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.RemoteViews

/**
 * The home-screen widget: volume down, mute, volume up and Stop for the activity that is on.
 * It shows what [LockScreen] remembers and is redrawn by it; it never asks the hub by itself.
 * A tap goes to [LockScreenReceiver], in the same queue as the lock-screen buttons.
 */
class RemoteWidget : AppWidgetProvider() {
    /** The system asks when a widget is added, and after a restart or an app update. */
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val prefs = context.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
        manager.updateAppWidget(ids, build(context, RunningActivity.parse(prefs.getString(LockScreen.KEY_RUNNING, null))))
    }

    companion object {
        const val ACTION_PRESS = "com.harmonyhub.remote.WIDGET_PRESS"
        const val ACTION_STOP = "com.harmonyhub.remote.WIDGET_STOP"
        const val EXTRA_KEY = "key"

        private val VIEWS = mapOf(
            "volumedown" to R.id.widgetVolumeDown,
            "mute" to R.id.widgetMute,
            "volumeup" to R.id.widgetVolumeUp,
        )

        /** Redraws every widget on the home screen, if there are any. */
        fun show(context: Context, running: RunningActivity?) {
            // Null on a device without widgets.
            val manager: AppWidgetManager = AppWidgetManager.getInstance(context) ?: return
            val widget = ComponentName(context, RemoteWidget::class.java)
            if (manager.getAppWidgetIds(widget).isEmpty()) return
            manager.updateAppWidget(widget, build(context, running))
        }

        private fun build(context: Context, running: RunningActivity?): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_remote)
            views.setOnClickPendingIntent(android.R.id.background, LockScreen.openApp(context))
            when (val state = WidgetState.of(running)) {
                WidgetState.NothingRunning -> {
                    views.setTextViewText(R.id.widgetTitle, context.getString(R.string.widget_nothing_running))
                    views.setViewVisibility(R.id.widgetButtons, View.GONE)
                }
                is WidgetState.Running -> {
                    views.setTextViewText(R.id.widgetTitle, state.name)
                    views.setViewVisibility(R.id.widgetButtons, View.VISIBLE)
                    WidgetState.KEYS.forEachIndexed { index, key ->
                        val view = VIEWS.getValue(key)
                        val button = state.buttons[key]
                        views.setViewVisibility(view, if (button == null) View.GONE else View.VISIBLE)
                        if (button != null) {
                            views.setContentDescription(view, button.label)
                            views.setOnClickPendingIntent(view, tap(context, index, Intent(ACTION_PRESS).putExtra(EXTRA_KEY, key)))
                        }
                    }
                    views.setContentDescription(R.id.widgetStop, context.getString(R.string.widget_stop_description, state.name))
                    views.setOnClickPendingIntent(R.id.widgetStop, tap(context, 0, Intent(ACTION_STOP)))
                }
            }
            return views
        }

        private fun tap(context: Context, requestCode: Int, intent: Intent): PendingIntent = PendingIntent.getBroadcast(
            context, requestCode, intent.setComponent(ComponentName(context, LockScreenReceiver::class.java)),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}
