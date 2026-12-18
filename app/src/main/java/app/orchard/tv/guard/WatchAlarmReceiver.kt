package app.orchard.tv.guard

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Wakes Aerial's process when the watch-time reminder or daily limit is due while another app is
 * in the foreground (survives Android 6 background throttling and process kills).
 */
class WatchAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        WatchWatch.onAlarm(context)
    }
}
