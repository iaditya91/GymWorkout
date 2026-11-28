package com.example.gymworkout.notification

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Re-posts the persistent progress notification. Triggered by:
 *  - the notification's delete intent (Android 14+ lets users swipe away ongoing notifications),
 *  - the midnight alarm (new day → fresh numbers),
 *  - the periodic safety-net alarm,
 *  - app updates (MY_PACKAGE_REPLACED), which clear our alarms.
 *
 * If the user has turned the feature off in settings, this cancels the alarms and does nothing.
 */
class ProgressNotificationRestartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                ProgressNotification.handleBroadcast(context, intent?.action)
            } catch (e: Exception) {
                Log.w("ProgressNotification", "Failed to re-post progress notification", e)
            } finally {
                pending.finish()
            }
        }
    }
}
