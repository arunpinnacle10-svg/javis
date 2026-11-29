package expo.modules.jarviscore

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Locale

/**
 * Offline on-device wake-word detector backed by Sherpa-ONNX Zipformer2 KWS.
 * Copies bundled assets into app filesDir atomically so threshold/keywords can be tuned dynamically.
 */
class JarvisWakeWordEngine(private val context: Context) {
  companion object {
    private const val TAG = "JarvisWakeWord"
    private const val SAMPLE_RATE = 16000
    private val MODEL_ASSETS = listOf(
      "encoder.int8.onnx",
      "decoder.int8.onnx",
      "joiner.int8.onnx",
      "tokens.txt"
    )

    private val GREETING_PREFIX =
      "(?:hey|hi|hii|hello|helo|halo|ok|okay|okey|yo|oi|a|eh|uh|please|can\\s+you|could\\s+you|would\\s+you|excuse\\s+me|pardon\\s+me|listen|sorry|dear|mr\\.?|mister|boss|bro|buddy|friend|sir|mate|chief|come\\s+on|awake|wake\\s+up|are\\s+you\\s+(?:there|awake))"

    private val WAKE_FILLER_ONLY_REGEX = Regex(
      "^(?i)(?:wake\\s+up(?:\\s+please)?|awake(?:\\s+please|\\s+now)?|are\\s+you\\s+(?:there|awake|listening)|you\\s+(?:there|awake|listening)|can\\s+you\\s+(?:hear\\s+me|help\\s+me)|listen(?:ing)?(?:\\s+to\\s+me)?|please|bro|boss|buddy|friend|sir)[\\s.!?,]*$"
    )

    private val JARVIS_CORE =
      "(?:j[aeou]?r?v[ieauoy][szh]{1,2}|j[aeo]vis|javirs|jervis|jarvice|jarvish|jarves|jovis|charvis|harvis)"

    private val GREETED_LOOSE_JARVIS =
      "(?:travis|service|davis|jovis|jarvis|javis|javirs|jervis|jarvice|jarvish|jarves|charvis|harvis)"

    private val WAKE_PREFIX_REGEX = Regex(
      "^(?i)(?:$GREETING_PREFIX[\\s,;:-]+)?($JARVIS_CORE)\\b[\\s,;:-]*(.*)$"
    )

    private val GREETED_WAKE_REGEX = Regex(
      "^(?i)$GREETING_PREFIX[\\s,;:-]+($GREETED_LOOSE_JARVIS|buddy|boss|bro|friend|sir|assistant|computer)\\b[\\s,;:-]*(.*)$"
    )

    private val TRAILING_WAKE_REGEX = Regex(
      "^(?i)(?:(hey|hi|hello|okay|ok|yo|listen|please|excuse\\s+me|wake\\s+up|awake|are\\s+you\\s+(?:there|awake))[\\s,;:-]+($JARVIS_CORE)|($JARVIS_CORE)[\\s,;:-]+(please|awake|wake\\s+up|are\\s+you\\s+there))[\\s.!?,]*$"
    )

    private val BARE_WAKE_UP_REGEX = Regex(
      "^(?i)(?:wake\\s+up(?:\\s+please)?|awake(?:\\s+please|\\s+now)?|are\\s+you\\s+(?:there|awake|listening)|can\\s+you\\s+hear\\s+me|excuse\\s+me)[\\s,;:-]*(.*)$"
    )

    private val TAMIL_WAKE_REGEX = Regex(
      "^(?:ஹே|ஹாய்|ஓகே|வணக்கம்)?\\s*(ஜார்விஸ்|ஜாவிஸ்)\\s*(.*)$"
    )

    private val STRICT_STANDALONE_TAGS = setOf("@jarvis", "@javis", "@jervis", "@wake_up", "@excuse_me")

    data class WakeTranscriptMatch(
      val keywordTag: String,
      val inlineCommand: String?
    )

    fun matchWakeTranscript(rawTranscript: String): WakeTranscriptMatch? {
      val cleaned = rawTranscript.trim()
        .replace(Regex("[.!?。．,;:]+$"), "")
        .replace(Regex("\\s+"), " ")
        .trim()
      if (cleaned.isEmpty()) return null

      TAMIL_WAKE_REGEX.matchEntire(cleaned)?.let { m ->
        val tail = m.groupValues[2].trim()
        return WakeTranscriptMatch("stt_tamil_jarvis", tail.ifBlank { null })
      }

      GREETED_WAKE_REGEX.matchEntire(cleaned)?.let { m ->
        val word = m.groupValues[1].lowercase()
        val tail = m.groupValues[2].trim()
        return WakeTranscriptMatch("stt_ask_$word", tail.ifBlank { null })
      }

      TRAILING_WAKE_REGEX.matchEntire(cleaned)?.let { m ->
        val word = m.groupValues[2].ifBlank { m.groupValues[3] }.lowercase()
        return WakeTranscriptMatch("stt_$word", null)
      }

      BARE_WAKE_UP_REGEX.matchEntire(cleaned)?.let { m ->
        val tail = m.groupValues[1].trim()
        return WakeTranscriptMatch("stt_wake_up", tail.ifBlank { null })
      }

      val m = WAKE_PREFIX_REGEX.matchEntire(cleaned) ?: return null
      val spokenWake = m.groupValues[1].lowercase()
      val tail = m.groupValues[2].trim()
      val hadGreeting = Regex("^(?i)$GREETING_PREFIX\\b").containsMatchIn(cleaned)

      // Accept bare Jarvis phonetic variants cleanly even without greeting
      if (!hadGreeting && spokenWake !in setOf("jarvis", "javis", "javirs", "jervis", "jarvish", "jarvice", "jarves", "jovis")) {
        return null
      }
      return WakeTranscriptMatch(
        keywordTag = "stt_$spokenWake",
        inlineCommand = tail.ifBlank { null }
      )
    }

    /**
     * Strips leading wake/ask phrase when user says "Hey Jarvis ..." while already in Stay-Awake mode.
     * Returns empty string if the user only said the wake phrase or a wake check-in like "Jarvis wake up".
     */
    fun stripLeadingWakePhrase(rawTranscript: String): String {
      val match = matchWakeTranscript(rawTranscript) ?: return rawTranscript.trim()
      val tail = match.inlineCommand?.trim() ?: ""
      if (tail.isEmpty() || WAKE_FILLER_ONLY_REGEX.matches(tail)) {
        return ""
      }
      return tail
    }

    fun isWakeFillerOnly(text: String): Boolean = WAKE_FILLER_ONLY_REGEX.matches(text.trim())
  }

