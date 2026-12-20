package com.jarvis.assistant.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt

/**
 * Streams 24 kHz mono 16-bit PCM audio on an urgent-audio thread with instant barge-in flush.
 */
class PcmPlayer(
    private val onLevel: (Float) -> Unit,
    private val onPlaybackStateChanged: (Boolean) -> Unit
) {

    private data class AudioChunk(val generation: Int, val pcm: ByteArray)

    private val generation = AtomicInteger(0)
    private val queue = LinkedBlockingQueue<AudioChunk>()
    private val running = AtomicBoolean(false)
    private val activelyWriting = AtomicBoolean(false)
    private val lastAudioEndMs = AtomicLong(0L)
    private val estimatedPlayEndMs = AtomicLong(0L)
    private val totalUnderruns = AtomicInteger(0)
    private val callbackExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "JarvisPcmCallbacks").apply { isDaemon = true }
    }

    @Volatile
    private var lastRawUnderruns = 0
    @Volatile
    private var track: AudioTrack? = null
    private var playThread: Thread? = null
    @Volatile
    private var muted: Boolean = false

    fun setMuted(mute: Boolean) {
        muted = mute
        if (mute) {
            interrupt()
        }
    }

    fun start(useMediaOutput: Boolean = false) {
        if (running.get()) return
        val minBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(SAMPLE_RATE / 5)

        val attrs = AudioAttributes.Builder()
            .setUsage(
                if (useMediaOutput) {
                    AudioAttributes.USAGE_MEDIA
                } else {
                    AudioAttributes.USAGE_VOICE_COMMUNICATION
                }
            )
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        val format = AudioFormat.Builder()
            .setSampleRate(SAMPLE_RATE)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()

        // Large smooth streaming buffer (~1000 ms) avoids underruns/choppiness over mobile/Wi-Fi jitter.
        val smoothBufferSize = maxOf(minBuf * 4, SAMPLE_RATE * 2)

        val primaryTrack = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(smoothBufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull()

        val audioTrack = if (primaryTrack != null && primaryTrack.state == AudioTrack.STATE_INITIALIZED) {
            primaryTrack
        } else {
            runCatching { primaryTrack?.release() }
            val fallbackAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            AudioTrack.Builder()
                .setAudioAttributes(fallbackAttrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(smoothBufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }

        audioTrack.play()
        track = audioTrack
        lastRawUnderruns = runCatching { audioTrack.underrunCount }.getOrDefault(0)
        totalUnderruns.set(0)
        estimatedPlayEndMs.set(0L)
        running.set(true)

        val thread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val preBuffer = ArrayList<AudioChunk>(8)
            var preBufferBytes = 0
            var preBufferStartMs = 0L
            var lastChunkWrittenMs = 0L

            while (running.get()) {
                val chunk = queue.poll(40, TimeUnit.MILLISECONDS)
                if (chunk == null) {
                    if (preBuffer.isNotEmpty()) {
                        val waited = System.currentTimeMillis() - preBufferStartMs
                        if (waited >= PREBUFFER_MAX_WAIT_MS) {
                            if (!activelyWriting.getAndSet(true)) {
                                dispatchPlaybackState(true)
                            }
                            for (buffered in preBuffer) {
                                if (!running.get()) break
                                if (buffered.generation != generation.get()) continue
                                writeChunk(audioTrack, buffered)
                                dispatchLevel(computeRmsLevel(buffered.pcm))
                                lastChunkWrittenMs = System.currentTimeMillis()
                            }
                            preBuffer.clear()
                            preBufferBytes = 0
                        }
                        continue
                    }
                    // Wait for both real packet silence (550 ms) AND physical AudioTrack buffer drain
                    // so brief network gaps NEVER stall mid-sentence and TTS_END never fires early while sound still plays.
                    val nowMs = System.currentTimeMillis()
                    if (activelyWriting.get() &&
                        nowMs - lastChunkWrittenMs >= END_OF_SPEECH_GAP_MS &&
                        nowMs >= estimatedPlayEndMs.get()
                    ) {
                        if (activelyWriting.getAndSet(false)) {
                            lastAudioEndMs.set(nowMs)
                            checkUnderruns(audioTrack)
                            dispatchLevel(0f)
                            dispatchPlaybackState(false)
                        }
                    }
                    continue
                }
                if (chunk.generation != generation.get()) {
                    continue
                }
                if (!activelyWriting.get()) {
                    // Jitter pre-buffer (~160 ms) ONLY at the start of a new reply to stop opening-syllable chop.
                    if (preBuffer.isEmpty()) {
                        preBufferStartMs = System.currentTimeMillis()
                    }
                    preBuffer.add(chunk)
                    preBufferBytes += chunk.pcm.size
                    val waited = System.currentTimeMillis() - preBufferStartMs
                    if (preBufferBytes < PREBUFFER_TARGET_BYTES && waited < PREBUFFER_MAX_WAIT_MS) {
                        continue
                    }
                    activelyWriting.set(true)
                    dispatchPlaybackState(true)
                    for (buffered in preBuffer) {
                        if (!running.get()) break
                        if (buffered.generation != generation.get()) continue
                        writeChunk(audioTrack, buffered)
                        dispatchLevel(computeRmsLevel(buffered.pcm))
                        lastChunkWrittenMs = System.currentTimeMillis()
                    }
                    preBuffer.clear()
                    preBufferBytes = 0
                    continue
                }
                writeChunk(audioTrack, chunk)
                checkUnderruns(audioTrack)
                dispatchLevel(computeRmsLevel(chunk.pcm))
                lastChunkWrittenMs = System.currentTimeMillis()
            }
            dispatchLevel(0f)
            dispatchPlaybackState(false)
        }, "JarvisPcmPlayer")
        playThread = thread
        thread.start()
    }

    fun enqueue(pcmBytes: ByteArray) {
        if (muted || !running.get() || pcmBytes.isEmpty()) return
        queue.offer(AudioChunk(generation.get(), pcmBytes))
    }

    /**
     * Immediately interrupts playback on barge-in: increments generation, drains queue,
     * and calls pause() + flush() + play().
     */
    fun interrupt() {
        val t0 = SystemClock.elapsedRealtime()
        generation.incrementAndGet()
        queue.clear()
        val t = track
        if (t != null && t.state == AudioTrack.STATE_INITIALIZED) {
            runCatching {
                t.pause()
                t.flush()
                t.play()
            }
        }
        activelyWriting.set(false)
        estimatedPlayEndMs.set(0L)
        lastAudioEndMs.set(System.currentTimeMillis())
        val flushMs = SystemClock.elapsedRealtime() - t0
        Log.i("JarvisAudio", "BARGE_IN_FLUSH_MS=$flushMs")
        dispatchLevel(0f)
        dispatchPlaybackState(false)
    }

    fun getUnderrunCount(): Int = totalUnderruns.get()

    fun isPlaying(): Boolean =
        activelyWriting.get() || queue.isNotEmpty() || System.currentTimeMillis() < estimatedPlayEndMs.get()

    fun awaitDrain(timeoutMs: Long = 8_000L): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline && running.get()) {
            if (!isPlaying()) return true
            Thread.sleep(40)
        }
        return !isPlaying()
    }

    fun stop() {
        running.set(false)
        generation.incrementAndGet()
        queue.clear()
        runCatching { playThread?.join(500) }
        playThread = null
        val t = track
        track = null
        if (t != null) {
            runCatching {
                t.pause()
                t.flush()
                t.stop()
                t.release()
            }
        }
        activelyWriting.set(false)
        estimatedPlayEndMs.set(0L)
        dispatchLevel(0f)
        dispatchPlaybackState(false)
    }

    private fun dispatchLevel(level: Float) {
        runCatching { callbackExecutor.execute { onLevel(level) } }
    }

    private fun dispatchPlaybackState(playing: Boolean) {
        runCatching { callbackExecutor.execute { onPlaybackStateChanged(playing) } }
    }

    private fun checkUnderruns(audioTrack: AudioTrack) {
        val current = runCatching { audioTrack.underrunCount }.getOrDefault(lastRawUnderruns)
        val delta = current - lastRawUnderruns
        if (delta > 0) {
            lastRawUnderruns = current
            val total = totalUnderruns.addAndGet(delta)
            Log.w("JarvisAudio", "AUDIO_UNDERRUN delta=$delta total=$total")
        }
    }

    private fun writeChunk(audioTrack: AudioTrack, chunk: AudioChunk) {
        // Ensure AudioTrack is actively playing (recovers if paused after long mute / focus shift).
        if (audioTrack.state == AudioTrack.STATE_INITIALIZED &&
            audioTrack.playState != AudioTrack.PLAYSTATE_PLAYING
        ) {
            runCatching { audioTrack.play() }
        }
        val chunkDurationMs = (chunk.pcm.size * 1000L) / (SAMPLE_RATE * 2)
        if (chunkDurationMs > 0L) {
            val now = System.currentTimeMillis()
            val base = maxOf(estimatedPlayEndMs.get(), now)
            estimatedPlayEndMs.set(base + chunkDurationMs)
        }
        var offset = 0
        var zeroRetries = 0
        val data = chunk.pcm
        while (offset < data.size && running.get() && chunk.generation == generation.get()) {
            val written = audioTrack.write(data, offset, data.size - offset, AudioTrack.WRITE_BLOCKING)
            if (written > 0) {
                offset += written
                zeroRetries = 0
            } else if (written == 0 && zeroRetries < 4) {
                zeroRetries++
                runCatching { Thread.sleep(8L) }
            } else {
                break
            }
        }
    }

    private fun computeRmsLevel(pcm: ByteArray): Float {
        val samples = pcm.size / 2
        if (samples <= 0) return 0f
        var sumSq = 0.0
        var i = 0
        while (i + 1 < pcm.size) {
            val lo = pcm[i].toInt() and 0xFF
            val hi = pcm[i + 1].toInt()
            val sample = (hi shl 8) or lo
            val norm = sample / 32768.0
            sumSq += norm * norm
            i += 2
        }
        val rms = sqrt(sumSq / samples).toFloat()
        return (rms * 3.6f).coerceIn(0f, 1f)
    }

    companion object {
        const val SAMPLE_RATE = 24_000
        private const val PREBUFFER_TARGET_BYTES = SAMPLE_RATE * 2 * 160 / 1000 // ~160 ms @ 24 kHz mono 16-bit
        private const val PREBUFFER_MAX_WAIT_MS = 200L
        private const val END_OF_SPEECH_GAP_MS = 550L
    }
}
