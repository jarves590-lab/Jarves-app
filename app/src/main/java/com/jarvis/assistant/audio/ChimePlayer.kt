package com.jarvis.assistant.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.sin

/**
 * Plays a brief synthetic two-tone chime while establishing a live session.
 */
object ChimePlayer {

    private const val SAMPLE_RATE = 24_000

    fun playConnectChime() {
        Thread({
            val firstTone = renderTone(freqHz = 587.33, durationMs = 70, gain = 0.14)
            val gap = ByteArray((SAMPLE_RATE * 0.025).toInt() * 2)
            val secondTone = renderTone(freqHz = 880.0, durationMs = 95, gain = 0.14)
            val pcm = firstTone + gap + secondTone

            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()

            val format = AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()

            val track = runCatching {
                AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(pcm.size)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()
            }.getOrNull() ?: return@Thread

            runCatching {
                track.write(pcm, 0, pcm.size)
                track.play()
                Thread.sleep(230)
                track.stop()
                track.release()
            }
        }, "JarvisChime").start()
    }

    private fun renderTone(freqHz: Double, durationMs: Int, gain: Double): ByteArray {
        val sampleCount = (SAMPLE_RATE * durationMs) / 1000
        val out = ByteArray(sampleCount * 2)
        val fadeSamples = (sampleCount * 0.2).toInt().coerceAtLeast(1)

        for (i in 0 until sampleCount) {
            val env = when {
                i < fadeSamples -> i.toDouble() / fadeSamples
                i > sampleCount - fadeSamples -> (sampleCount - i).toDouble() / fadeSamples
                else -> 1.0
            }
            val value = sin(2.0 * PI * freqHz * i / SAMPLE_RATE) * gain * env
            val s = (value * 32767.0).toInt().coerceIn(-32768, 32767)
            out[i * 2] = (s and 0xFF).toByte()
            out[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
        }
        return out
    }
}
