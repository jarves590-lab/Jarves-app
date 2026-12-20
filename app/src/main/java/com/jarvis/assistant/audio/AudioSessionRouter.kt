package com.jarvis.assistant.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Build
import android.telephony.TelephonyManager

/**
 * Configures communication audio mode, transient audio focus, and speakerphone routing for AEC,
 * while cooperatively preserving active WhatsApp/Messenger/SIM calls without stealing audio focus.
 */
class AudioSessionRouter(context: Context) {

    private val appContext = context.applicationContext
    private val audioManager =
        appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val telephonyManager =
        appContext.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager

    private var focusRequest: AudioFocusRequest? = null
    private var previousMode: Int = AudioManager.MODE_NORMAL
    private var acquired = false
    private var busyCallMode = false
    @Volatile
    private var ownsCommunicationMode = false
    @Volatile
    private var preservingExternalCall = false

    fun isPreservingExternalCall(): Boolean = preservingExternalCall

    /**
     * Returns true if another app (WhatsApp, Messenger, Telegram, IMO, SIM dialer, etc.)
     * currently owns a voice/VoIP call stream.
     */
    fun isExternalCallActive(ownRecordSessionId: Int = -1): Boolean {
        if (preservingExternalCall) return true
        val mode = audioManager.mode
        if (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE) {
            return true
        }
        if (!ownsCommunicationMode && mode == AudioManager.MODE_IN_COMMUNICATION) {
            return true
        }
        val simCallBusy = runCatching {
            @Suppress("DEPRECATION")
            telephonyManager.callState != TelephonyManager.CALL_STATE_IDLE
        }.getOrDefault(false)
        if (simCallBusy) return true

        val activeConfigs = runCatching { audioManager.activeRecordingConfigurations }.getOrNull()
        if (activeConfigs != null && activeConfigs.any { cfg ->
                val sid = cfg.clientAudioSessionId
                sid != ownRecordSessionId &&
                    !MicRecorder.isOwnSessionId(sid) &&
                    cfg.clientAudioSource == MediaRecorder.AudioSource.VOICE_COMMUNICATION
            }
        ) {
            return true
        }
        return false
    }

    fun acquire(isBusyCall: Boolean = false) {
        if (acquired) return
        acquired = true
        busyCallMode = isBusyCall

        if (isBusyCall) {
            // During an auto-answered Busy Call, do NOT steal audio focus or overwrite
            // MODE_IN_CALL — just keep speakerphone routed so both sides can hear clearly.
            ownsCommunicationMode = false
            preservingExternalCall = true
            routeSpeakerIfNoHeadset()
            return
        }

        if (isExternalCallActive()) {
            // User is actively on a WhatsApp, Messenger, Telegram, or SIM call!
            // Do NOT request audio focus or alter speaker/headset/communication mode so
            // both the ongoing VoIP call and Jarvis can share the microphone simultaneously.
            ownsCommunicationMode = false
            preservingExternalCall = true
            return
        }

        preservingExternalCall = false
        previousMode = audioManager.mode

        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener { }
            .build()
        focusRequest = request
        audioManager.requestAudioFocus(request)

        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        ownsCommunicationMode = true
        routeSpeakerIfNoHeadset()
    }

    fun routeSpeakerIfNoHeadset() {
        val hasExternalHeadset = hasExternalOutputHeadset()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (hasExternalHeadset) {
                audioManager.clearCommunicationDevice()
            } else {
                val speaker = audioManager.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                }
                if (speaker != null) {
                    audioManager.setCommunicationDevice(speaker)
                }
            }
        } else {
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = !hasExternalHeadset
        }
    }

    fun release() {
        if (!acquired) return
        acquired = false
        val wasBusyCall = busyCallMode
        val wasPreservingExternal = preservingExternalCall
        val ownedCommMode = ownsCommunicationMode
        busyCallMode = false
        preservingExternalCall = false
        ownsCommunicationMode = false

        // If the user is still in their own WhatsApp/Messenger/SIM call, leave audio mode
        // and speaker/earpiece/Bluetooth routing completely untouched.
        if (wasPreservingExternal && !wasBusyCall) {
            focusRequest = null
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { audioManager.clearCommunicationDevice() }
        } else {
            @Suppress("DEPRECATION")
            runCatching { audioManager.isSpeakerphoneOn = false }
        }

        if (!wasBusyCall && ownedCommMode) {
            runCatching { audioManager.mode = previousMode }
        }
        focusRequest?.let { req ->
            runCatching { audioManager.abandonAudioFocusRequest(req) }
        }
        focusRequest = null
    }

    fun hasExternalOutputHeadset(): Boolean {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return outputs.any { device ->
            when (device.type) {
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> true
                else -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    device.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            }
        }
    }
}
