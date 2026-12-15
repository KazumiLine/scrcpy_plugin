package io.mo.glassmic.micdetector

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.sin

/**
 * Real-input radix-2 FFT + peak-frequency / spectrogram helpers.
 * Frequency resolution ≈ sampleRate / fftSize (e.g. 16000/2048 ≈ 7.8 Hz).
 */
class SpectrumAnalyzer(
    val sampleRate: Int,
    val fftSize: Int = 2048
) {
    init {
        require(fftSize >= 64 && Integer.bitCount(fftSize) == 1) {
            "fftSize must be power of two >= 64"
        }
    }

    private val window = FloatArray(fftSize) { i ->
        // Hann
        (0.5 - 0.5 * cos(2.0 * PI * i / (fftSize - 1))).toFloat()
    }
    private val re = FloatArray(fftSize)
    private val im = FloatArray(fftSize)
    private val mag = FloatArray(fftSize / 2 + 1)
    private val ring = ShortArray(fftSize)
    private var ringFill = 0
    private var ringPos = 0

    val binCount: Int get() = mag.size
    val binHz: Float get() = sampleRate.toFloat() / fftSize

    data class Frame(
        val peakHz: Float,
        val peakMag: Float,
        /** Linear magnitudes for bins [0 .. fftSize/2]. */
        val magnitudes: FloatArray,
        val rms: Float
    )

    /** Push PCM16 samples; returns a spectrum frame every [hop] new samples. */
    fun push(samples: ShortArray, length: Int, hop: Int = fftSize / 2): Frame? {
        if (length <= 0) return null
        var produced: Frame? = null
        for (i in 0 until length) {
            ring[ringPos] = samples[i]
            ringPos = (ringPos + 1) % fftSize
            if (ringFill < fftSize) ringFill++
            if (ringFill >= fftSize && (ringPos % hop == 0)) {
                produced = analyzeRing()
            }
        }
        return produced
    }

    private fun analyzeRing(): Frame {
        // Oldest sample is at ringPos when full.
        var sumSq = 0.0
        for (i in 0 until fftSize) {
            val s = ring[(ringPos + i) % fftSize] / 32768f
            sumSq += s * s
            re[i] = s * window[i]
            im[i] = 0f
        }
        fft(re, im)
        var peakIdx = 1
        var peakM = 0f
        // Skip DC; search up to Nyquist.
        for (k in 1 until mag.size) {
            val m = hypot(re[k].toDouble(), im[k].toDouble()).toFloat()
            mag[k] = m
            if (m > peakM) {
                peakM = m
                peakIdx = k
            }
        }
        mag[0] = hypot(re[0].toDouble(), im[0].toDouble()).toFloat()
        val peakHz = parabolicHz(peakIdx)
        return Frame(
            peakHz = peakHz,
            peakMag = peakM,
            magnitudes = mag.copyOf(),
            rms = kotlin.math.sqrt(sumSq / fftSize).toFloat()
        )
    }

    /** Quinn / parabolic interpolation around peak bin. */
    private fun parabolicHz(k: Int): Float {
        if (k <= 0 || k >= mag.size - 1) return k * binHz
        val a = mag[k - 1]
        val b = mag[k]
        val c = mag[k + 1]
        val denom = a - 2f * b + c
        val delta = if (kotlin.math.abs(denom) < 1e-12f) 0f else 0.5f * (a - c) / denom
        return (k + delta) * binHz
    }

    /** In-place Cooley–Tukey radix-2 FFT. */
    private fun fft(re: FloatArray, im: FloatArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2.0 * PI / len
            val wlenRe = cos(ang).toFloat()
            val wlenIm = sin(ang).toFloat()
            var i = 0
            while (i < n) {
                var wRe = 1f
                var wIm = 0f
                for (k in 0 until len / 2) {
                    val uRe = re[i + k]
                    val uIm = im[i + k]
                    val vRe = re[i + k + len / 2] * wRe - im[i + k + len / 2] * wIm
                    val vIm = re[i + k + len / 2] * wIm + im[i + k + len / 2] * wRe
                    re[i + k] = uRe + vRe
                    im[i + k] = uIm + vIm
                    re[i + k + len / 2] = uRe - vRe
                    im[i + k + len / 2] = uIm - vIm
                    val nWRe = wRe * wlenRe - wIm * wlenIm
                    wIm = wRe * wlenIm + wIm * wlenRe
                    wRe = nWRe
                }
                i += len
            }
            len = len shl 1
        }
    }

    companion object {
        fun db(mag: Float): Float {
            val m = mag.coerceAtLeast(1e-12f)
            return (20.0 * log10(m.toDouble())).toFloat()
        }
    }
}
