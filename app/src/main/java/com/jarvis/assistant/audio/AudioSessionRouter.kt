package com.jarvis.assistant.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build

/**
 * Configures communication audio mode, transient audio focus, and speakerphone routing for AEC.
 */
class AudioSessionRouter(context: Context) {

    private val audioManager =
        context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private var focusRequest: AudioFocusRequest? = null
    private var previousMode: Int = AudioManager.MODE_NORMAL
    private var acquired = false
    private var busyCallMode = false

    fun acquire(isBusyCall: Boolean = false) {
        if (acquired) return
        acquired = true
        busyCallMode = isBusyCall

        if (isBusyCall) {
            // During an active SIM/VoIP call, do NOT steal audio focus or overwrite
            // MODE_IN_CALL — just keep speakerphone routed so both sides can hear clearly.
            routeSpeakerIfNoHeadset()
            return
        }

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
        busyCallMode = false

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { audioManager.clearCommunicationDevice() }
        } else {
            @Suppress("DEPRECATION")
            runCatching { audioManager.isSpeakerphoneOn = false }
        }

        if (!wasBusyCall) {
            runCatching { audioManager.mode = previousMode }
        }
        focusRequest?.let { req ->
            runCatching { audioManager.abandonAudioFocusRequest(req) }
        }
        focusRequest = null
    }

    private fun hasExternalOutputHeadset(): Boolean {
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
