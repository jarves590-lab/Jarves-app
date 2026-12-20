package com.jarvis.assistant.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Captures 16 kHz mono 16-bit PCM audio in 20 ms chunks (640 bytes) with AEC and NS.
 */
class MicRecorder {

    private val running = AtomicBoolean(false)
    private var recordThread: Thread? = null
    @Volatile
    private var audioRecord: AudioRecord? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null

    @SuppressLint("MissingPermission")
    fun start(
        preferPlainMic: Boolean = false,
        onChunk: (pcmBytes: ByteArray) -> Unit,
        onLevel: (Float) -> Unit,
        onError: (String) -> Unit
    ): Boolean {
        if (running.get()) return true

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            onError("mic unavailable")
            return false
        }
        val bufferSize = maxOf(minBuf, CHUNK_BYTES * 4)

        val firstSource = if (preferPlainMic) MediaRecorder.AudioSource.MIC else MediaRecorder.AudioSource.VOICE_COMMUNICATION
        val secondSource = if (preferPlainMic) MediaRecorder.AudioSource.VOICE_RECOGNITION else MediaRecorder.AudioSource.MIC
        var record = openAndStartRecord(firstSource, bufferSize)
        if (record == null) {
            Thread.sleep(150L)
            record = openAndStartRecord(secondSource, bufferSize)
        }
        if (record == null) {
            Thread.sleep(200L)
            record = openAndStartRecord(MediaRecorder.AudioSource.DEFAULT, bufferSize)
        }

        val startedRecord: AudioRecord = record ?: run {
            onError("mic failed")
            return false
        }

        audioRecord = startedRecord
        enableAudioEffects(startedRecord.audioSessionId)
        running.set(true)

        val startedAtMs = SystemClock.elapsedRealtime()
        val thread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val buffer = ByteArray(CHUNK_BYTES)
            // Software noise-cancellation state (110 Hz high-pass + adaptive noise gate).
            var hpPrevX = 0f
            var hpPrevY = 0f
            var noiseFloor = 0.008f
            var gateOpenUntilMs = 0L
            var consecutiveZeroChunks = 0
            var consecutiveErrorReads = 0
            var activeRecord: AudioRecord = startedRecord
            var switchedToMicFallback = false
            var reopenAttempts = 0

            while (running.get()) {
                val read = readFullChunk(activeRecord, buffer)
                if (read <= 0) {
                    if (read < 0) {
                        consecutiveErrorReads++
                        // Auto-recover if Android audio server killed/revoked the AudioRecord mid-session.
                        if (consecutiveErrorReads >= 10 && reopenAttempts < 5) {
                            reopenAttempts++
                            consecutiveErrorReads = 0
                            Thread.sleep(120L)
                            val revived = openAndStartRecord(MediaRecorder.AudioSource.MIC, bufferSize)
                                ?: openAndStartRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, bufferSize)
                                ?: openAndStartRecord(MediaRecorder.AudioSource.DEFAULT, bufferSize)
                            if (revived != null) {
                                runCatching { activeRecord.stop() }
                                runCatching { activeRecord.release() }
                                activeRecord = revived
                                audioRecord = revived
                                enableAudioEffects(revived.audioSessionId)
                                hpPrevX = 0f
                                hpPrevY = 0f
                                continue
                            }
                        }
                    }
                    if (running.get()) {
                        Thread.sleep(5)
                    }
                    continue
                }
                consecutiveErrorReads = 0

                // Auto-recover if Android HAL returns pure digital zeros (silenced/muted mic).
                // Reset recovery state whenever real signal resumes so repeated mute/unmute cycles recover every time.
                if (isAllDigitalZero(buffer, read)) {
                    consecutiveZeroChunks++
                    if (consecutiveZeroChunks == 15) {
                        android.util.Log.i("JarvisVoice", "MUTE: digital zero audio detected from HAL")
                    }
                    if (consecutiveZeroChunks >= 120 && !switchedToMicFallback) {
                        switchedToMicFallback = true
                        consecutiveZeroChunks = 0
                        val fallback = openAndStartRecord(MediaRecorder.AudioSource.MIC, bufferSize)
                            ?: openAndStartRecord(MediaRecorder.AudioSource.DEFAULT, bufferSize)
                        if (fallback != null) {
                            runCatching { activeRecord.stop() }
                            runCatching { activeRecord.release() }
                            activeRecord = fallback
                            audioRecord = fallback
                            enableAudioEffects(fallback.audioSessionId)
                            hpPrevX = 0f
                            hpPrevY = 0f
                            noiseFloor = 0.008f
                            android.util.Log.i("JarvisVoice", "RECONNECT: reopened AudioRecord on MIC fallback")
                            continue
                        }
                    }
                } else {
                    if (consecutiveZeroChunks >= 15) {
                        android.util.Log.i("JarvisVoice", "UNMUTE: audio signal resumed after zero-byte silence")
                        noiseFloor = 0.008f
                    }
                    consecutiveZeroChunks = 0
                    switchedToMicFallback = false
                }

