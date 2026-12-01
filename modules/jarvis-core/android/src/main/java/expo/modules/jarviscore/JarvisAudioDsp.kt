package expo.modules.jarviscore

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Signal conditioning for near-field & far-field (long-distance) voice capture:
 * - 2nd-order 100 Hz Butterworth high-pass filter (removes DC offset, 50/60 Hz hum, fan thump)
 * - Speech-band (~300 Hz+) vs low-rumble energy ratio for wind/bump rejection
 * - Speech-locked asymmetric noise floor tracker (quiet distant speech never raises noise floor)
 * - Strict noise-gated AGC up to +26 dB (20x) with speech hangover & soft-knee peak limiting
 * - 512-pt STFT Wiener spectral denoiser + dynamic 20ms syllable leveler for STT clarity
 */
object JarvisAudioDsp {
  const val SAMPLE_RATE = 16000

  // 2nd-order Butterworth high-pass @ fc=100 Hz, fs=16000 Hz
  private const val HPF_B0 = 0.9726138f
  private const val HPF_B1 = -1.9452276f
  private const val HPF_B2 = 0.9726138f
  private const val HPF_A1 = -1.9444780f
  private const val HPF_A2 = 0.9459777f

  // 1-pole low-pass @ ~300 Hz to separate rumble from 300Hz-3.8kHz voice band
  private const val SPEECH_LP_ALPHA = 0.1112f

  private class ButterworthHighPass {
    private var z1 = 0f
    private var z2 = 0f

    fun reset() {
      z1 = 0f
      z2 = 0f
    }

    fun processSample(x: Float): Float {
      val y = HPF_B0 * x + z1
      z1 = HPF_B1 * x - HPF_A1 * y + z2
      z2 = HPF_B2 * x - HPF_A2 * y
      return y
    }
  }

  data class FrameMetrics(
    val rawAvgAmp: Double,
    val rawPeakAbs: Int,
    val conditionedRms: Float,
    val noiseFloorRms: Float,
    val speechBandRms: Float,
    val snrRatio: Float,
    val zcr: Float,
    val isVoicedSpeech: Boolean,
    val activeGain: Float
  )

  /**
   * Stateful real-time audio conditioner for the continuous 80ms audio loop.
   * Lifts soft and far-field (2-5m+) voices clearly for KWS & VAD while holding idle noise flat.
   */
  class StreamingConditioner {
    private val hpf = ButterworthHighPass()
    private var lpState = 0.0f
    private var presPrev = 0.0f
    private var noiseFloorRms = 0.0030f
    private var noiseBandFloorRms = 0.0022f
    private var smoothGain = 1.0f
    private var warmupFrames = 0
    private var hangoverFrames = 0

    fun resetNoiseProfile() {
      hpf.reset()
      lpState = 0.0f
      presPrev = 0.0f
      noiseFloorRms = 0.0030f
      noiseBandFloorRms = 0.0022f
      smoothGain = 1.0f
      warmupFrames = 0
      hangoverFrames = 0
    }

