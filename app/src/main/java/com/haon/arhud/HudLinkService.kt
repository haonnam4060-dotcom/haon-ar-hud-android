package com.haon.arhud

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat

/**
 * Foreground service that keeps the BLE link to the glasses alive while Haon walks
 * around (screen off). Started when "안경 연결하기" is tapped, stopped on disconnect
 * (also via the notification's "연결 끊기" action).
 */
class HudLinkService : Service() {

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent != null && intent.action == ACTION_DISCONNECT) {
            BleHudManager.get(this).disconnect()
            stopSelf()
            return START_NOT_STICKY
        }
        if (!goForeground()) {
            stopSelf()
            return START_NOT_STICKY
        }
        BleHudManager.get(this).connect()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(CHANNEL_ID, "HUD 링크", NotificationManager.IMPORTANCE_LOW)
            ch.description = "안경과의 블루투스 연결을 유지하는 알림"
            ch.setShowBadge(false)
            nm?.createNotificationChannel(ch)
        }
    }

    private fun goForeground(): Boolean {
        return try {
            val flagsPi = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val stopIntent = Intent(this, HudLinkService::class.java).setAction(ACTION_DISCONNECT)
            val stopPi = PendingIntent.getService(this, 1, stopIntent, flagsPi)
            val openIntent = Intent(this, MainActivity::class.java)
            val openPi = PendingIntent.getActivity(this, 2, openIntent, flagsPi)
            val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle("HAON-AR HUD 연결 유지 중")
                .setContentText("안경과 연결하는 동안 이 알림이 남아 있어요")
                .setContentIntent(openPi)
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .addAction(0, "연결 끊기", stopPi)
                .build()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
            true
        } catch (t: Throwable) {
            Log.w(TAG, "startForeground failed", t)
            false
        }
    }

    companion object {
        private const val TAG = "HudLinkService"
        const val CHANNEL_ID = "hud_link"
        const val NOTIF_ID = 2101
        const val ACTION_DISCONNECT = "com.haon.arhud.ACTION_DISCONNECT_FROM_LINK"
    }
}
