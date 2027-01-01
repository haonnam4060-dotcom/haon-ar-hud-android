package com.haon.arhud

import android.app.Notification
import android.content.Context
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log

/**
 * Forwards phone notifications to the HAON-AR-v2.1 glasses.
 *  - map apps with turn cues -> NAV|<dir>|<dist>|<line>
 *  - everything else       -> MSG|<TAG>|<line1>|<line2>  (ASCII keywords only)
 * Korean text without a mapping is dropped by the ESP32 3x5 font, so common words are
 * translated by HudText; full Korean is sent from the Note card via the FRAME protocol.
 */
class HudNotificationListenerService : NotificationListenerService() {

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val sb = sbn ?: return
        try {
            handle(sb)
        } catch (t: Throwable) {
            Log.w(TAG, "notification handle failed", t)
        }
    }

    private fun handle(sbn: StatusBarNotification) {
        val ctx = applicationContext
        if (!HudPrefs.forwardEnabled(ctx)) return
        if (sbn.packageName == packageName) return

        val ble = BleHudManager.get(ctx)
        if (!ble.isConnected) return

        val notif = sbn.notification ?: return
        val flags = notif.flags
        if ((flags and Notification.FLAG_GROUP_SUMMARY) != 0) return

        val isMap = AppTags.isMap(sbn.packageName)
        if ((flags and Notification.FLAG_ONGOING_EVENT) != 0 && !isMap) return

        val extras = notif.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
        val textMain = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""
        val big = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString() ?: ""
        val text = if (big.isNotEmpty()) big else textMain
        if (title.isBlank() && text.isBlank()) return

        val label = appLabel(sbn.packageName)

        if (!HudPrefs.appAllowed(ctx, sbn.packageName, label)) return
        if (HudPrefs.onlyImportant(ctx) && !isImportant(ctx, sbn, notif, title, text)) return

        // Navigation guidance from map apps -> NAV command
        if (isMap) {
            val nav = NavParser.detect("$title $text")
            if (nav != null) {
                val line = HudText.translate("$text $title").ifEmpty { NavParser.dirPhrase(nav.dir) }
                ble.send(HudProtocol.nav(nav.dir, nav.dist, line))
                return
            }
        }

        val tag = AppTags.tagFor(sbn.packageName, label)
        var l1 = HudText.translate(title)
        var l2 = HudText.translate(text)
        if (l1.isEmpty() && l2.isEmpty()) {
            l1 = tag
            l2 = "NEW MESSAGE"
        } else if (l1.isEmpty()) {
            l1 = tag
        }
        ble.send(HudProtocol.msg(tag, l1, l2))
    }

    private fun isImportant(
        ctx: Context,
        sbn: StatusBarNotification,
        notif: Notification,
        title: String,
        text: String
    ): Boolean {
        if (notif.priority >= Notification.PRIORITY_HIGH) return true
        val cat = notif.category ?: ""
        if (cat == Notification.CATEGORY_CALL ||
            cat == Notification.CATEGORY_MESSAGE ||
            cat == Notification.CATEGORY_ALARM ||
            cat == Notification.CATEGORY_EVENT ||
            cat == Notification.CATEGORY_REMINDER
        ) return true
        if (AppTags.isMap(sbn.packageName)) return true
        val keywords = HudPrefs.keywords(ctx)
        if (keywords.isNotEmpty()) {
            val hay = (title + " " + text).lowercase()
            for (k in keywords) {
                if (k.isNotEmpty() && hay.contains(k.lowercase())) return true
            }
        }
        return false
    }

    private fun appLabel(pkg: String): String? {
        return try {
            val pm = packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (e: Exception) {
            null
        }
    }

    companion object {
        private const val TAG = "HudNotifListener"
    }
}
