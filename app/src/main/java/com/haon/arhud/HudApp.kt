package com.haon.arhud

import android.app.Application

/**
 * Application class: keeps one permanent BLE listener so "FIND" from the glasses
 * rings the phone even when MainActivity is not on screen (the system-bound
 * NotificationListenerService keeps this process alive).
 */
class HudApp : Application() {
    override fun onCreate() {
        super.onCreate()
        BleHudManager.get(this).addListener(object : BleHudManager.Listener {
            override fun onHudState(state: BleHudManager.State, message: String?) {}
            override fun onHudPacket(text: String) {}
            override fun onFindPhone() {
                PhoneFinder.startAlert(this@HudApp)
            }
        })
    }
}
