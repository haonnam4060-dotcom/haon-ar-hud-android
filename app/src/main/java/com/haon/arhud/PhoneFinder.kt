package com.haon.arhud

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.core.app.NotificationCompat

/**
 * "폰 찾기" alert: rings the default alarm sound (looping, alarm stream at max volume),
 * vibrates, and posts a notification with a "찾았어! (소리 끄기)" button.
 * Triggered when the glasses send "FIND" over TX_CHAR_UUID (GPIO 3 long press).
 */
object PhoneFinder {

    private const val TAG = "PhoneFinder"
    private const val CHANNEL_ID = "find_phone"
    private const val NOTIF_ID = 2102
    private const val ALERT_TIMEOUT_MS = 60_000L

    private val handler = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var appCtx: Context? = null
    private var alarming = false

    private val timeoutRunnable = Runnable { stopAlert(appCtx) }

    fun isAlarming(): Boolean = alarming

    @Synchronized
    fun startAlert(context: Context) {
        val ctx = context.applicationContext
        appCtx = ctx
        alarming = true

        try {
            startSound(ctx)
        } catch (t: Throwable) {
            Log.w(TAG, "sound failed", t)
        }
        try {
            startVibrate(ctx)
        } catch (t: Throwable) {
            Log.w(TAG, "vibrate failed", t)
        }
        try {
            showNotification(ctx)
        } catch (t: Throwable) {
            Log.w(TAG, "notification failed", t)
        }

        handler.removeCallbacks(timeoutRunnable)
        handler.postDelayed(timeoutRunnable, ALERT_TIMEOUT_MS)
    }

    @Synchronized
    fun stopAlert(context: Context?) {
        val ctx = context?.applicationContext ?: appCtx
        handler.removeCallbacks(timeoutRunnable)
        alarming = false
        try {
            player?.stop()
        } catch (t: Throwable) {
            Log.w(TAG, "player.stop", t)
        }
        try {
            player?.release()
        } catch (t: Throwable) {
            Log.w(TAG, "player.release", t)
        }
        player = null
        if (ctx != null) {
            try {
                vibratorOf(ctx)?.cancel()
            } catch (t: Throwable) {
                Log.w(TAG, "vibrator.cancel", t)
            }
            try {
                val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.cancel(NOTIF_ID)
            } catch (t: Throwable) {
                Log.w(TAG, "nm.cancel", t)
            }
        }
    }

    private fun startSound(ctx: Context) {
        val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)

        // Loud: push the alarm stream to its max volume for this alert.
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (am != null) {
            try {
                val max = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
                am.setStreamVolume(AudioManager.STREAM_ALARM, max, 0)
            } catch (t: Throwable) {
                Log.w(TAG, "setStreamVolume", t)
            }
        }

        try {
            player?.stop()
        } catch (t: Throwable) {
            // ignore
        }
        try {
            player?.release()
        } catch (t: Throwable) {
            // ignore
        }
        player = null

        val mp = MediaPlayer()
        mp.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
        )
        mp.setDataSource(ctx, uri)
        mp.isLooping = true
        mp.prepare()
        mp.start()
        player = mp
    }

    @Suppress("DEPRECATION")
    private fun vibratorOf(ctx: Context): Vibrator? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vm = ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            vm?.defaultVibrator
        } else {
            ctx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }

    private fun startVibrate(ctx: Context) {
        val v = vibratorOf(ctx) ?: return
        val pattern = longArrayOf(0, 600, 400, 600, 400)
        v.vibrate(VibrationEffect.createWaveform(pattern, 0))
    }

    private fun showNotification(ctx: Context) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "폰 찾기", NotificationManager.IMPORTANCE_HIGH)
            ch.description = "안경 버튼으로 폰을 찾을 때 울리는 알림"
            ch.setShowBadge(true)
            nm.createNotificationChannel(ch)
        }
        val stopIntent = Intent(ctx, FindStopReceiver::class.java).setAction(FindStopReceiver.ACTION_STOP)
        val pi = PendingIntent.getBroadcast(
            ctx,
            10,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("폰 찾기! 안경에서 신호가 왔어요")
            .setContentText("찾았으면 눌러서 소리를 끄세요")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setOngoing(true)
            .setAutoCancel(false)
            .setContentIntent(pi)
            .addAction(0, "찾았어! (소리 끄기)", pi)
            .build()
        nm.notify(NOTIF_ID, notif)
    }
}
