package com.jarvis.assistant.wake

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.SystemClock
import com.google.gson.JsonParser
import com.jarvis.assistant.data.JarvisConstants
import com.jarvis.assistant.data.JarvisPreferences
import com.jarvis.assistant.service.JarvisAccessibilityService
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

    private val appContext = context.applicationContext
    private val audioManager =
        appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private val running = AtomicBoolean(false)
    private val lock = Any()
    private val speakerVerifier = SpeakerVerifier()
    private val ringBuffer = SpeakerVerifier.PcmRingBuffer(SAMPLE_RATE * 2 * 2) // 2 seconds

    private var recordThread: Thread? = null
    @Volatile
    private var audioRecord: AudioRecord? = null
    private var recognizer: Recognizer? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var echoCanceler: AcousticEchoCanceler? = null

    fun start(onWakeDetected: () -> Unit, onError: (String) -> Unit): Boolean {
        return start(onWakeDetected, onError, onWakeWithAudio = null)
    }

    /**
     * Same as [start] but delivers the audio captured after the wake phrase so the caller
     * can hand it to the live session instead of losing the spoken command.
     */
    fun start(
        onWakeDetected: () -> Unit,
        onError: (String) -> Unit,
        onWakeWithAudio: ((ByteArray) -> Unit)? = null
    ): Boolean {
        synchronized(lock) {
            if (running.get()) return true

            val model: Model = try {
                VoskModelLoader.loadOrGet(context)
            } catch (_: Throwable) {
                onError("wake model failed")
                return false
            }

            val grammar = """["hey jarvis","ok jarvis","jarvis","jarves","jarvish","hi jarvis","hello jarvis","[unk]"]"""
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
                ?: openAndStartRecord(MediaRecorder.AudioSource.DEFAULT, bufferSize)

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
                var activeRecord: AudioRecord = record
                var consecutiveErrors = 0
                var consecutiveZeros = 0
                var lastReopenMs = 0L
                // Captures audio spoken AFTER the wake phrase (the actual command) so the
                // Gemini Live session never misses it during the wake→live handoff gap.
                val tailChunks = ArrayList<ByteArray>(MAX_TAIL_CHUNKS)
                val tailLock = Any()
                var tailCapturing = false

                while (running.get()) {
                    val read = activeRecord.read(buffer, 0, buffer.size)
                    if (read <= 0) {
                        if (read < 0) {
                            consecutiveErrors++
                            val now = SystemClock.elapsedRealtime()
                            if (consecutiveErrors >= 10 && now - lastReopenMs >= 2_500L) {
                                consecutiveErrors = 0
                                lastReopenMs = now
                                val revived = reopenWakeRecord(activeRecord, bufferSize)
                                if (revived != null) {
                                    activeRecord = revived
                                }
                            }
                        }
                        if (running.get()) Thread.sleep(10)
                        continue
                    }
                    consecutiveErrors = 0

                    // If WhatsApp/Messenger starts or switches a VoIP call and silences the old stream,
                    // re-attach AudioRecord with AccessibilityService concurrent capture privileges.
                    val silenced = isAllDigitalZero(buffer, read) ||
                        isRecordSilencedByFramework(activeRecord.audioSessionId)
                    if (silenced) {
                        consecutiveZeros++
                        val now = SystemClock.elapsedRealtime()
                        if (consecutiveZeros >= 15 && now - lastReopenMs >= 2_500L) {
                            consecutiveZeros = 0
                            lastReopenMs = now
                            val revived = reopenWakeRecord(activeRecord, bufferSize)
                            if (revived != null) {
                                activeRecord = revived
                                continue
                            }
                        }
                    } else {
                        consecutiveZeros = 0
                    }

                    ringBuffer.append(buffer, read)
                    val finalized = rec.acceptWaveForm(buffer, read)
                    val text = if (finalized) {
                        extractText(rec.result)
                    } else {
                        extractPartialText(rec.partialResult)
                    }
                    if (text.isNotEmpty()) {
                        val cleaned = text.replace("[unk]", " ")
                            .replace(Regex("\\s+"), " ")
                            .trim()
                        val hasJarvis = cleaned.contains("jarvis") ||
                            cleaned.contains("jarves") ||
                            cleaned.contains("jarvish")
                        val activeCall = isCallCurrentlyActive(activeRecord.audioSessionId)
                        // During an active SIM or WhatsApp/Messenger call, require explicit
                        // "hey jarvis" or "ok jarvis" so normal phone conversation never triggers Jarvis.
                        val phraseMatched = if (activeCall) {
                            cleaned.contains("hey jarvis") || cleaned.contains("ok jarvis") ||
                                cleaned.contains("hey jarves") || cleaned.contains("ok jarves")
                        } else {
                            hasJarvis || cleaned in JarvisConstants.WAKE_PHRASES
                        }
                        if (phraseMatched) {
                            val ownerPrint = if (prefs.isVoiceLockEnabled()) prefs.getVoiceprint() else null
                            val allowed = ownerPrint == null ||
                                speakerVerifier.isOwner(ringBuffer.snapshot(), ownerPrint)
                            if (allowed) {
                                running.set(false)
                                // Capture a short tail (the command spoken right after "jarvis")
                                // so the live session never loses it during the wake→live handoff.
                                val tail = captureTail(activeRecord)
                                if (onWakeWithAudio != null && tail != null && tail.isNotEmpty()) {
                                    onWakeWithAudio(tail)
                                } else {
                                    onWakeDetected()
                                }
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
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build()
            val builder = AudioRecord.Builder()
                .setAudioSource(source)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferSize)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching { builder.setPrivacySensitive(false) }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val captureCtx: Context = JarvisAccessibilityService.instance ?: appContext
                runCatching {
                    AudioRecord.Builder::class.java
                        .getMethod("setContext", Context::class.java)
                        .invoke(builder, captureCtx)
                }
            }
            builder.build()
        }.recoverCatching {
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

    private fun reopenWakeRecord(oldRecord: AudioRecord, bufferSize: Int): AudioRecord? {
        if (!running.get()) return null
        val revived = openAndStartRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, bufferSize)
            ?: openAndStartRecord(MediaRecorder.AudioSource.MIC, bufferSize)
            ?: openAndStartRecord(MediaRecorder.AudioSource.DEFAULT, bufferSize)
            ?: return null
        synchronized(lock) {
            if (!running.get()) {
                runCatching { revived.stop() }
                runCatching { revived.release() }
                return null
            }
            runCatching { oldRecord.stop() }
            runCatching { oldRecord.release() }
            audioRecord = revived
            enableNoiseCancellation(revived.audioSessionId)
        }
        return revived
    }

    private fun isCallCurrentlyActive(ownSessionId: Int): Boolean {
        val mode = audioManager.mode
        if (mode == AudioManager.MODE_IN_COMMUNICATION ||
            mode == AudioManager.MODE_IN_CALL ||
            mode == AudioManager.MODE_RINGTONE
        ) {
            return true
        }
        val activeConfigs = runCatching { audioManager.activeRecordingConfigurations }.getOrNull()
        return activeConfigs != null && activeConfigs.any { cfg ->
            cfg.clientAudioSessionId != ownSessionId &&
                cfg.clientAudioSource == MediaRecorder.AudioSource.VOICE_COMMUNICATION
        }
    }

    private fun isRecordSilencedByFramework(sessionId: Int): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        return runCatching {
            audioManager.activeRecordingConfigurations
                .firstOrNull { it.clientAudioSessionId == sessionId }
                ?.isClientSilenced == true
        }.getOrDefault(false)
    }

    private fun isAllDigitalZero(pcm: ByteArray, length: Int): Boolean {
        var i = 0
        while (i < length) {
            if (pcm[i].toInt() != 0) return false
            i++
        }
        return true
    }

    /**
     * Reads a short window of audio AFTER the wake phrase so the command spoken right after
     * "hey jarvis" is not lost during the wake→live handoff. Returns the concatenated PCM
     * (or null if nothing captured). This does not disturb the live mic — it runs briefly
     * before the caller starts the live session.
     */
    private fun captureTail(activeRecord: AudioRecord): ByteArray? {
        val captured = ArrayList<ByteArray>(MAX_TAIL_CHUNKS)
        val totalTarget = MAX_TAIL_BYTES
        var collected = 0
        val buf = ByteArray(READ_BYTES)
        val deadline = SystemClock.elapsedRealtime() + TAIL_CAPTURE_MS
        while (collected < totalTarget && SystemClock.elapsedRealtime() < deadline) {
            val read = try {
                activeRecord.read(buf, 0, buf.size)
            } catch (t: Throwable) {
                break
            }
            if (read <= 0) {
                if (read < 0) break
                continue
            }
            val copy = buf.copyOf(read)
            captured.add(copy)
            collected += read
        }
        if (captured.isEmpty()) return null
        val out = ByteArray(collected)
        var offset = 0
        for (chunk in captured) {
            chunk.copyInto(out, offset)
            offset += chunk.size
        }
        return out
    }

    private fun enableNoiseCancellation(sessionId: Int) {
        runCatching { echoCanceler?.release() }
        echoCanceler = null
        runCatching { noiseSuppressor?.release() }
        noiseSuppressor = null
        val inCall = audioManager.mode == AudioManager.MODE_IN_COMMUNICATION ||
            audioManager.mode == AudioManager.MODE_IN_CALL
        if (!inCall && AcousticEchoCanceler.isAvailable()) {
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

    private fun extractPartialText(jsonResult: String?): String {
        if (jsonResult.isNullOrBlank()) return ""
        return runCatching {
            JsonParser.parseString(jsonResult).asJsonObject
                .get("partial")?.asString?.trim()?.lowercase().orEmpty()
        }.getOrDefault("")
    }

    companion object {
        private const val SAMPLE_RATE = 16_000
        private const val READ_BYTES = 3200 // 100 ms @ 16 kHz mono 16-bit
        private const val MAX_TAIL_CHUNKS = 10
        private const val MAX_TAIL_BYTES = READ_BYTES * MAX_TAIL_CHUNKS
        private const val TAIL_CAPTURE_MS = 450L
    }
}