    /**
     * Conditions [shortBuf] (`0 until count`) into [outFloat] (`0 until count`),
     * optionally writing amplified Int16 PCM into [outConditionedPcm].
     */
    fun processFrame(
      shortBuf: ShortArray,
      count: Int,
      outFloat: FloatArray,
      outConditionedPcm: ShortArray? = null,
      farFieldMode: Boolean = true,
      neuralVadHint: ((FloatArray, Float) -> Boolean)? = null
    ): FrameMetrics {
      if (count <= 0) {
        return FrameMetrics(0.0, 0, 0f, noiseFloorRms, 0f, 1f, 0f, false, 1f)
      }

      var rawSumAbs = 0.0
      var rawPeak = 0
      var hpSumSq = 0.0
      var hpPeak = 0f
      var speechBandSumSq = 0.0
      var zeroCrossings = 0
      var lastSignPos = false

      for (i in 0 until count) {
        val rawS = shortBuf[i].toInt()
        val absS = abs(rawS)
        rawSumAbs += absS
        if (absS > rawPeak) rawPeak = absS

        val x = rawS / 32768.0f
        val y = hpf.processSample(x)
        outFloat[i] = y

        val absY = abs(y)
        if (absY > hpPeak) hpPeak = absY
        hpSumSq += (y * y).toDouble()

        lpState += SPEECH_LP_ALPHA * (y - lpState)
        val band = y - lpState
        speechBandSumSq += (band * band).toDouble()

        val curPos = y >= 0f
        if (i > 0 && curPos != lastSignPos) {
          zeroCrossings++
        }
        lastSignPos = curPos
      }

      val rawAvgAmp = rawSumAbs / count
      val frameRms = sqrt(hpSumSq / count).toFloat()
      val speechBandRms = sqrt(speechBandSumSq / count).toFloat()
      val zcr = zeroCrossings.toFloat() / max(1, count - 1)
      val speechShare = if (frameRms > 0.0001f) (speechBandRms / frameRms) else 0f

      // Fast initial room calibration during first 4 frames (~320ms), then speech-locked noise tracking
      if (warmupFrames < 4) {
        warmupFrames++
        val capFrame = min(frameRms, 0.032f)
        val capBand = min(speechBandRms, 0.025f)
        noiseFloorRms = (noiseFloorRms * 0.55f + capFrame * 0.45f).coerceIn(0.00055f, 0.045f)
        noiseBandFloorRms = (noiseBandFloorRms * 0.55f + capBand * 0.45f).coerceIn(0.00045f, 0.038f)
      }

      val snrRatio = frameRms / max(noiseFloorRms, 0.00055f)
      val speechSnrRatio = speechBandRms / max(noiseBandFloorRms, 0.00045f)

      val vadSlice = if (neuralVadHint != null) {
        if (count == outFloat.size) outFloat else outFloat.copyOf(count)
      } else null
      val neuralDetected = if (vadSlice != null && neuralVadHint != null) {
        neuralVadHint(vadSlice, noiseFloorRms)
      } else false

      val isVoicedSpeech = if (farFieldMode) {
        (snrRatio >= 1.62f &&
          speechSnrRatio >= 1.52f &&
          speechShare >= 0.34f &&
          frameRms >= 0.00085f &&
          rawPeak >= 24 &&
          zcr in 0.012f..0.80f) ||
          (frameRms >= noiseFloorRms + 0.0045f && speechShare >= 0.38f && rawPeak >= 45) ||
          (neuralDetected && frameRms >= 0.00065f && rawPeak >= 18)
      } else {
        (snrRatio >= 1.85f && frameRms >= 0.0022f && rawPeak >= 70 && zcr in 0.015f..0.72f) ||
          (frameRms >= noiseFloorRms + 0.0085f && rawPeak >= 110) ||
          (neuralDetected && frameRms >= 0.0014f && rawPeak >= 45)
      }

      if (isVoicedSpeech) {
        hangoverFrames = if (farFieldMode) 3 else 2
      } else if (hangoverFrames > 0) {
        hangoverFrames--
      }

      // Update noise floor ONLY on quiet non-speech frames so soft distant voices never push it up
      if (!isVoicedSpeech && hangoverFrames == 0) {
        if (frameRms < noiseFloorRms) {
          noiseFloorRms = (noiseFloorRms * 0.82f + frameRms * 0.18f).coerceIn(0.00055f, 0.045f)
          noiseBandFloorRms = (noiseBandFloorRms * 0.82f + speechBandRms * 0.18f).coerceIn(0.00045f, 0.038f)
        } else if (frameRms < noiseFloorRms * 1.26f && frameRms < 0.032f) {
          noiseFloorRms = (noiseFloorRms * 0.975f + frameRms * 0.025f).coerceIn(0.00055f, 0.045f)
          noiseBandFloorRms = (noiseBandFloorRms * 0.975f + speechBandRms * 0.025f).coerceIn(0.00045f, 0.038f)
        }
      }

      // Close/loud speech must not be run through the far-field 20x AGC: it would be crushed.
      val nearFieldDetected = rawPeak >= 18000 || frameRms >= 0.07f
      val maxGain = when {
        nearFieldDetected -> 3.0f
        farFieldMode -> 20.0f
        else -> 10.0f
      }
      val desiredTargetRms = when {
        nearFieldDetected -> 0.10f
        farFieldMode -> 0.165f
        else -> 0.14f
      }
      val peakSafeCap = if (hpPeak > 0.001f) (0.76f / hpPeak) else maxGain
      val speechActiveForGain = isVoicedSpeech || hangoverFrames > 0

      val targetGain = when {
        frameRms < 0.00045f -> 1.0f
        speechActiveForGain -> min(desiredTargetRms / frameRms, peakSafeCap).coerceIn(1.0f, maxGain)
        else -> 1.0f
      }
      val coeff = if (targetGain > smoothGain) 0.45f else 0.15f
      smoothGain = (smoothGain * (1.0f - coeff) + targetGain * coeff).coerceIn(1.0f, maxGain)

      var pPrev = presPrev
      for (i in 0 until count) {
        val hpVal = outFloat[i]
        val crisp = if (farFieldMode && !nearFieldDetected) {
          val shelf = 1.14f * (hpVal - 0.24f * pPrev)
          pPrev = hpVal
          shelf
        } else {
          pPrev = hpVal
          hpVal
        }

        val scaled = crisp * smoothGain
        val limited = if (nearFieldDetected) {
          scaled.coerceIn(-0.97f, 0.97f)
        } else {
          softLimit(scaled, knee = 0.74f, headroom = 0.22f)
        }
        outFloat[i] = limited
        if (outConditionedPcm != null) {
          outConditionedPcm[i] = (limited * 32767.0f).toInt()
            .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            .toShort()
        }
      }
      presPrev = pPrev

      return FrameMetrics(
        rawAvgAmp = rawAvgAmp,
        rawPeakAbs = rawPeak,
        conditionedRms = frameRms,
        noiseFloorRms = noiseFloorRms,
        speechBandRms = speechBandRms,
        snrRatio = snrRatio,
        zcr = zcr,
        isVoicedSpeech = isVoicedSpeech,
        activeGain = smoothGain
      )
    }
  }