  private var spotter: KeywordSpotter? = null
  private var stream: OnlineStream? = null

  @Synchronized
  fun init(threshold: Float = 0.25f, farFieldMode: Boolean = true) {
    release()
    val modelDir = ensureModelFiles(threshold, farFieldMode)
    val scale = if (farFieldMode) 0.34f else 0.36f
    val minThresh = if (farFieldMode) 0.012f else 0.015f
    val baseThresh = ((threshold - 0.10f) * scale).coerceIn(minThresh, 0.18f)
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
        modelType = "zipformer2"
      ),
      maxActivePaths = if (farFieldMode) 12 else 10,
      keywordsFile = File(modelDir, "keywords.txt").absolutePath,
      keywordsScore = if (farFieldMode) 2.0f else 1.9f,
      keywordsThreshold = baseThresh,
      numTrailingBlanks = 1
    )

    spotter = KeywordSpotter(assetManager = null, config = config)
    stream = spotter?.createStream("")
    Log.i(TAG, "Sherpa-ONNX KeywordSpotter initialized (threshold=$threshold, base=$baseThresh, farField=$farFieldMode)")
  }

  private fun ensureModelFiles(threshold: Float, farFieldMode: Boolean): File {
    val dir = JarvisAssetUtils.ensureAssetGroup(context, "kws", "kws_v1", MODEL_ASSETS)
    val keywordsDest = File(dir, "keywords.txt")
    val tuned = context.assets.open("kws/keywords.txt").use { input ->
      buildKeywordsWithThreshold(input.bufferedReader().readText(), threshold, farFieldMode)
    }
    val ok = ByteArrayInputStream(tuned.toByteArray(Charsets.UTF_8)).use { bytesIn ->
      JarvisAssetUtils.copyStreamAtomically(bytesIn, keywordsDest, minBytes = 1L)
    }
    if (!ok) {
      throw IllegalStateException("Failed to write wake-word keywords file")
    }
    return dir
  }

  private fun buildKeywordsWithThreshold(
    template: String,
    threshold: Float,
    farFieldMode: Boolean
  ): String {
    val scale = if (farFieldMode) 0.34f else 0.36f
    val minThresh = if (farFieldMode) 0.012f else 0.015f
    val base = ((threshold - 0.10f) * scale).coerceIn(minThresh, 0.18f)
    val strict = (base * 1.9f).coerceIn(0.08f, 0.28f)
    return template.lines()
      .filter { it.isNotBlank() }
      .joinToString("\n") { line ->
        val trimmed = line.trimEnd()
        val isStandalone = STRICT_STANDALONE_TAGS.any { tag -> trimmed.endsWith(tag) }
        val chosen = if (isStandalone) strict else base
        trimmed.replace(Regex("#[0-9.]+"), "#${"%.2f".format(Locale.US, chosen)}")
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
