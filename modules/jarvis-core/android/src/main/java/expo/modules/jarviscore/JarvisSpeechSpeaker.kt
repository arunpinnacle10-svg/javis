package expo.modules.jarviscore

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class JarvisSpeechSpeaker(private val context: Context) {
  companion object {
    private const val TAG = "JarvisTTS"
    @Volatile var isAnySpeaking: Boolean = false
      private set
    @Volatile var lastSpeakEndedAtMs: Long = 0L
      private set
  }

  @Volatile
  var isSpeaking: Boolean = false
    private set

  private var tts: TextToSpeech? = null
  @Volatile
  private var isReady = false
  private val initLatch = CountDownLatch(1)
  private val mainHandler = Handler(Looper.getMainLooper())
  @Volatile
  private var currentDoneCallback: (() -> Unit)? = null
  @Volatile
  private var activeUtteranceId: String? = null
  @Volatile
  private var activeDoneLatch: CountDownLatch? = null

  init {
    mainHandler.post {
      tts = TextToSpeech(context.applicationContext) { status ->
        if (status == TextToSpeech.SUCCESS) {
          val langRes = tts?.setLanguage(Locale.US)
          if (langRes == TextToSpeech.LANG_MISSING_DATA || langRes == TextToSpeech.LANG_NOT_SUPPORTED) {
            tts?.language = Locale.getDefault()
          }
          applyBestVoice(JarvisPrefs.getConfig(context).voiceName)
          isReady = true
        } else {
          Log.e(TAG, "TTS initialization failed with status=$status")
        }
        initLatch.countDown()
      }.apply {
        setOnUtteranceProgressListener(object : UtteranceProgressListener() {
          override fun onStart(utteranceId: String?) {
            if (utteranceId == null || utteranceId == activeUtteranceId) {
              this@JarvisSpeechSpeaker.isSpeaking = true
              isAnySpeaking = true
            }
          }

          override fun onDone(utteranceId: String?) {
            if (utteranceId == null || utteranceId == activeUtteranceId) {
              finishActiveUtterance()
            }
          }

          override fun onStop(utteranceId: String?, interrupted: Boolean) {
            if (utteranceId == null || utteranceId == activeUtteranceId) {
              finishActiveUtterance()
            }
          }

          @Deprecated("Deprecated in Java")
          override fun onError(utteranceId: String?) {
            if (utteranceId == null || utteranceId == activeUtteranceId) {
              finishActiveUtterance()
            }
          }

          override fun onError(utteranceId: String?, errorCode: Int) {
            if (utteranceId == null || utteranceId == activeUtteranceId) {
              finishActiveUtterance()
            }
          }
        })
      }
    }
  }

  private fun finishActiveUtterance() {
    isSpeaking = false
    isAnySpeaking = false
    lastSpeakEndedAtMs = System.currentTimeMillis()
    activeUtteranceId = null
    val cb = currentDoneCallback
    currentDoneCallback = null
    cb?.invoke()
  }

  private fun containsTamilScript(text: String): Boolean =
    text.any { it in '\u0B80'..'\u0BFF' }

  fun hasTamilVoice(): Boolean {
    if (!isReady) initLatch.await(2, TimeUnit.SECONDS)
    val engine = tts ?: return false
    val voices = try { engine.voices } catch (_: Throwable) { null } ?: return false
    return voices.any { it.locale.language == "ta" }
  }

  private fun applyBestVoice(preferredName: String, forTamil: Boolean = false) {
    val engine = tts ?: return
    val voices = try { engine.voices } catch (_: Throwable) { null } ?: return

    if (forTamil) {
      if (preferredName.isNotBlank()) {
        val exactTa = voices.firstOrNull { it.name == preferredName && it.locale.language == "ta" }
        if (exactTa != null) {
          engine.language = exactTa.locale
          engine.voice = exactTa
          return
        }
      }
      val tamilVoice = voices
        .filter { it.locale.language == "ta" }
        .sortedByDescending { v ->
          var score = v.quality
          if (!v.isNetworkConnectionRequired) score += 100
          if (v.locale.country.equals("IN", ignoreCase = true)) score += 30
          score
        }
        .firstOrNull()
      if (tamilVoice != null) {
        engine.language = tamilVoice.locale
        engine.voice = tamilVoice
      } else {
        engine.language = Locale("ta", "IN")
      }
      return
    }

    if (preferredName.isNotBlank()) {
      val exact = voices.firstOrNull { it.name == preferredName }
      if (exact != null && exact.locale.language == "en") {
        engine.language = exact.locale
        engine.voice = exact
        return
      }
    }
    // Prefer natural high-quality local English voices (British/US/Indian neural voices, avoiding robotic fallbacks)
    val ranked = voices
      .filter { it.locale.language == "en" }
      .sortedByDescending { v ->
        var score = v.quality
        val n = v.name.lowercase()
        if (!v.isNetworkConnectionRequired) score += 120
        if (n.contains("gb")) score += 80
        if (n.contains("iom") || n.contains("iol") || n.contains("rjs") || n.contains("tpf") || n.contains("sfg")) score += 45
        if (n.contains("neural") || n.contains("wavenet")) score += 35
        if (!n.contains("local") && v.quality >= Voice.QUALITY_HIGH) score += 20
        if (n.contains("espeak")) score -= 250
        score
      }
    val chosen = ranked.firstOrNull()
    if (chosen != null) {
      engine.language = chosen.locale
      engine.voice = chosen
    } else {
      engine.language = Locale.US
    }
  }

  fun getAvailableVoices(): List<Map<String, Any?>> {
    if (!isReady) initLatch.await(3, TimeUnit.SECONDS)
    val engine = tts ?: return emptyList()
    val voices = try { engine.voices } catch (_: Throwable) { null } ?: return emptyList()
    return voices
      .filter { it.locale.language == "en" || it.locale.language == "ta" }
      .sortedWith(
        compareBy<Voice> { if (it.locale.language == "ta") 0 else 1 }
          .thenByDescending { !it.isNetworkConnectionRequired }
          .thenByDescending { it.quality }
          .thenBy { it.locale.country }
          .thenBy { it.name }
      )
      .take(28)
      .map { v ->
        mapOf(
          "name" to v.name,
          "locale" to "${v.locale.language}-${v.locale.country}",
          "quality" to v.quality,
          "offline" to !v.isNetworkConnectionRequired
        )
      }
  }

  /**
   * Speaks text and blocks up to maxWaitSeconds so the background mic stays muted until finished.
   * Dynamically switches between Tamil (ta-IN) and English voices per utterance script.
   */
  fun speakAndWait(text: String, maxWaitSeconds: Long = 45L) {
    val clean = text.trim()
      .replace("...", ", ")
      .replace("…", ", ")
      .replace("—", ", ")
      .replace(Regex("[*#`_]"), " ")
      .replace(Regex("\\s+"), " ")
    if (clean.isEmpty()) return

    if (!isReady) {
      initLatch.await(3, TimeUnit.SECONDS)
    }
    if (!isReady) return

    val cfg = JarvisPrefs.getConfig(context)
    val useTamilVoice = containsTamilScript(clean) ||
      (cfg.languageMode == "ta" && !clean.any { it in 'A'..'Z' || it in 'a'..'z' })
    val id = UUID.randomUUID().toString()
    val doneLatch = CountDownLatch(1)
    activeUtteranceId = id
    activeDoneLatch = doneLatch
    currentDoneCallback = { doneLatch.countDown() }
    isSpeaking = true
    isAnySpeaking = true

    mainHandler.post {
      try {
        val engine = tts
        if (engine == null) {
          finishActiveUtterance()
          return@post
        }
        applyBestVoice(cfg.voiceName, forTamil = useTamilVoice)
        engine.setSpeechRate(cfg.speechRate)
        engine.setPitch(cfg.speechPitch)
        val res = engine.speak(clean.take(3800), TextToSpeech.QUEUE_FLUSH, null, id)
        if (res != TextToSpeech.SUCCESS) {
          finishActiveUtterance()
        }
      } catch (_: Throwable) {
        finishActiveUtterance()
      }
    }

    doneLatch.await(maxWaitSeconds, TimeUnit.SECONDS)
    if (activeUtteranceId == id) {
      activeUtteranceId = null
      activeDoneLatch = null
      currentDoneCallback = null
    }
    isSpeaking = false
    isAnySpeaking = false
    lastSpeakEndedAtMs = System.currentTimeMillis()
  }

  fun speakAsync(text: String) {
    Thread {
      speakAndWait(text)
    }.start()
  }

  fun stop() {
    isSpeaking = false
    isAnySpeaking = false
    lastSpeakEndedAtMs = System.currentTimeMillis()
    activeDoneLatch?.countDown()
    activeDoneLatch = null
    mainHandler.post {
      try {
        tts?.stop()
      } catch (_: Throwable) {
      }
      finishActiveUtterance()
    }
  }

  fun release() {
    stop()
    mainHandler.post {
      try {
        tts?.shutdown()
      } catch (_: Throwable) {
      }
      tts = null
    }
  }
}