  /**
   * Classifies an utterance as close/near-field (loud, high-SNR) vs far-field so the DSP can
   * avoid over-processing loud, already-clean speech. Near-field speech run through the far-field
   * AGC + pre-emphasis + denoiser + hard limiter becomes crushed and garbled for STT.
   */
  private fun isNearFieldPcm(pcm: ShortArray): Boolean {
    if (pcm.isEmpty()) return false
    var peak = 0
    var sumSq = 0.0
    for (s in pcm) {
      val v = s.toInt()
      val a = if (v < 0) -v else v
      if (a > peak) peak = a
      sumSq += (v * v).toDouble()
    }
    val rms = sqrt(sumSq / pcm.size) / 32768.0
    return peak >= 18000 || rms >= 0.07
  }

  /**
   * Conditions captured PCM utterance for offline/cloud STT & speaker verification:
   * 1) 2nd-order 100 Hz Butterworth high-pass filter
   * 2) Neural speech denoiser (if bundled) OR 512-pt STFT Wiener spectral denoiser
   * 3) Dynamic 20ms noise-gated syllable compressor/leveler (lifts quiet/trailing far-field words up to 22x)
   * 4) Gentle consonant presence lift + soft-knee peak limiting
   * 5) Leading & trailing silence padding
   *
   * Near-field (close/loud) speech skips the denoiser, pre-emphasis and tanh limiter so clear,
   * close-range commands are transcribed accurately instead of being crushed by the far-field chain.
   */
  fun preparePcmForStt(
    pcm: ShortArray,
    leadSilenceMs: Int = 180,
    trailSilenceMs: Int = 240,
    farFieldMode: Boolean = true,
    neuralDenoiser: ((FloatArray) -> FloatArray?)? = null
  ): ShortArray {
    if (pcm.isEmpty()) return pcm

    val hpf = ButterworthHighPass()
    val hp = FloatArray(pcm.size)
    for (i in pcm.indices) {
      hp[i] = hpf.processSample(pcm[i] / 32768.0f)
    }

    val nearField = isNearFieldPcm(pcm)
    val denoised = if (nearField) {
      hp // high-SNR close speech: skip denoiser to avoid muffling consonants
    } else {
      neuralDenoiser?.invoke(hp) ?: spectralWienerDenoise(hp, farFieldMode)
    }
    val leveled = applyDynamicSpeechLeveler(denoised, farFieldMode = farFieldMode && !nearField, nearField = nearField)

    var presPrev = 0f
    val leadSamples = (SAMPLE_RATE * leadSilenceMs.coerceAtLeast(0)) / 1000
    val trailSamples = (SAMPLE_RATE * trailSilenceMs.coerceAtLeast(0)) / 1000
    val out = ShortArray(leadSamples + leveled.size + trailSamples)

    for (idx in leveled.indices) {
      val s = leveled[idx]
      val eq = if (farFieldMode && !nearField) {
        val v = 1.12f * (s - 0.22f * presPrev)
        presPrev = s
        v
      } else {
        presPrev = s
        s
      }
      val limited = if (nearField) {
        eq.coerceIn(-0.98f, 0.98f)
      } else {
        softLimit(eq, knee = 0.78f, headroom = 0.20f)
      }
      out[leadSamples + idx] = (limited * 32767.0f).toInt()
        .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        .toShort()
    }
    return out
  }

