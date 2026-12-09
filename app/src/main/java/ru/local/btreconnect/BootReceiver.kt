package ru.local.btreconnect

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val prefs = context.getSharedPreferences("p", Context.MODE_PRIVATE)
        if (prefs.getString("mac", null) != null) {
            context.startForegroundService(Intent(context, ReconnectService::class.java))
        }
    }
}
