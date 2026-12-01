package expo.modules.jarviscore

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineDolphinModelConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineMoonshineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import java.io.File

/**
 * 100% offline speech-to-text supporting both:
 * - "moonshine": Sherpa-ONNX Moonshine Tiny EN int8 (English Only mode)
 * - "dolphin": Sherpa-ONNX Dolphin Base CTC Multi-Lang int8 (Tamil + English Auto/Tamil mode)
 * Only one recognizer is kept in RAM at any time so 4 GB RAM devices stay smooth.
 */
class JarvisOfflineStt(private val context: Context) {
  companion object {
    private const val TAG = "JarvisOfflineStt"
    private const val SAMPLE_RATE = 16000
    private val MOONSHINE_FILES = listOf(
      "preprocess.onnx",
      "encode.int8.onnx",
      "uncached_decode.int8.onnx",
      "cached_decode.int8.onnx",
      "tokens.txt"
    )
    private val DOLPHIN_FILES = listOf(
      "model.int8.onnx",
      "tokens.txt"
    )
    private val WHISPER_FILES = listOf(
      "encoder.int8.onnx",
      "decoder.int8.onnx",
      "tokens.txt"
    )
    private val CONTROL_TAG_REGEX = Regex("<[^>]+>")
  }

  private var recognizer: OfflineRecognizer? = null
  private var loadedEngine: String? = null

  private fun desiredEngine(): String {
    val cfg = JarvisPrefs.getConfig(context)
    return when (cfg.sttEngine) {
      "moonshine" -> "moonshine"
      "dolphin" -> if (hasBundledDolphin()) "dolphin" else "moonshine"
      "whisper" -> if (hasBundledWhisper()) "whisper" else "moonshine"
      else -> when {
        cfg.languageMode == "ta" -> "dolphin"
        hasBundledWhisper() -> "whisper" // upgraded default: Whisper for English
        else -> "moonshine"
      }
    }
  }

  private fun hasBundledDolphin(): Boolean {
    return try {
      context.assets.open("asr_multi/model.int8.onnx").close()
      true
    } catch (_: Throwable) {
      false
    }
  }

  private fun hasBundledWhisper(): Boolean {
    return try {
      context.assets.open("whisper/encoder.int8.onnx").close()
      true
    } catch (_: Throwable) {
      false
    }
  }

  private fun isMeaningfulTranscript(text: String): Boolean =
    text.any { it.isLetterOrDigit() || it in '\u0B80'..'\u0BFF' }

  @Synchronized
  fun ensureInitialized(): Boolean {
    var target = desiredEngine()
    if (target == "dolphin" && !hasBundledDolphin()) {
      target = "moonshine"
    }
    if (recognizer != null && loadedEngine == target) return true
    if (recognizer != null && loadedEngine != target) {
      release()
    }

    return try {
      val config = when (target) {
        "dolphin" -> {
          val dir = JarvisAssetUtils.ensureAssetGroup(context, "asr_multi", "asr_dolphin_v1", DOLPHIN_FILES)
          OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80, dither = 0.0f),
            modelConfig = OfflineModelConfig(
              dolphin = OfflineDolphinModelConfig(
                model = File(dir, "model.int8.onnx").absolutePath
              ),
              tokens = File(dir, "tokens.txt").absolutePath,
              numThreads = 2,
              debug = false,
              provider = "cpu"
            )
          )
        }
        "whisper" -> {
          val dir = JarvisAssetUtils.ensureAssetGroup(context, "whisper", "asr_whisper_v1", WHISPER_FILES)
          OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80, dither = 0.0f),
            modelConfig = OfflineModelConfig(
              whisper = OfflineWhisperModelConfig(
                encoder = File(dir, "encoder.int8.onnx").absolutePath,
                decoder = File(dir, "decoder.int8.onnx").absolutePath,
                language = "en",
                task = "transcribe",
                tailPaddings = -1
              ),
              tokens = File(dir, "tokens.txt").absolutePath,
              numThreads = 2,
              debug = false,
              provider = "cpu"
            )
          )
        }
        else -> {
          val dir = JarvisAssetUtils.ensureAssetGroup(context, "asr", "asr_moonshine_v1", MOONSHINE_FILES)
          OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80, dither = 0.0f),
            modelConfig = OfflineModelConfig(
              moonshine = OfflineMoonshineModelConfig(
                preprocessor = File(dir, "preprocess.onnx").absolutePath,
                encoder = File(dir, "encode.int8.onnx").absolutePath,
                uncachedDecoder = File(dir, "uncached_decode.int8.onnx").absolutePath,
                cachedDecoder = File(dir, "cached_decode.int8.onnx").absolutePath
              ),
              tokens = File(dir, "tokens.txt").absolutePath,
              numThreads = 2,
              debug = false,
              provider = "cpu"
            )
          )
        }
      }

      recognizer = OfflineRecognizer(assetManager = null, config = config)
      loadedEngine = target
      Log.i(TAG, "Offline STT ready (engine=$target)")
      true
    } catch (e: Throwable) {
      Log.e(TAG, "Offline STT ($target) init failed", e)
      false
    }
  }

  @Synchronized
  fun transcribePcm(
    pcm: ShortArray,
    prepareAudio: Boolean = true,
    farFieldMode: Boolean = true
  ): String? {
    if (pcm.isEmpty()) return null
    if (!ensureInitialized()) return null
    val rec = recognizer ?: return null

    val conditioned = if (prepareAudio) {
      val cfg = JarvisPrefs.getConfig(context)
      JarvisAudioDsp.preparePcmForStt(
        pcm,
        leadSilenceMs = 180,
        trailSilenceMs = 240,
        farFieldMode = farFieldMode && cfg.farFieldCapture,
        neuralDenoiser = { samples ->
          JarvisNeuralAudio.denoiseUtterance(context, samples, cfg.voiceDenoiser)
        }
      )
    } else pcm
    val floatSamples = FloatArray(conditioned.size) { idx -> conditioned[idx] / 32768.0f }
    val stream = rec.createStream()
    return try {
      stream.acceptWaveform(floatSamples, SAMPLE_RATE)
      rec.decode(stream)
      val raw = rec.getResult(stream).text
      val cleaned = raw
        .replace(CONTROL_TAG_REGEX, " ")
        .replace(Regex("\\s+"), " ")
        .trim()
        .trim('。', '．', ',', ';', ':')
        .trim()
      if (cleaned.isNotEmpty() && isMeaningfulTranscript(cleaned)) cleaned else null
    } catch (e: Throwable) {
      Log.e(TAG, "Offline STT decode failed", e)
      null
    } finally {
      try {
        stream.release()
      } catch (_: Throwable) {
      }
    }
  }

  @Synchronized
  fun release() {
    try {
      recognizer?.release()
    } catch (_: Throwable) {
    }
    recognizer = null
    loadedEngine = null
  }
}