  private fun softLimit(x: Float, knee: Float, headroom: Float): Float {
    val a = abs(x)
    val limited = if (a > knee) {
      val sign = if (x >= 0f) 1.0f else -1.0f
      val excess = a - knee
      sign * (knee + headroom * tanh((excess * 3.0f).toDouble()).toFloat())
    } else {
      x
    }
    return limited.coerceIn(-0.98f, 0.98f)
  }

  /**
   * 512-point radix-2 STFT (50% overlap, sqrt-Hann synthesis) Wiener spectral denoiser.
   * Estimates stationary room fan/AC/hiss spectrum from the quietest frames and attenuates it
   * by up to 16 dB without hollow metallic artifacts.
   */
  private fun spectralWienerDenoise(input: FloatArray, farFieldMode: Boolean): FloatArray {
    val n = 512
    val hop = 256
    val bins = n / 2 + 1
    if (input.size < n + hop) return input

    val frameCount = ((input.size - n) / hop) + 1
    if (frameCount < 4) return input

    val sqrtHann = FftTables.sqrtHann512
    val real = FloatArray(n)
    val imag = FloatArray(n)

    val frameMag = Array(frameCount) { FloatArray(bins) }
    val frameEnergy = DoubleArray(frameCount)

    for (f in 0 until frameCount) {
      val start = f * hop
      for (i in 0 until n) {
        real[i] = input[start + i] * sqrtHann[i]
        imag[i] = 0f
      }
      fft512(real, imag, inverse = false)
      var e = 0.0
      val mags = frameMag[f]
      for (k in 0 until bins) {
        val re = real[k]
        val im = imag[k]
        val p = re * re + im * im
        mags[k] = p
        e += p.toDouble()
      }
      frameEnergy[f] = e
    }

    // Estimate stationary room noise power per frequency bin from lowest-energy non-empty frames
    val indexed = frameEnergy.indices
      .filter { frameEnergy[it] > 1e-12 }
      .sortedBy { frameEnergy[it] }
    if (indexed.size < 2) return input

    val noiseSampleCount = max(2, indexed.size / 6).coerceAtMost(24)
    val noisePower = FloatArray(bins)
    for (i in 0 until noiseSampleCount) {
      val mags = frameMag[indexed[i]]
      for (k in 0 until bins) {
        noisePower[k] += mags[k]
      }
    }
    val invNoiseCnt = 1.0f / noiseSampleCount
    for (k in 0 until bins) {
      noisePower[k] *= invNoiseCnt
    }

    val overSub = if (farFieldMode) 1.48f else 1.18f
    val spectralFloor = 0.16f // max ~16 dB bin attenuation preserves voice warmth
    val prevGain = FloatArray(bins) { 1.0f }
    val curGain = FloatArray(bins)
    val smoothedGain = FloatArray(bins)
    val out = FloatArray(input.size)
    val normAccum = FloatArray(input.size)

    for (f in 0 until frameCount) {
      val start = f * hop
      for (i in 0 until n) {
        real[i] = input[start + i] * sqrtHann[i]
        imag[i] = 0f
      }
      fft512(real, imag, inverse = false)

      for (k in 0 until bins) {
        val p = max(real[k] * real[k] + imag[k] * imag[k], 1e-12f)
        val rawG = ((p - overSub * noisePower[k]) / p).coerceIn(spectralFloor, 1.0f)
        val gTime = prevGain[k] * 0.42f + rawG * 0.58f
        prevGain[k] = gTime
        curGain[k] = gTime
      }

      // 3-tap frequency smoothing eliminates musical-noise whistling
      for (k in 0 until bins) {
        val left = curGain[max(0, k - 1)]
        val mid = curGain[k]
        val right = curGain[min(bins - 1, k + 1)]
        smoothedGain[k] = 0.18f * left + 0.64f * mid + 0.18f * right
      }

      real[0] *= smoothedGain[0]
      imag[0] *= smoothedGain[0]
      real[bins - 1] *= smoothedGain[bins - 1]
      imag[bins - 1] *= smoothedGain[bins - 1]
      for (k in 1 until bins - 1) {
        val g = smoothedGain[k]
        real[k] *= g
        imag[k] *= g
        real[n - k] *= g
        imag[n - k] *= g
      }

      fft512(real, imag, inverse = true)
      for (i in 0 until n) {
        val w = sqrtHann[i]
        out[start + i] += real[i] * w
        normAccum[start + i] += w * w
      }
    }

    for (i in out.indices) {
      val wSum = normAccum[i]
      if (wSum > 0.05f) {
        out[i] /= wSum
      } else {
        out[i] = input[i]
      }
    }
    return out
  }

