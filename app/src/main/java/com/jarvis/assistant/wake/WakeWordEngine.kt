package com.jarvis.assistant.wake

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import com.google.gson.JsonParser
import com.jarvis.assistant.data.JarvisConstants
import com.jarvis.assistant.data.JarvisPreferences
import org.vosk.Model
import org.vosk.Recognizer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Offline wake-word listener using Vosk constrained grammar on a custom 16 kHz AudioRecord.
 * Must be stopped synchronously via stopSync() before starting a Gemini Live session.
 */
class WakeWordEngine(
    private val context: Context,
    private val prefs: JarvisPreferences
) {

    private val running = AtomicBoolean(false)
    private val lock = Any()
    private val speakerVerifier = SpeakerVerifier()
    private val ringBuffer = SpeakerVerifier.PcmRingBuffer(SAMPLE_RATE * 2 * 2) // 2 seconds

    private var recordThread: Thread? = null
    private var audioRecord: AudioRecord? = null
    private var recognizer: Recognizer? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var echoCanceler: AcousticEchoCanceler? = null

    fun start(onWakeDetected: () -> Unit, onError: (String) -> Unit): Boolean {
        synchronized(lock) {
            if (running.get()) return true

            val model: Model = try {
                VoskModelLoader.loadOrGet(context)
            } catch (_: Throwable) {
                onError("wake model failed")
                return false
            }

            val grammar = """["hey jarvis","ok jarvis","jarvis","[unk]"]"""
            val rec = try {
                Recognizer(model, SAMPLE_RATE.toFloat(), grammar)
            } catch (_: Throwable) {
                onError("wake init failed")
                return false
            }

            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) {
                runCatching { rec.close() }
                onError("mic unavailable")
                return false
            }
            val bufferSize = maxOf(minBuf, READ_BYTES * 4)

            val record = openAndStartRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, bufferSize)
                ?: openAndStartRecord(MediaRecorder.AudioSource.MIC, bufferSize)

            if (record == null) {
                runCatching { rec.close() }
                onError("wake mic failed")
                return false
            }

            recognizer = rec
            audioRecord = record
            enableNoiseCancellation(record.audioSessionId)
            running.set(true)

            val thread = Thread({
                ringBuffer.clear()
                val buffer = ByteArray(READ_BYTES)
                while (running.get()) {
                    val read = record.read(buffer, 0, buffer.size)
                    if (read <= 0) {
                        if (running.get()) Thread.sleep(10)
                        continue
                    }
                    ringBuffer.append(buffer, read)
                    // Ignore partialResult completely; only fire on finalized exact matches.
                    if (rec.acceptWaveForm(buffer, read)) {
                        val text = extractText(rec.result)
                        if (text in JarvisConstants.WAKE_PHRASES) {
                            val ownerPrint = if (prefs.isVoiceLockEnabled()) prefs.getVoiceprint() else null
                            val allowed = ownerPrint == null ||
                                speakerVerifier.isOwner(ringBuffer.snapshot(), ownerPrint)
                            if (allowed) {
                                running.set(false)
                                onWakeDetected()
                                break
                            }
                            // Non-owner voice detected: silently ignore and keep listening.
                        }
                    }
                }
            }, "JarvisWakeWord")
            recordThread = thread
            thread.start()
            return true
        }
    }

    /**
     * Synchronously stops and releases AudioRecord and closes Recognizer before returning.
     */
    fun stopSync() {
        val threadToJoin: Thread?
        synchronized(lock) {
            running.set(false)
            runCatching { audioRecord?.stop() }
            threadToJoin = recordThread
            recordThread = null
        }

        if (threadToJoin != null && threadToJoin != Thread.currentThread()) {
            runCatching { threadToJoin.join(1000) }
        }

        synchronized(lock) {
            runCatching { echoCanceler?.release() }
            echoCanceler = null
            runCatching { noiseSuppressor?.release() }
            noiseSuppressor = null
            runCatching { audioRecord?.release() }
            audioRecord = null
            runCatching { recognizer?.close() }
            recognizer = null
        }
    }

    fun isRunning(): Boolean = running.get()

    @SuppressLint("MissingPermission")
    private fun openAndStartRecord(source: Int, bufferSize: Int): AudioRecord? {
        val candidate = runCatching {
            AudioRecord(
                source,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )
        }.getOrNull() ?: return null

        if (candidate.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { candidate.release() }
            return null
        }

        val started = runCatching {
            candidate.startRecording()
            candidate.recordingState == AudioRecord.RECORDSTATE_RECORDING
        }.getOrDefault(false)

        if (!started) {
            runCatching { candidate.stop() }
            runCatching { candidate.release() }
            return null
        }
        return candidate
    }

    private fun enableNoiseCancellation(sessionId: Int) {
        if (AcousticEchoCanceler.isAvailable()) {
            runCatching {
                echoCanceler = AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
            }
        }
        if (NoiseSuppressor.isAvailable()) {
            runCatching {
                noiseSuppressor = NoiseSuppressor.create(sessionId)?.apply { enabled = true }
            }
        }
    }

    private fun extractText(jsonResult: String?): String {
        if (jsonResult.isNullOrBlank()) return ""
        return runCatching {
            JsonParser.parseString(jsonResult).asJsonObject
                .get("text")?.asString?.trim()?.lowercase().orEmpty()
        }.getOrDefault("")
    }

    companion object {
        private const val SAMPLE_RATE = 16_000
        private const val READ_BYTES = 3200 // 100 ms @ 16 kHz mono 16-bit
    }
}
