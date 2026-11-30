package com.sandvault.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager

class SandApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        // The channel the Go server on the phone used, before that mode was native.
        nm.deleteNotificationChannel("server")
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_DOWNLOADS, getString(R.string.channel_downloads), NotificationManager.IMPORTANCE_LOW),
        )
    }

    companion object {
        const val CHANNEL_DOWNLOADS = "downloads"
    }
}
