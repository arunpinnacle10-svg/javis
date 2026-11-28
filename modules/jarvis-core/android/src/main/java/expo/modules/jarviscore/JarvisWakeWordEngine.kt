package expo.modules.jarviscore

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.File
import java.io.FileOutputStream

/**
 * Offline on-device wake-word detector backed by Sherpa-ONNX Zipformer KWS.
 * Copies bundled assets into app filesDir once so threshold/keywords can be tuned dynamically.
 */
class JarvisWakeWordEngine(private val context: Context) {
  companion object {
    private const val TAG = "JarvisWakeWord"
    private const val SAMPLE_RATE = 16000
    private val ASSET_FILES = listOf(
      "encoder.int8.onnx",
      "decoder.int8.onnx",
      "joiner.int8.onnx",
      "tokens.txt",
      "keywords.txt"
    )
  }

  private var spotter: KeywordSpotter? = null
  private var stream: OnlineStream? = null

  @Synchronized
  fun init(threshold: Float = 0.25f) {
    release()
    val modelDir = ensureModelFiles(threshold)
    val config = KeywordSpotterConfig(
      featConfig = FeatureConfig(
        sampleRate = SAMPLE_RATE,
        featureDim = 80,
        dither = 0.0f
      ),
      modelConfig = OnlineModelConfig(
        transducer = OnlineTransducerModelConfig(
          encoder = File(modelDir, "encoder.int8.onnx").absolutePath,
          decoder = File(modelDir, "decoder.int8.onnx").absolutePath,
          joiner = File(modelDir, "joiner.int8.onnx").absolutePath
        ),
        tokens = File(modelDir, "tokens.txt").absolutePath,
        numThreads = 2,
        debug = false,
        provider = "cpu",
        modelType = "zipformer"
      ),
      maxActivePaths = 4,
      keywordsFile = File(modelDir, "keywords.txt").absolutePath,
      keywordsScore = 1.5f,
      keywordsThreshold = threshold.coerceIn(0.05f, 0.85f),
      numTrailingBlanks = 1
    )

    spotter = KeywordSpotter(assetManager = null, config = config)
    stream = spotter?.createStream("")
    Log.i(TAG, "Sherpa-ONNX KeywordSpotter initialized (threshold=$threshold)")
  }

  private fun ensureModelFiles(threshold: Float): File {
    val dir = File(context.filesDir, "kws_v1")
    if (!dir.exists()) dir.mkdirs()

    for (name in ASSET_FILES) {
      val dest = File(dir, name)
      // Always refresh keywords.txt when threshold changes; copy heavy onnx once.
      if (!dest.exists() || dest.length() == 0L || name == "keywords.txt") {
        context.assets.open("kws/$name").use { input ->
          FileOutputStream(dest).use { output ->
            if (name == "keywords.txt") {
              val text = input.bufferedReader().readText()
              // Apply user sensitivity to the default threshold values
              val tuned = buildKeywordsWithThreshold(text, threshold)
              output.write(tuned.toByteArray(Charsets.UTF_8))
            } else {
              input.copyTo(output)
            }
          }
        }
      }
    }
    return dir
  }

  private fun buildKeywordsWithThreshold(template: String, threshold: Float): String {
    val base = threshold.coerceIn(0.08f, 0.75f)
    val strict = (base + 0.14f).coerceIn(0.15f, 0.85f)
    return template.lines()
      .filter { it.isNotBlank() }
      .joinToString("\n") { line ->
        when {
          line.contains("@jarvis") && !line.contains("hey_jarvis") && !line.contains("okay_jarvis") ->
            line.replace(Regex("#[0-9.]+"), "#${"%.2f".format(strict)}")
          else ->
            line.replace(Regex("#[0-9.]+"), "#${"%.2f".format(base)}")
        }
      } + "\n"
  }

  @Synchronized
  fun acceptAudio(samples: FloatArray): String? {
    val sp = spotter ?: return null
    val st = stream ?: return null
    st.acceptWaveform(samples, SAMPLE_RATE)
    while (sp.isReady(st)) {
      sp.decode(st)
      val result = sp.getResult(st)
      if (result.keyword.isNotEmpty()) {
        sp.reset(st)
        return result.keyword
      }
    }
    return null
  }

  @Synchronized
  fun reset() {
    val sp = spotter ?: return
    val st = stream ?: return
    sp.reset(st)
  }

  @Synchronized
  fun release() {
    try {
      stream?.release()
    } catch (_: Throwable) {
    }
    try {
      spotter?.release()
    } catch (_: Throwable) {
    }
    stream = null
    spotter = null
  }
}
