package com.jarvis.assistant.wake

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Lightweight on-device speaker verification using 16 kHz PCM MFCCs (mean + std of C1..C12)
 * plus spectral tilt and zero-crossing rate, compared via L2-normalized cosine similarity.
 * Zero external dependencies and runs in a few milliseconds on any Android device.
 */
class SpeakerVerifier {

    /**
     * Thread-safe circular buffer holding the latest N bytes of raw 16 kHz mono 16-bit PCM.
     */
    class PcmRingBuffer(private val capacityBytes: Int) {
        private val data = ByteArray(capacityBytes)
        private var writePos = 0
        private var size = 0

        @Synchronized
        fun append(src: ByteArray, length: Int) {
            val len = length.coerceAtMost(src.size)
            if (len <= 0) return
            if (len >= capacityBytes) {
                System.arraycopy(src, len - capacityBytes, data, 0, capacityBytes)
                writePos = 0
                size = capacityBytes
                return
            }
            val firstPart = minOf(len, capacityBytes - writePos)
            System.arraycopy(src, 0, data, writePos, firstPart)
            if (firstPart < len) {
                System.arraycopy(src, firstPart, data, 0, len - firstPart)
            }
            writePos = (writePos + len) % capacityBytes
            size = (size + len).coerceAtMost(capacityBytes)
        }

        @Synchronized
        fun snapshot(): ByteArray {
            val out = ByteArray(size)
            if (size == 0) return out
            val start = (writePos - size + capacityBytes) % capacityBytes
            val firstPart = minOf(size, capacityBytes - start)
            System.arraycopy(data, start, out, 0, firstPart)
            if (firstPart < size) {
                System.arraycopy(data, 0, out, firstPart, size - firstPart)
            }
            return out
        }

        @Synchronized
        fun clear() {
            writePos = 0
            size = 0
        }
    }

    /**
     * Extracts a normalized speaker embedding from 16 kHz mono 16-bit PCM bytes.
     * Returns null if there are too few voiced frames to form a reliable voiceprint.
     */
    fun extractEmbedding(pcmBytes: ByteArray): FloatArray? {
        val samples = pcmToFloats(pcmBytes)
        if (samples.size < FRAME_SIZE * 4) return null

        // Pre-emphasis filter to boost vocal formants.
        val pre = FloatArray(samples.size)
        pre[0] = samples[0]
        for (i in 1 until samples.size) {
            pre[i] = samples[i] - 0.97f * samples[i - 1]
        }

        // Measure per-frame RMS energy for adaptive VAD.
        val frameCount = (pre.size - FRAME_SIZE) / HOP_SIZE + 1
        val energies = FloatArray(frameCount)
        var maxRms = 0f
        for (f in 0 until frameCount) {
            val offset = f * HOP_SIZE
            var sumSq = 0.0
            for (i in 0 until FRAME_SIZE) {
                val v = pre[offset + i]
                sumSq += v * v
            }
            val rms = sqrt(sumSq / FRAME_SIZE).toFloat()
            energies[f] = rms
            if (rms > maxRms) maxRms = rms
        }

        if (maxRms < MIN_SPEECH_RMS) return null
        val vadThreshold = maxOf(MIN_SPEECH_RMS * 0.6f, maxRms * 0.22f)

        val mfccFrames = ArrayList<FloatArray>(frameCount)
        var zcrSum = 0.0
        var lowHighTiltSum = 0.0

        val windowed = FloatArray(FFT_SIZE)
        val imag = FloatArray(FFT_SIZE)

        for (f in 0 until frameCount) {
            if (energies[f] < vadThreshold) continue
            val offset = f * HOP_SIZE

            // Apply Hamming window & compute ZCR.
            var zcr = 0
            for (i in 0 until FFT_SIZE) {
                windowed[i] = if (i < FRAME_SIZE) {
                    val s = pre[offset + i]
                    if (i > 0 && ((s >= 0f) != (pre[offset + i - 1] >= 0f))) zcr++
                    s * HAMMING[i]
                } else {
                    0f
                }
                imag[i] = 0f
            }
            zcrSum += zcr.toFloat() / FRAME_SIZE

            // In-place radix-2 FFT.
            fft(windowed, imag)

            // Power spectrum (first FFT_SIZE/2 + 1 bins).
            val power = FloatArray(FFT_SIZE / 2 + 1)
            var lowEnergy = 1e-6
            var highEnergy = 1e-6
            for (k in power.indices) {
                val re = windowed[k]
                val im = imag[k]
                val p = re * re + im * im
                power[k] = p
                if (k in 2..32) lowEnergy += p
                else if (k in 33..160) highEnergy += p
            }
            lowHighTiltSum += ln(lowEnergy / highEnergy)

            // Mel filterbank energies.
            val melLog = FloatArray(NUM_MEL_FILTERS)
            for (m in 0 until NUM_MEL_FILTERS) {
                var e = 1e-6
                val filter = MEL_FILTERS[m]
                val startBin = filter.startBin
                val weights = filter.weights
                for (j in weights.indices) {
                    e += power[startBin + j] * weights[j]
                }
                melLog[m] = ln(e).toFloat()
            }

            // DCT -> MFCC C1..C12 (skip C0 loudness).
            val mfcc = FloatArray(NUM_MFCC)
            for (c in 0 until NUM_MFCC) {
                var sum = 0.0
                val coeffIndex = c + 1
                for (m in 0 until NUM_MEL_FILTERS) {
                    sum += melLog[m] * cos(PI * coeffIndex * (m + 0.5) / NUM_MEL_FILTERS)
                }
                mfcc[c] = sum.toFloat()
            }
            mfccFrames.add(mfcc)
        }

        if (mfccFrames.size < MIN_VOICED_FRAMES) return null

        val n = mfccFrames.size.toFloat()
        val mean = FloatArray(NUM_MFCC)
        for (frame in mfccFrames) {
            for (c in 0 until NUM_MFCC) mean[c] += frame[c]
        }
        for (c in 0 until NUM_MFCC) mean[c] /= n

        val std = FloatArray(NUM_MFCC)
        for (frame in mfccFrames) {
            for (c in 0 until NUM_MFCC) {
                val d = frame[c] - mean[c]
                std[c] += d * d
            }
        }
        for (c in 0 until NUM_MFCC) std[c] = sqrt(std[c] / n)

        // Assemble embedding: [mean C1..C12, 0.5*std C1..C12, zcr, tilt]
        val emb = FloatArray(EMBEDDING_DIM)
        for (c in 0 until NUM_MFCC) {
            emb[c] = mean[c]
            emb[NUM_MFCC + c] = std[c] * 0.5f
        }
        emb[NUM_MFCC * 2] = (zcrSum / n).toFloat() * 10f
        emb[NUM_MFCC * 2 + 1] = (lowHighTiltSum / n).toFloat() * 0.5f

        return l2Normalize(emb)
    }

