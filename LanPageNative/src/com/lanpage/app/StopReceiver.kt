package com.lanpage.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Handles the notification's "停止共享" action without starting a background service. */
class StopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        ServerController.stop()
        try {
            context.stopService(Intent(context, LanPageService::class.java))
        } catch (_: Throwable) {
        }
    }
}