  /**
   * Dynamic 20ms block leveler / compressor: smoothly boosts quiet & trailing far-field syllables
   * up to ~0.16 RMS (max 22x) while noise-gating silent pauses so background noise isn't pumped.
   */
  private fun applyDynamicSpeechLeveler(
    input: FloatArray,
    farFieldMode: Boolean,
    nearField: Boolean = false
  ): FloatArray {
    if (input.isEmpty()) return input
    val blockSize = 320 // 20ms @ 16kHz
    val numBlocks = (input.size + blockSize - 1) / blockSize
    if (numBlocks <= 1) return input

    val blockRms = FloatArray(numBlocks)
    val blockPeak = FloatArray(numBlocks)
    val nonSilentRms = ArrayList<Float>(numBlocks)

    for (b in 0 until numBlocks) {
      val start = b * blockSize
      val end = min(input.size, start + blockSize)
      var sumSq = 0.0
      var pk = 0f
      for (i in start until end) {
        val v = input[i]
        val a = abs(v)
        if (a > pk) pk = a
        sumSq += (v * v).toDouble()
      }
      val r = sqrt(sumSq / max(1, end - start)).toFloat()
      blockRms[b] = r
      blockPeak[b] = pk
      if (r > 1e-5f) nonSilentRms.add(r)
    }

    if (nonSilentRms.isEmpty()) return input
    nonSilentRms.sort()
    val noiseBaseline = nonSilentRms[(nonSilentRms.size * 0.16f).toInt().coerceIn(0, nonSilentRms.lastIndex)]
    val gateFloor = when {
      nearField -> 0.0030f
      farFieldMode -> 0.00075f
      else -> 0.0020f
    }
    val gateThreshold = max(noiseBaseline * 1.48f, gateFloor)

    val maxGain = when {
      nearField -> 4.0f
      farFieldMode -> 22.0f
      else -> 10.0f
    }
    val targetRms = when {
      nearField -> 0.12f
      farFieldMode -> 0.16f
      else -> 0.14f
    }
    val gains = FloatArray(numBlocks)

    // Forward pass target gains per 20ms block
    for (b in 0 until numBlocks) {
      val r = blockRms[b]
      val pk = blockPeak[b]
      val pkCap = if (pk > 0.001f) (0.78f / pk) else maxGain
      gains[b] = if (r >= gateThreshold && r > 0.0003f) {
        min(targetRms / r, pkCap).coerceIn(1.0f, maxGain)
      } else {
        1.0f
      }
    }

    // Attack/release smoothing + brief lookahead across adjacent blocks so syllable onsets aren't clipped
    for (b in numBlocks - 2 downTo 0) {
      if (gains[b + 1] < gains[b]) {
        gains[b] = min(gains[b], gains[b + 1] * 1.25f)
      } else if (blockRms[b + 1] >= gateThreshold && blockRms[b] < gateThreshold) {
        // Gentle ramp up 20ms before speech onset
        gains[b] = max(gains[b], min(gains[b + 1] * 0.72f, maxGain))
      }
    }
    var smooth = gains[0]
    for (b in 0 until numBlocks) {
      val target = gains[b]
      val coeff = if (target < smooth) 0.55f else 0.26f
      smooth += (target - smooth) * coeff
      gains[b] = smooth
    }

    // Linearly interpolate block gains sample-by-sample for click-free output
    val out = FloatArray(input.size)
    for (b in 0 until numBlocks) {
      val start = b * blockSize
      val end = min(input.size, start + blockSize)
      val g0 = gains[b]
      val g1 = gains[min(numBlocks - 1, b + 1)]
      val span = max(1, end - start).toFloat()
      for (i in start until end) {
        val frac = (i - start) / span
        val g = g0 + (g1 - g0) * frac
        out[i] = input[i] * g
      }
    }
    return out
  }