    /**
     * Averages multiple enrollment embeddings and L2-normalizes the result.
     */
    fun averageEmbeddings(embeddings: List<FloatArray>): FloatArray? {
        if (embeddings.isEmpty()) return null
        val dim = embeddings.first().size
        val avg = FloatArray(dim)
        var valid = 0
        for (emb in embeddings) {
            if (emb.size != dim) continue
            for (i in 0 until dim) avg[i] += emb[i]
            valid++
        }
        if (valid == 0) return null
        for (i in 0 until dim) avg[i] /= valid.toFloat()
        return l2Normalize(avg)
    }

    /**
     * Returns cosine similarity in [-1, 1] between two normalized embeddings.
     */
    fun similarity(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size || a.isEmpty()) return -1f
        var dot = 0f
        var normA = 0f
        var normB = 0f
        for (i in a.indices) {
            dot += a[i] * b[i]
            normA += a[i] * a[i]
            normB += b[i] * b[i]
        }
        val denom = sqrt(normA) * sqrt(normB)
        return if (denom <= 1e-6f) -1f else dot / denom
    }

    /**
     * Returns true if the PCM audio matches the enrolled owner voiceprint above threshold.
     */
    fun isOwner(
        pcmBytes: ByteArray,
        ownerVoiceprint: FloatArray,
        threshold: Float = DEFAULT_SIMILARITY_THRESHOLD
    ): Boolean {
        val candidate = extractEmbedding(pcmBytes) ?: return false
        return similarity(candidate, ownerVoiceprint) >= threshold
    }

    /**
     * Records a short 16 kHz mono PCM sample (blocking; call on a background thread).
     */
    @SuppressLint("MissingPermission")
    fun recordSample(durationMs: Long = 2_600L): ByteArray? {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return null
        val bufSize = maxOf(minBuf, SAMPLE_RATE * 2 / 5)

        val record = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufSize
            )
        }.getOrNull() ?: return null

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { record.release() }
            return null
        }

        val totalBytes = ((SAMPLE_RATE * 2L * durationMs) / 1000L).toInt()
        val output = ByteArray(totalBytes)
        var offset = 0

        return try {
            record.startRecording()
            val chunk = ByteArray(1600)
            val deadline = System.currentTimeMillis() + durationMs + 500L
            while (offset < totalBytes && System.currentTimeMillis() < deadline) {
                val toRead = minOf(chunk.size, totalBytes - offset)
                val read = record.read(chunk, 0, toRead)
                if (read > 0) {
                    System.arraycopy(chunk, 0, output, offset, read)
                    offset += read
                }
            }
            if (offset > 0) output.copyOf(offset) else null
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { record.stop() }
            runCatching { record.release() }
        }
    }

    private fun pcmToFloats(pcmBytes: ByteArray): FloatArray {
        val sampleCount = pcmBytes.size / 2
        val out = FloatArray(sampleCount)
        val bb = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until sampleCount) {
            out[i] = bb.short / 32768f
        }
        return out
    }

    private fun l2Normalize(vec: FloatArray): FloatArray {
        var normSq = 0f
        for (v in vec) normSq += v * v
        val norm = sqrt(normSq)
        if (norm <= 1e-6f) return vec
        val out = FloatArray(vec.size)
        for (i in vec.indices) out[i] = vec[i] / norm
        return out
    }

    private fun fft(real: FloatArray, imag: FloatArray) {
        val n = real.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while ((j and bit) != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = real[i]; real[i] = real[j]; real[j] = tr
                val ti = imag[i]; imag[i] = imag[j]; imag[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2.0 * PI / len
            val wlenR = cos(ang).toFloat()
            val wlenI = kotlin.math.sin(ang).toFloat()
            var i = 0
            while (i < n) {
                var wr = 1f
                var wi = 0f
                val half = len / 2
                for (k in 0 until half) {
                    val ur = real[i + k]
                    val ui = imag[i + k]
                    val vr = real[i + k + half] * wr - imag[i + k + half] * wi
                    val vi = real[i + k + half] * wi + imag[i + k + half] * wr
                    real[i + k] = ur + vr
                    imag[i + k] = ui + vi
                    real[i + k + half] = ur - vr
                    imag[i + k + half] = ui - vi
                    val nextWr = wr * wlenR - wi * wlenI
                    wi = wr * wlenI + wi * wlenR
                    wr = nextWr
                }
                i += len
            }
            len = len shl 1
        }
    }

    private class MelFilter(val startBin: Int, val weights: FloatArray)

    companion object {
        const val SAMPLE_RATE = 16_000
        const val DEFAULT_SIMILARITY_THRESHOLD = 0.72f
        const val LIVE_SIMILARITY_THRESHOLD = 0.62f
        private const val FRAME_SIZE = 400 // 25 ms
        private const val HOP_SIZE = 160 // 10 ms
        private const val FFT_SIZE = 512
        private const val NUM_MEL_FILTERS = 26
        private const val NUM_MFCC = 12
        private const val EMBEDDING_DIM = NUM_MFCC * 2 + 2
        private const val MIN_SPEECH_RMS = 0.010f
        private const val MIN_VOICED_FRAMES = 4

        private val HAMMING: FloatArray = FloatArray(FRAME_SIZE) { i ->
            (0.54 - 0.46 * cos(2.0 * PI * i / (FRAME_SIZE - 1))).toFloat()
        }

        private val MEL_FILTERS: Array<MelFilter> = buildMelFilters()

        private fun hzToMel(hz: Double): Double = 2595.0 * ln(1.0 + hz / 700.0) / ln(10.0)
        private fun melToHz(mel: Double): Double = 700.0 * (10.0.pow(mel / 2595.0) - 1.0)

        private fun buildMelFilters(): Array<MelFilter> {
            val lowMel = hzToMel(80.0)
            val highMel = hzToMel(7_600.0)
            val bins = IntArray(NUM_MEL_FILTERS + 2)
            for (i in bins.indices) {
                val mel = lowMel + (highMel - lowMel) * i / (NUM_MEL_FILTERS + 1)
                val hz = melToHz(mel)
                bins[i] = ((FFT_SIZE + 1) * hz / SAMPLE_RATE).toInt().coerceIn(0, FFT_SIZE / 2)
            }
            return Array(NUM_MEL_FILTERS) { m ->
                val left = bins[m]
                val center = bins[m + 1].coerceAtLeast(left + 1)
                val right = bins[m + 2].coerceAtLeast(center + 1)
                val width = (right - left + 1).coerceAtLeast(1)
                val weights = FloatArray(width)
                for (k in left..right) {
                    val w = when {
                        k < center -> (k - left).toFloat() / (center - left).coerceAtLeast(1)
                        else -> (right - k).toFloat() / (right - center).coerceAtLeast(1)
                    }
                    weights[k - left] = w.coerceIn(0f, 1f)
                }
                MelFilter(left, weights)
            }
        }
    }
}
