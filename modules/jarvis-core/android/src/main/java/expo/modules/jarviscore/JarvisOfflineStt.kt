package expo.modules.jarviscore

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineDolphinModelConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineMoonshineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import java.io.File
import java.io.FileOutputStream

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
    private val CONTROL_TAG_REGEX = Regex("<[^>]+>")
  }

  private var recognizer: OfflineRecognizer? = null
  private var loadedEngine: String? = null

  private fun desiredEngine(): String {
    val mode = JarvisPrefs.getConfig(context).languageMode
    return if (mode == "en") "moonshine" else "dolphin"
  }

  private fun hasBundledDolphin(): Boolean {
    return try {
      context.assets.open("asr_multi/model.int8.onnx").close()
      true
    } catch (_: Throwable) {
      false
    }
  }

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
      val config = if (target == "dolphin") {
        val dir = ensureAssetGroup("asr_multi", "asr_dolphin_v1", DOLPHIN_FILES)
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
      } else {
        val dir = ensureAssetGroup("asr", "asr_moonshine_v1", MOONSHINE_FILES)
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

      recognizer = OfflineRecognizer(assetManager = null, config = config)
      loadedEngine = target
      Log.i(TAG, "Offline STT ready (engine=$target)")
      true
    } catch (e: Throwable) {
      Log.e(TAG, "Offline STT ($target) init failed", e)
      false
    }
  }

  private fun ensureAssetGroup(assetFolder: String, destFolder: String, files: List<String>): File {
    val dir = File(context.filesDir, destFolder)
    if (!dir.exists()) dir.mkdirs()

    for (name in files) {
      val dest = File(dir, name)
      if (!dest.exists() || dest.length() == 0L) {
        context.assets.open("$assetFolder/$name").use { input ->
          FileOutputStream(dest).use { output ->
            val buf = ByteArray(65536)
            while (true) {
              val n = input.read(buf)
              if (n <= 0) break
              output.write(buf, 0, n)
            }
          }
        }
      }
    }
    return dir
  }

  @Synchronized
  fun transcribePcm(pcm: ShortArray): String? {
    if (pcm.isEmpty()) return null
    if (!ensureInitialized()) return null
    val rec = recognizer ?: return null

    val floatSamples = FloatArray(pcm.size) { idx -> pcm[idx] / 32768.0f }
    val stream = rec.createStream()
    return try {
      stream.acceptWaveform(floatSamples, SAMPLE_RATE)
      rec.decode(stream)
      val raw = rec.getResult(stream).text
      val cleaned = raw
        .replace(CONTROL_TAG_REGEX, " ")
        .replace(Regex("\\s+"), " ")
        .trim()
      cleaned.ifBlank { null }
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
