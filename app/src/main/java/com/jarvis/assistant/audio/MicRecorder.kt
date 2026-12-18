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
    private var audioRecord: AudioRecord? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null

    @SuppressLint("MissingPermission")
    fun start(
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

        val record = openAndStartRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, bufferSize)
            ?: openAndStartRecord(MediaRecorder.AudioSource.MIC, bufferSize)

        if (record == null) {
            onError("mic failed")
            return false
        }

        audioRecord = record
        enableAudioEffects(record.audioSessionId)
        running.set(true)

        val startedAtMs = SystemClock.elapsedRealtime()
        val thread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val buffer = ByteArray(CHUNK_BYTES)
            while (running.get()) {
                val read = readFullChunk(record, buffer)
                if (read <= 0) {
                    if (running.get()) {
                        Thread.sleep(5)
                    }
                    continue
                }
                val level = computeRmsLevel(buffer, read)
                onLevel(level)

                // Mute sending for the first 180 ms so the connect chime does not echo.
                if (SystemClock.elapsedRealtime() - startedAtMs >= MUTE_INITIAL_MS) {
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

    private fun computeRmsLevel(pcm: ByteArray, length: Int): Float {
        val samples = length / 2
        if (samples <= 0) return 0f
        var sumSq = 0.0
        var i = 0
        while (i + 1 < length) {
            val lo = pcm[i].toInt() and 0xFF
            val hi = pcm[i + 1].toInt()
            val sample = (hi shl 8) or lo
            val norm = sample / 32768.0
            sumSq += norm * norm
            i += 2
        }
        val rms = sqrt(sumSq / samples).toFloat()
        return (rms * 3.8f).coerceIn(0f, 1f)
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val CHUNK_BYTES = 640 // 20 ms @ 16 kHz mono 16-bit
        private const val MUTE_INITIAL_MS = 180L
    }
}
