package com.jarvis.assistant.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.TelephonyManager

/**
 * Listens for incoming phone calls while Busy Call Mode is enabled.
 * Automatically answers the call, routes audio to speakerphone, and hands off
 * to Jarvis's live voice assistant so it can greet the caller, understand their need,
 * respond thoughtfully, and save a [CALL NOTE] summary for the owner.
 *
 * Note: Because Android blocks regular apps from injecting directly into the SIM
 * call audio uplink, this free mode uses the phone's speakerphone + mic path.
 */
class CallReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
        val controller = JarvisController.getInstance(context.applicationContext)

        if (!controller.prefs.isBusyCallModeEnabled()) return

        when (state) {
            TelephonyManager.EXTRA_STATE_RINGING -> {
                controller.onIncomingCallWhileBusy()
            }
            TelephonyManager.EXTRA_STATE_IDLE -> {
                controller.onCallEndedWhileBusy()
            }
        }
    }
}
