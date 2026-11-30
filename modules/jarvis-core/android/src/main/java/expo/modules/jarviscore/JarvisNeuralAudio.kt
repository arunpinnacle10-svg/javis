package expo.modules.jarviscore

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiser
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserGtcrnModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Optional neural speech enhancement (Sherpa-ONNX GTCRN) and neural VAD (Silero VAD).
 * Loads automatically when assets are bundled (`assets/enhance/gtcrn_simple.onnx` and
 * `assets/vad/silero_vad.onnx`), and falls back gracefully with zero memory overhead when absent.
 */
object JarvisNeuralAudio {
  private const val TAG = "JarvisNeuralAudio"
  private const val SAMPLE_RATE = 16000
  private const val ENHANCE_ASSET_REL = "enhance/gtcrn_simple.onnx"
  private const val VAD_ASSET_REL = "vad/silero_vad.onnx"

  private var denoiser: OfflineSpeechDenoiser? = null
  private var denoiserChecked = false

  private var vad: Vad? = null
  private var vadChecked = false

  private fun hasAsset(context: Context, relPath: String): Boolean {
    return try {
      context.assets.open(relPath).close()
      true
    } catch (_: Throwable) {
      false
    }
  }

  fun hasBundledDenoiser(context: Context): Boolean = hasAsset(context, ENHANCE_ASSET_REL)

  fun hasBundledVad(context: Context): Boolean = hasAsset(context, VAD_ASSET_REL)

  @Synchronized
  fun ensureDenoiser(context: Context): OfflineSpeechDenoiser? {
    if (denoiser != null) return denoiser
    if (denoiserChecked) return null
    denoiserChecked = true
    if (!hasBundledDenoiser(context)) return null
    return try {
      val dir = JarvisAssetUtils.ensureAssetGroup(
        context = context,
        assetFolder = "enhance",
        destFolder = "enhance_v1",
        files = listOf("gtcrn_simple.onnx")
      )
      val cfg = OfflineSpeechDenoiserConfig(
        model = OfflineSpeechDenoiserModelConfig(
          gtcrn = OfflineSpeechDenoiserGtcrnModelConfig(
            model = File(dir, "gtcrn_simple.onnx").absolutePath
          ),
          numThreads = 2,
          debug = false,
          provider = "cpu"
        )
      )
      OfflineSpeechDenoiser(assetManager = null, config = cfg).also {
        denoiser = it
        Log.i(TAG, "GTCRN neural speech enhancer ready")
      }
    } catch (e: Throwable) {
      Log.w(TAG, "GTCRN neural denoiser unavailable; using spectral DSP fallback", e)
      null
    }
  }

  @Synchronized
  fun ensureVad(context: Context): Vad? {
    if (vad != null) return vad
    if (vadChecked) return null
    vadChecked = true
    if (!hasBundledVad(context)) return null
    return try {
      val dir = JarvisAssetUtils.ensureAssetGroup(
        context = context,
        assetFolder = "vad",
        destFolder = "vad_v1",
        files = listOf("silero_vad.onnx")
      )
      val cfg = VadModelConfig(
        sileroVadModelConfig = SileroVadModelConfig(
          model = File(dir, "silero_vad.onnx").absolutePath,
          threshold = 0.34f,
          minSilenceDuration = 0.24f,
          minSpeechDuration = 0.08f,
          windowSize = 512,
          maxSpeechDuration = 15.0f
        ),
        sampleRate = SAMPLE_RATE,
        numThreads = 1,
        provider = "cpu",
        debug = false
      )
      Vad(assetManager = null, config = cfg).also {
        vad = it
        Log.i(TAG, "Silero neural VAD ready")
      }
    } catch (e: Throwable) {
      Log.w(TAG, "Silero VAD unavailable; using dual-band acoustic VAD", e)
      null
    }
  }

  /**
   * Runs GTCRN speech enhancement with modest pre-normalization so very quiet far-field
   * voices stay cleanly inside GTCRN's dynamic range. Returns null if not bundled.
   */
  @Synchronized
  fun denoiseUtterance(context: Context, samples: FloatArray): FloatArray? {
    if (samples.size < 256) return null
    val engine = ensureDenoiser(context) ?: return null
    return try {
      var sumSq = 0.0
      var peak = 0f
      for (s in samples) {
        sumSq += (s * s).toDouble()
        val a = abs(s)
        if (a > peak) peak = a
      }

      val rms = sqrt(sumSq / samples.size).toFloat()
      val preGain = if (rms > 0.0005f) {
        val byRms = 0.08f / rms
        val byPeak = if (peak > 0.001f) 0.55f / peak else byRms
        minOf(byRms, byPeak).coerceIn(1.0f, 8.0f)
      } else 1.0f

      val scaled = if (preGain > 1.05f) {
        FloatArray(samples.size) { idx -> (samples[idx] * preGain).coerceIn(-0.95f, 0.95f) }
      } else samples

      val out = engine.run(scaled, SAMPLE_RATE)
      out.samples
    } catch (e: Throwable) {
      Log.w(TAG, "GTCRN denoise failed; falling back to spectral DSP", e)
      null
    }
  }

  fun denoiseUtterance(context: Context, samples: FloatArray, engine: String): FloatArray? =
    when (engine) {
      "rnnoise" -> JarvisRnnoise.denoise(samples)
      else -> denoiseUtterance(context, samples)
    }

  /**
   * Feeds a streaming 80ms frame into Silero VAD with conservative rumble-filtered pre-gain
   * and returns whether neural speech was detected, draining buffered segments safely.
   */
  @Synchronized
  fun detectStreamingSpeech(vadInstance: Vad?, samples: FloatArray, noiseFloorRms: Float): Boolean {
    if (vadInstance == null || samples.isEmpty()) return false
    return try {
      val preGain = (0.045f / maxOf(noiseFloorRms, 0.0015f)).coerceIn(1.0f, 7.5f)
      val input = if (preGain > 1.05f) {
        FloatArray(samples.size) { idx -> (samples[idx] * preGain).coerceIn(-0.92f, 0.92f) }
      } else samples
      vadInstance.acceptWaveform(input)
      while (!vadInstance.empty()) {
        vadInstance.pop()
      }
      vadInstance.isSpeechDetected()
    } catch (_: Throwable) {
      false
    }
  }

  @Synchronized
  fun resetVad() {
    try {
      vad?.reset()
    } catch (_: Throwable) {
    }
  }

  @Synchronized
  fun releaseDenoiser() {
    try { denoiser?.release() } catch (_: Throwable) {}
    denoiser = null
    denoiserChecked = false
  }

  @Synchronized
  fun release() {
    try { denoiser?.release() } catch (_: Throwable) {}
    try { vad?.release() } catch (_: Throwable) {}
    denoiser = null
    denoiserChecked = false
    vad = null
    vadChecked = false
  }
}