                // 1) High-pass filter strips low-frequency fan, AC, wind, and traffic rumble.
                val rawRms = applyHighPassFilter(buffer, read, hpPrevX, hpPrevY) { nx, ny ->
                    hpPrevX = nx
                    hpPrevY = ny
                }

                val now = SystemClock.elapsedRealtime()
                val speechThresh = maxOf(0.009f, noiseFloor * 1.9f)
                if (rawRms >= speechThresh) {
                    gateOpenUntilMs = now + GATE_HANGOVER_MS
                } else {
                    // Track steady background noise floor smoothly when nobody is speaking.
                    noiseFloor = (noiseFloor * 0.96f + rawRms * 0.04f).coerceIn(0.003f, 0.05f)
                }

                // 2) Smooth noise gate attenuates pure background noise between spoken phrases.
                if (now > gateOpenUntilMs) {
                    attenuatePcm(buffer, read, NOISE_ATTENUATION_GAIN)
                }

                val level = (rawRms * 3.8f).coerceIn(0f, 1f)
                onLevel(if (now <= gateOpenUntilMs) level else level * NOISE_ATTENUATION_GAIN)

                // Mute sending for the first 100 ms so the connect chime does not echo.
                if (now - startedAtMs >= MUTE_INITIAL_MS) {
                    val payload = if (read == buffer.size) buffer.copyOf() else buffer.copyOf(read)
                    onChunk(payload)
                }
            }
            onLevel(0f)
        }, "JarvisMicRecorder")
        recordThread = thread
        thread.start()
        return true
    }

    fun stop() {
        running.set(false)
        runCatching { audioRecord?.stop() }
        runCatching { recordThread?.join(500) }
        recordThread = null
        runCatching { aec?.release() }
        aec = null
        runCatching { ns?.release() }
        ns = null
        runCatching { audioRecord?.release() }
        audioRecord = null
    }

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

    private fun enableAudioEffects(sessionId: Int) {
        // Release any previous native effect handles first to prevent leaks on AudioRecord recovery.
        runCatching { aec?.release() }
        aec = null
        runCatching { ns?.release() }
        ns = null
        if (AcousticEchoCanceler.isAvailable()) {
            runCatching {
                aec = AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
            }
        }
        if (NoiseSuppressor.isAvailable()) {
            runCatching {
                ns = NoiseSuppressor.create(sessionId)?.apply { enabled = true }
            }
        }
    }

    private fun readFullChunk(record: AudioRecord, buffer: ByteArray): Int {
        var offset = 0
        while (offset < buffer.size && running.get()) {
            val n = record.read(buffer, offset, buffer.size - offset)
            if (n <= 0) break
            offset += n
        }
        return offset
    }

    private fun applyHighPassFilter(
        pcm: ByteArray,
        length: Int,
        prevXIn: Float,
        prevYIn: Float,
        onState: (Float, Float) -> Unit
    ): Float {
        val samples = length / 2
        if (samples <= 0) return 0f
        var prevX = prevXIn
        var prevY = prevYIn
        var sumSq = 0.0
        var i = 0
        while (i + 1 < length) {
            val lo = pcm[i].toInt() and 0xFF
            val hi = pcm[i + 1].toInt()
            val sample = ((hi shl 8) or lo).toShort()
            val x = sample / 32768f
            val y = HP_ALPHA * (prevY + x - prevX)
            prevX = x
            prevY = y
            sumSq += y * y
            val out = (y * 32767f).toInt().coerceIn(-32768, 32767)
            pcm[i] = (out and 0xFF).toByte()
            pcm[i + 1] = ((out shr 8) and 0xFF).toByte()
            i += 2
        }
        onState(prevX, prevY)
        return sqrt(sumSq / samples).toFloat()
    }

    private fun isAllDigitalZero(pcm: ByteArray, length: Int): Boolean {
        var i = 0
        while (i < length) {
            if (pcm[i].toInt() != 0) return false
            i++
        }
        return true
    }

    private fun attenuatePcm(pcm: ByteArray, length: Int, gain: Float) {
        var i = 0
        while (i + 1 < length) {
            val lo = pcm[i].toInt() and 0xFF
            val hi = pcm[i + 1].toInt()
            val sample = ((hi shl 8) or lo).toShort()
            val scaled = (sample * gain).toInt().coerceIn(-32768, 32767)
            pcm[i] = (scaled and 0xFF).toByte()
            pcm[i + 1] = ((scaled shr 8) and 0xFF).toByte()
            i += 2
        }
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val CHUNK_BYTES = 640 // 20 ms @ 16 kHz mono 16-bit
        private const val MUTE_INITIAL_MS = 260L
        private const val HP_ALPHA = 0.958f // ~110 Hz high-pass cutoff @ 16 kHz
        private const val GATE_HANGOVER_MS = 360L
        private const val NOISE_ATTENUATION_GAIN = 0.18f
    }
}