  private object FftTables {
    const val N = 512
    val sqrtHann512 = FloatArray(N) { i ->
      sqrt(0.5 * (1.0 - cos(2.0 * PI * i / N))).toFloat()
    }
    val bitRev = IntArray(N).apply {
      var j = 0
      for (i in 0 until N) {
        this[i] = j
        var bit = N shr 1
        while (bit > 0 && (j and bit) != 0) {
          j = j xor bit
          bit = bit shr 1
        }
        j = j xor bit
      }
    }
    val cosFwd = FloatArray(N / 2) { k -> cos(-2.0 * PI * k / N).toFloat() }
    val sinFwd = FloatArray(N / 2) { k -> sin(-2.0 * PI * k / N).toFloat() }
  }

  private fun fft512(real: FloatArray, imag: FloatArray, inverse: Boolean) {
    val n = FftTables.N
    val bitRev = FftTables.bitRev
    for (i in 0 until n) {
      val j = bitRev[i]
      if (i < j) {
        val tr = real[i]
        real[i] = real[j]
        real[j] = tr
        val ti = imag[i]
        imag[i] = imag[j]
        imag[j] = ti
      }
    }

    val signScale = if (inverse) -1.0f else 1.0f
    var len = 2
    while (len <= n) {
      val half = len shr 1
      val step = n / len
      var base = 0
      while (base < n) {
        for (k in 0 until half) {
          val tblIdx = k * step
          val wRe = FftTables.cosFwd[tblIdx]
          val wIm = FftTables.sinFwd[tblIdx] * signScale
          val even = base + k
          val odd = even + half
          val tRe = real[odd] * wRe - imag[odd] * wIm
          val tIm = real[odd] * wIm + imag[odd] * wRe
          real[odd] = real[even] - tRe
          imag[odd] = imag[even] - tIm
          real[even] = real[even] + tRe
          imag[even] = imag[even] + tIm
        }
        base += len
      }
      len = len shl 1
    }

    if (inverse) {
      val invN = 1.0f / n
      for (i in 0 until n) {
        real[i] *= invN
        imag[i] *= invN
      }
    }
  }
}
