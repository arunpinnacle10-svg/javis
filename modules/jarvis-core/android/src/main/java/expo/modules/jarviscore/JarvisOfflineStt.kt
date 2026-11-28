package expo.modules.jarviscore

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineMoonshineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import java.io.File
import java.io.FileOutputStream

/**
 * 100% offline speech-to-text backed by Sherpa-ONNX Moonshine Tiny EN int8.
 */
class JarvisOfflineStt(private val context: Context) {
  companion object {
    private const val TAG = "JarvisOfflineStt"
    private const val SAMPLE_RATE = 16000
    private val ASSET_FILES = listOf(
      "preprocess.onnx",
      "encode.int8.onnx",
      "uncached_decode.int8.onnx",
      "cached_decode.int8.onnx",
      "tokens.txt"
    )
  }

  private var recognizer: OfflineRecognizer? = null

  @Synchronized
  fun ensureInitialized(): Boolean {
    if (recognizer != null) return true
    return try {
      val dir = ensureModelFiles()
      val config = OfflineRecognizerConfig(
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
      recognizer = OfflineRecognizer(assetManager = null, config = config)
      Log.i(TAG, "Offline Moonshine STT ready")
      true
    } catch (e: Throwable) {
      Log.e(TAG, "Offline Moonshine STT init failed", e)
      false
    }
  }

  private fun ensureModelFiles(): File {
    val dir = File(context.filesDir, "asr_moonshine_v1")
    if (!dir.exists()) dir.mkdirs()

    for (name in ASSET_FILES) {
      val dest = File(dir, name)
      if (!dest.exists() || dest.length() == 0L) {
        context.assets.open("asr/$name").use { input ->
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
      val text = rec.getResult(stream).text.trim()
      text.ifBlank { null }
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
  }
}
