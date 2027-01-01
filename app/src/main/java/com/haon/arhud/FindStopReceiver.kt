package com.haon.arhud

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Stops the "폰 찾기" alarm when Haon taps "찾았어! (소리 끄기)". */
class FindStopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        if (intent == null || intent.action == ACTION_STOP) {
            PhoneFinder.stopAlert(context)
        }
    }

    companion object {
        const val ACTION_STOP = "com.haon.arhud.ACTION_FIND_STOP"
    }
}
