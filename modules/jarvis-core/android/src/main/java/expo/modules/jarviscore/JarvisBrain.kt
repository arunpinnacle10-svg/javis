package expo.modules.jarviscore

import android.content.Context
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class BrainResult(
  val transcript: String?,
  val reply: String,
  val executedActions: List<String>
)

object JarvisBrain {
  private const val TAG = "JarvisBrain"

  // Hybrid ("both online + offline") mode: try every configured online model FIRST,
  // round-robin, one short time budget per model per round, up to 3 rounds, then fall
  // back to the offline brain. Tune these two constants to change cloud patience.
  private const val CLOUD_ATTEMPT_TIMEOUT_MS = 1000L
  private const val CLOUD_STT_TIMEOUT_MS = 8000L // cloud speech-to-text needs more than 1s to transcribe audio
  private const val MAX_CLOUD_ROUNDS = 3

  private val roundRobinCursor = java.util.concurrent.atomic.AtomicInteger(0)

  private val cloudRaceExecutor: java.util.concurrent.ExecutorService by lazy {
    java.util.concurrent.Executors.newFixedThreadPool(2) { r ->
      Thread(r, "JarvisCloudRace").apply { isDaemon = true }
    }
  }

  /** Runs [block] with a hard wall-clock budget; returns null (and cancels) on timeout. */
  private fun <T> raceCloudCall(timeoutMs: Long, block: () -> T?): T? {
    val future = cloudRaceExecutor.submit<T?> { block() }
    return try {
      future.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
    } catch (_: java.util.concurrent.TimeoutException) {
      future.cancel(true)
      Log.w(TAG, "Cloud model exceeded ${timeoutMs}ms budget; moving to next candidate")
      null
    } catch (e: Throwable) {
      Log.w(TAG, "Cloud attempt failed: ${e.message}")
      null
    }
  }

  private fun availableCloudProviders(cfg: JarvisConfig): List<JarvisConfig> = buildList {
    if (cfg.geminiApiKey.isNotBlank()) add(cfg.copy(aiProvider = "gemini"))
    if (cfg.groqApiKey.isNotBlank()) add(cfg.copy(aiProvider = "groq"))
  }

  /** Round-robin order; each request starts with the next provider so load is spread. */
  private fun roundRobinProviders(providers: List<JarvisConfig>): List<JarvisConfig> {
    if (providers.size <= 1) return providers
    val start = ((roundRobinCursor.getAndIncrement() % providers.size) + providers.size) % providers.size
    return providers.drop(start) + providers.take(start)
  }

  /** Final spoken fallback when every online AND offline path failed to produce an answer. */
  fun networkIssueReply(cfg: JarvisConfig): BrainResult = BrainResult(
    null,
    if (cfg.languageMode == "ta") {
      "மன்னிக்கவும், நெட்வொர்க் பிரச்சனையால் உங்கள் கட்டளையை செயல்படுத்த முடியவில்லை."
    } else {
      "Sorry, I can't process your command due to a network issue."
    },
    emptyList()
  )

  /**
   * Online-first answer resolver for hybrid mode: round-robin across every configured
   * cloud model, CLOUD_ATTEMPT_TIMEOUT_MS per model per round, MAX_CLOUD_ROUNDS rounds.
   * Returns null only when every attempt failed (caller then falls back to offline).
   */
  private fun runCloudRoundRobin(
    context: Context,
    cfg: JarvisConfig,
    prompt: String,
    wavBytes: ByteArray?
  ): BrainResult? {
    val providers = availableCloudProviders(cfg)
    if (providers.isEmpty()) return null
    val ordered = roundRobinProviders(providers)
    for (round in 0 until MAX_CLOUD_ROUNDS) {
      for (providerCfg in ordered) {
        val res = raceCloudCall(CLOUD_ATTEMPT_TIMEOUT_MS) {
          runAgentLoop(context, providerCfg, prompt, wavBytes, attemptTimeoutMs = CLOUD_ATTEMPT_TIMEOUT_MS)
        }
        if (res != null) {
          Log.i(TAG, "Cloud answered via ${providerCfg.aiProvider} on round ${round + 1}")
          return res
        }
      }
    }
    return null
  }

  /** Groq half of the hybrid voice race: Whisper STT, then fast local intent or Groq chat. */
  private fun groqVoiceAnswer(
    context: Context,
    cfg: JarvisConfig,
    wavBytes: ByteArray,
    contextInfo: String
  ): BrainResult? {
    val transcript = transcribeGroqWhisper(
      cfg.groqApiKey,
      wavBytes,
      cfg.languageMode,
      attemptTimeoutMs = CLOUD_STT_TIMEOUT_MS
    ) ?: return null
    if (transcript.isBlank()) return null
    val offline = tryOfflineCommand(context, transcript)
    if (offline != null) return offline
    val res = runAgentLoop(
      context,
      cfg,
      initialUserPrompt = "Device context:\n$contextInfo\n\nUser request: $transcript",
      wavBytes = null,
      attemptTimeoutMs = CLOUD_STT_TIMEOUT_MS
    )
    return res?.copy(transcript = transcript)
  }

  private val BASE_SYSTEM_INSTRUCTIONS = """
You are JARVIS, Tony Stark's witty, calm, human-like AI companion inside the user's Android phone.
Talk like a real, sharp co-pilot — warm, natural, with casual contractions ("I'm", "gotcha", "on it, boss"). Keep replies compact and fast: 1-2 crisp conversational sentences max (2-3 short lines only for news/diagnostics), zero fluff or bullet lists in speech.

Always respond with valid JSON matching this schema:
{
  "transcript": "what the user said (or empty string if text input)",
  "reply": "casual natural human-like spoken response",
  "actions": [
    { "type": "action_name", ... }
  ]
}

Available action types:
- {"type":"open_app","app":"WhatsApp"}
- {"type":"click_text","text":"Send"}
- {"type":"type_text","text":"hello","target":"Message"}
- {"type":"tap_xy","x":540,"y":1200}
- {"type":"scroll","direction":"down|up|left|right"}
- {"type":"system_action","action":"back|home|recents|notifications|quick_settings|lock_screen|screenshot|power_dialog"}
- {"type":"flashlight","state":"on|off|toggle|sos|blink"}
- {"type":"volume","action":"up|down|mute|unmute|set","percent":60}
- {"type":"media","action":"play|pause|stop|next|previous|play_song","query":"optional song, artist, or radio genre","platform":"optional: local|radio|spotify|youtube_music|youtube"}
- {"type":"brightness","action":"up|down|max|min|set","percent":70}
- {"type":"dnd","enabled":true}
- {"type":"call","target":"Mom or +123456","direct":true}
- {"type":"send_message","recipient":"name or number","text":"message","app":"whatsapp|sms"}
- {"type":"set_alarm","hour":7,"minute":30,"label":"Wake up"}
- {"type":"set_timer","seconds":120,"label":"Tea"}
- {"type":"open_settings","panel":"wifi|bluetooth|display|sound|battery|storage|accessibility|notifications|assistant|location|airplane|write_settings|dnd"}
- {"type":"web_search","query":"..."}
- {"type":"web_fact","query":"..."}
- {"type":"play_youtube","query":"..."}
- {"type":"open_url","url":"https://..."}
- {"type":"speed_test"}
- {"type":"diagnose_phone"}
- {"type":"auto_fix"}
- {"type":"read_news","category":"general|tech|world|business|science|india|tamil","limit":5}
- {"type":"read_notifications"}
- {"type":"reply_notification","target":"sender or app","text":"reply text"}
- {"type":"read_screen"}
- {"type":"device_status"}

If you need live screen nodes, news, speed test, diagnostics, or web facts before giving your final reply, put that inspection action in "actions" first and the runtime will give you the result in the next step. Only run actions the user asked for.
""".trimIndent()

  private val BASE_OFFLINE_LLM_SYSTEM = """
You are JARVIS, Tony Stark's warm, sharp, human-like AI co-pilot inside the user's phone.
Reply naturally with contractions ("Sure thing", "Got it, boss") in 1-2 short punchy sentences max.
Never use ellipses, placeholder dots, or empty JSON templates.
""".trimIndent()

  private fun languageRule(mode: String): String = when (mode) {
    "ta" -> "Language rule: Always understand Tamil and English, and write your \"reply\" strictly in warm, natural spoken Tamil script (தமிழ்) using simple everyday Tamil words. Keep JSON field keys and action types in English."
    "en" -> "Language rule: Respond in natural, friendly English."
    else -> "Language rule: Support BOTH Tamil and English seamlessly (including Tanglish like \"torch podu\" or \"news padi\"). When the user speaks or writes in Tamil or Tanglish, reply in warm natural spoken Tamil script (தமிழ்); when they use English, reply in English."
  }

  private fun offlineLanguageRule(mode: String): String = when (mode) {
    "ta" -> "Reply in simple natural Tamil script (தமிழ்)."
    "en" -> "Reply in clear, casual English."
    else -> "Reply in casual English unless the user wrote in Tamil."
  }

  private fun systemInstructionsFor(cfg: JarvisConfig): String =
    "$BASE_SYSTEM_INSTRUCTIONS\n\n${languageRule(cfg.languageMode)}"

  private fun offlineSystemFor(cfg: JarvisConfig): String =
    "$BASE_OFFLINE_LLM_SYSTEM\n${offlineLanguageRule(cfg.languageMode)}"

  fun processText(context: Context, userText: String, source: String = "text"): BrainResult {
    val clean = userText.trim().trim('。', '．').trim()
    if (clean.isEmpty() || !clean.any { it.isLetterOrDigit() || it in '\u0B80'..'\u0BFF' }) {
      return BrainResult(null, "Didn't quite catch that — go ahead whenever you're ready.", emptyList())
    }

    val offlineFast = tryOfflineCommand(context, clean)
    if (offlineFast != null) return offlineFast

    val cfg = JarvisPrefs.getConfig(context)
    val contextInfo = buildDeviceContext(context)
    val compactInfo = buildCompactOfflineContext(context)
    val prompt = "Device context:\n$contextInfo\n\nUser request: $clean"

    // 1. Try cloud AI when configured and permitted by aiProvider
    val cloudResult = when (cfg.aiProvider) {
      "gemini" -> if (cfg.geminiApiKey.isNotBlank()) runAgentLoop(context, cfg, prompt, null) else null
      "groq" -> if (cfg.groqApiKey.isNotBlank()) runAgentLoop(context, cfg, prompt, null) else null
      "hybrid" -> runCloudRoundRobin(context, cfg, prompt, null)
      else -> null // "offline"
    }
    if (cloudResult != null) return cloudResult

    // 2. Fallback or explicit offline mode: RAM-aware on-device Qwen2.5 GGUF LLM (0.5B / 1.5B)
    val offlineLlmReply = runOfflineLlm(context, cfg, clean, compactInfo)
    if (offlineLlmReply != null) return offlineLlmReply

    // 3. If offline core didn't know and a single cloud provider is active, analyze online once more
    if (cfg.aiProvider != "offline" && cfg.aiProvider != "hybrid" && cfg.geminiApiKey.isNotBlank()) {
      val geminiFallback = runAgentLoop(context, cfg.copy(aiProvider = "gemini"), prompt, null)
      if (geminiFallback != null) return geminiFallback
    }

    // 4. Final live web answer fallback if online & no LLM answer yet
    val webAns = JarvisDeviceActions.fetchWebSummary(clean)
    if (webAns != null) {
      return BrainResult(clean, webAns, listOf("web_fact"))
    }

    return fallbackHelpReply(clean, cfg)
  }

  fun analyzeVoiceWithGemini(
    context: Context,
    wavBytes: ByteArray,
    attemptTimeoutMs: Long = 0
  ): BrainResult? {
    val cfg = JarvisPrefs.getConfig(context)
    if (cfg.aiProvider == "offline" || cfg.geminiApiKey.isBlank() || wavBytes.isEmpty()) {
      return null
    }
    val contextInfo = buildDeviceContext(context)
    return runAgentLoop(
      context,
      cfg.copy(aiProvider = "gemini"),
      initialUserPrompt = "Device context:\n$contextInfo\n\nListen very closely to the user's voice audio (it may be quiet, far-field from across a room, fast, or accented), put exact spoken words in \"transcript\", and reply in 1-2 crisp conversational sentences like Tony Stark's JARVIS. If the clip is only ambient noise or breathing with no clear speech, set both \"transcript\" and \"reply\" to \"\".",
      wavBytes = wavBytes,
      attemptTimeoutMs = attemptTimeoutMs
    )
  }

  fun processVoiceWav(context: Context, wavBytes: ByteArray): BrainResult? {
    val cfg = JarvisPrefs.getConfig(context)
    val contextInfo = buildDeviceContext(context)

    // Hybrid (both online + offline): race every configured cloud model first, round-robin,
    // 1s per model per round, 3 rounds. Caller falls back to offline STT + offline brain on null.
    if (cfg.aiProvider == "hybrid") {
      val providers = availableCloudProviders(cfg)
      if (providers.isNotEmpty()) {
        val ordered = roundRobinProviders(providers)
        for (round in 0 until MAX_CLOUD_ROUNDS) {
          for (providerCfg in ordered) {
            val res = raceCloudCall(CLOUD_STT_TIMEOUT_MS) {
              if (providerCfg.aiProvider == "gemini") {
                analyzeVoiceWithGemini(context, wavBytes, attemptTimeoutMs = CLOUD_STT_TIMEOUT_MS)
              } else {
                groqVoiceAnswer(context, providerCfg, wavBytes, contextInfo)
              }
            }
            if (res != null) return res
          }
        }
      }
      return null
    }

    if ((cfg.aiProvider == "gemini" || cfg.aiProvider == "hybrid") && cfg.geminiApiKey.isNotBlank()) {
      val res = analyzeVoiceWithGemini(context, wavBytes)
      if (res != null) return res
    }

    if (cfg.groqApiKey.isNotBlank() && (cfg.aiProvider == "groq" || cfg.aiProvider == "hybrid")) {
      val transcript = transcribeGroqWhisper(cfg.groqApiKey, wavBytes, cfg.languageMode)
      if (!transcript.isNullOrBlank()) {
        val offline = tryOfflineCommand(context, transcript)
        if (offline != null) return offline
        val res = runAgentLoop(
          context,
          cfg,
          initialUserPrompt = "Device context:\n$contextInfo\n\nUser request: $transcript",
          wavBytes = null
        )
        if (res != null) return res.copy(transcript = transcript)
      }
    }

    return null
  }

  private fun isPlaceholderOrBlank(text: String): Boolean {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return true
    if (trimmed == "..." || trimmed == ".." || trimmed == "." || trimmed == "…") return true
    return !trimmed.any { it.isLetterOrDigit() || it in '\u0B80'..'\u0BFF' }
  }

  private fun parseOfflineLlmResponse(
    context: Context,
    userQuery: String,
    raw: String
  ): BrainResult? {
    val parsed = parseJsonObject(raw)
    if (parsed == null) {
      val cleaned = raw
        .replace(Regex("<\\|[^|]+\\|>"), "")
        .replace(Regex("</?think>"), "")
        .trim()
        .take(420)
      return if (!isPlaceholderOrBlank(cleaned)) BrainResult(userQuery, cleaned, listOf("offline_llm")) else null
    }
    val rawReply = parsed.optString("reply").trim()
    val actionsArr = parsed.optJSONArray("actions") ?: JSONArray()
    val executed = mutableListOf("offline_llm")
    var ranValidAction = false
    for (i in 0 until actionsArr.length()) {
      val act = actionsArr.optJSONObject(i) ?: continue
      val type = act.optString("type").trim().lowercase()
      if (type.isEmpty() || type == "..." || type == "action_name") continue
      val out = JarvisActionExecutor.execute(context, act)
      executed.add("${out.name}: ${if (out.success) "OK" else out.message}")
      ranValidAction = true
    }
    if (isPlaceholderOrBlank(rawReply)) {
      return if (ranValidAction) BrainResult(userQuery, "All set.", executed) else null
    }
    return BrainResult(userQuery, rawReply, executed)
  }

  private fun runOfflineLlm(
    context: Context,
    cfg: JarvisConfig,
    userQuery: String,
    deviceContext: String
  ): BrainResult? {
    val fullPrompt = "Context: ${deviceContext.take(180)}\nUser: $userQuery"
    val raw = JarvisOfflineLlmBridge.queryOfflineLlm(context, fullPrompt, offlineSystemFor(cfg)) ?: return null
    val first = parseOfflineLlmResponse(context, userQuery, raw)
    if (first != null) return first

    // Retry once with an ultra-plain prompt if the tiny 0.5B model echoed punctuation/dots
    val plainSystem = "You are JARVIS, a friendly assistant. Reply in one clear, complete sentence using real words. ${offlineLanguageRule(cfg.languageMode)}"
    val retryRaw = JarvisOfflineLlmBridge.queryOfflineLlm(context, userQuery, plainSystem) ?: return null
    return parseOfflineLlmResponse(context, userQuery, retryRaw)
  }

  private fun isTamilOrTanglish(raw: String, mode: String): Boolean {
    if (mode == "ta") return true
    if (raw.any { it in '\u0B80'..'\u0BFF' }) return true
    val q = raw.lowercase()
    return q.contains("pannu") || q.contains("podu") || q.contains("padi") ||
      q.contains("thira") || q.contains("kootu") || q.contains("korai") ||
      q.contains("evlo") || q.contains("enna") || q.contains("seithi") ||
      q.contains("satham") || q.contains("vegam")
  }

  private fun localizedReply(taText: String, enText: String, tamil: Boolean): String =
    if (tamil) taText else enText

  private fun pickCasual(vararg options: String): String =
    options[(System.currentTimeMillis() % options.size).toInt()]

  /**
   * Zero-latency offline parser for English, Tamil (தமிழ்), and Tanglish commands.
   */
  fun tryOfflineCommand(context: Context, raw: String): BrainResult? {
    var cleanRaw = raw.trim().trimEnd('.', '!', '?', ',', ';', '。', '．').trim()
    val wakeStripped = JarvisWakeWordEngine.stripLeadingWakePhrase(cleanRaw)
    if (wakeStripped.isNotBlank() && wakeStripped.length < cleanRaw.length) {
      cleanRaw = wakeStripped.trimEnd('.', '!', '?', ',', ';', '。', '．').trim()
    }
    val fillerPrefix = Regex("^(?i)(hey\\s+jarvis|okay\\s+jarvis|hi\\s+jarvis|hello\\s+jarvis|hey\\s+javirs|hey\\s+javis|jarvis|javis|please|can\\s+you|could\\s+you|would\\s+you|kindly|just)\\b[,:\\s]*")
    repeat(3) {
      cleanRaw = cleanRaw.replace(fillerPrefix, "").trim()
    }
    if (cleanRaw.isEmpty() || !cleanRaw.any { it.isLetterOrDigit() || it in '\u0B80'..'\u0BFF' }) {
      return null
    }
    val q = cleanRaw.lowercase()
    val actions = mutableListOf<String>()
    val cfg = JarvisPrefs.getConfig(context)
    val tamil = isTamilOrTanglish(raw, cfg.languageMode)

    fun exec(jsonStr: String, spokenOverride: String? = null): BrainResult {
      val out = JarvisActionExecutor.execute(context, JSONObject(jsonStr))
      actions.add("${out.name}: ${if (out.success) "OK" else "FAIL"}")
      val msg = if (out.success && spokenOverride != null) spokenOverride else out.message
      return BrainResult(raw, msg, actions)
    }

    return when {
      q in listOf("hi", "hello", "hey", "yo", "hi jarvis", "hello jarvis", "வணக்கம்") -> {
        val st = JarvisDeviceActions.getDeviceStatus(context)
        val pct = st["batteryPercent"]
        BrainResult(
          raw,
          localizedReply(
            "வணக்கம்! ஜார்விஸ் தயார், பேட்டரி $pct% இருக்கு. சொல்லுங்க, என்ன பண்ணலாம்?",
            "Hey! All systems are green and battery's at $pct%. What's on your mind?",
            tamil
          ),
          emptyList()
        )
      }

      q in listOf("how are you", "how r u", "how are you doing", "how's it going", "hows it going", "are you there", "you there", "எப்படி இருக்க", "எப்படி இருக்கீங்க") -> {
        val st = JarvisDeviceActions.getDeviceStatus(context)
        val pct = st["batteryPercent"]
        BrainResult(
          raw,
          localizedReply(
            "நல்லா இருக்கேன் பாஸ்! சிஸ்டம் எல்லாம் சூப்பரா ஓடுது, பேட்டரி $pct%. சொல்லுங்க?",
            "Running smooth as ever, boss! Systems are green and battery's sitting at $pct% — what can I do for you?",
            tamil
          ),
          emptyList()
        )
      }

      q in listOf("who are you", "what is your name", "whats your name", "what's your name", "tell me about yourself", "நீ யார்") ->
        BrainResult(
          raw,
          localizedReply(
            "நான் ஜார்விஸ் — உங்கள் போனின் AI உதவியாளர். குரல் மூலம் போனை இயக்கவும், கேள்விகளுக்கு பதில் சொல்லவும் எப்போதும் தயாரா இருக்கேன்.",
            "I'm JARVIS, your personal AI co-pilot right inside your phone. Think of me as your pocket-sized suit assistant — just say the word.",
            tamil
          ),
          emptyList()
        )

      q in listOf("good morning", "morning", "காலை வணக்கம்") ->
        BrainResult(
          raw,
          localizedReply(
            "காலை வணக்கம் பாஸ்! இன்றைக்கு என்ன உதவி வேணும்?",
            "Morning, boss! Hope you slept well — ready whenever you are.",
            tamil
          ),
          emptyList()
        )

      q in listOf("good night", "night", "இரவு வணக்கம்") ->
        BrainResult(
          raw,
          localizedReply(
            "இனிய இரவு பாஸ்! எப்போது அழைத்தாலும் நான் விழித்திருப்பேன்.",
            "Good night, boss. Rest up — I'll keep an ear out if you need me.",
            tamil
          ),
          emptyList()
        )

      q in listOf("thanks", "thank you", "thank you jarvis", "thanks jarvis", "நன்றி") ->
        BrainResult(
          raw,
          localizedReply(
            "எப்போதும் உங்கள் சேவையில் பாஸ்!",
            "Anytime, boss — happy to help!",
            tamil
          ),
          emptyList()
        )

      q.contains("speed test") || q.contains("internet speed") || q.contains("network speed") ||
        q.contains("wifi speed") || q.contains("net speed") || q.contains("ஸ்பீட்") ||
        q.contains("வேகம்") || q.contains("நெட் வேகம்") -> {
        val out = JarvisActionExecutor.execute(context, JSONObject("""{"type":"speed_test"}"""))
        actions.add("${out.name}: ${if (out.success) "OK" else "FAIL"}")
        val msg = if (tamil) {
          "இன்டர்நெட் வேக சோதனை முடிந்தது. ${out.message}"
        } else out.message
        BrainResult(raw, msg, actions)
      }

      q.contains("fix my phone") || q.contains("auto fix") || q.contains("auto resolve") ||
        q.contains("resolve issue") || q.contains("fix problem") || q.contains("clean cache") ||
        q.contains("fix pannu") || q.contains("சரி செய்") || q.contains("சரி பண்ணு") ||
        q.contains("கேஷ் கிளியர்") -> {
        val out = JarvisActionExecutor.execute(context, JSONObject("""{"type":"auto_fix"}"""))
        actions.add("${out.name}: ${if (out.success) "OK" else "FAIL"}")
        val msg = if (tamil) "உங்கள் போன் பிரச்சனைகளை சரி செய்துவிட்டேன். ${out.message}" else out.message
        BrainResult(raw, msg, actions)
      }

      q.contains("diagnose") || q.contains("phone problem") || q.contains("where is the problem") ||
        q.contains("where is problem") || q.contains("check health") || q.contains("system check") ||
        q.contains("mobile issue") || q.contains("போன் செக்") || q.contains("போன் பிரச்சனை") ||
        q.contains("பிரச்சனை") || q.contains("செக் பண்ணு") -> {
        val out = JarvisActionExecutor.execute(context, JSONObject("""{"type":"diagnose_phone"}"""))
        actions.add("${out.name}: ${if (out.success) "OK" else "FAIL"}")
        val msg = if (tamil) "உங்கள் போன் முழு சோதனை முடிந்தது. ${out.message}" else out.message
        BrainResult(raw, msg, actions)
      }

      q == "go home" || q == "home" || q == "home screen" || q.contains("ஹோம்") ->
        exec(
          """{"type":"system_action","action":"home"}""",
          localizedReply("ஹோம் திரைக்குச் செல்கிறேன்.", "Heading back to your home screen.", tamil)
        )

      q == "go back" || q == "back" || q.contains("பின்னால்") || q.contains("பின் செல்ல") ->
        exec(
          """{"type":"system_action","action":"back"}""",
          localizedReply("ஒரு படி பின்னால் செல்கிறேன்.", "Going back one step.", tamil)
        )

      q == "recent apps" || q == "show recents" || q == "recents" || q.contains("ரீசன்ட்") ->
        exec(
          """{"type":"system_action","action":"recents"}""",
          localizedReply("சமீபத்திய ஆப்களைக் காட்டுகிறேன்.", "Showing your recent apps.", tamil)
        )

      q == "take screenshot" || q == "screenshot" || q.contains("ஸ்கிரீன்ஷாட்") ->
        exec(
          """{"type":"system_action","action":"screenshot"}""",
          localizedReply("ஸ்கிரீன்ஷாட் எடுக்கிறேன்.", "Got it, capturing your screen now.", tamil)
        )

      q == "lock phone" || q == "lock screen" || q == "turn off screen" ||
        q.contains("போன் லாக்") || q.contains("லாக் செய்") || q.contains("screen lock") ->
        exec(
          """{"type":"system_action","action":"lock_screen"}""",
          localizedReply("உங்கள் போனை லாக் செய்கிறேன்.", "Locking your phone.", tamil)
        )

      q == "open notifications" || q == "show notifications" || q.contains("நோட்டிபிகேஷன் காட்டு") ->
        exec(
          """{"type":"system_action","action":"notifications"}""",
          localizedReply("நோட்டிபிகேஷன் பட்டியைத் திறக்கிறேன்.", "Pulling down notifications.", tamil)
        )

      q == "quick settings" || q == "open quick settings" ->
        exec(
          """{"type":"system_action","action":"quick_settings"}""",
          localizedReply("குயிக் செட்டிங்ஸ் திறக்கிறேன்.", "Opening quick settings.", tamil)
        )

      q.contains("sos") || q.contains("flash blink") || q.contains("blink flash") ||
        q.contains("strobe") || q.contains("அவசர லைட்") ->
        exec(
          """{"type":"flashlight","state":"${if (q.contains("sos") || q.contains("அவசர")) "sos" else "blink"}"}""",
          if (tamil) "அவசர ஃபிளாஷ்லைட் சிக்னலை இயக்கிவிட்டேன்." else null
        )

      q.contains("flashlight on") || q.contains("torch on") || q == "turn on light" ||
        q == "flash on" || q.contains("torch podu") || q.contains("light podu") ||
        q.contains("டார்ச் ஆன்") || q.contains("டார்ச் போடு") || q.contains("லைட் ஆன்") ||
        q.contains("லைட் போடு") || q.contains("ஃபிளாஷ் ஆன்") ->
        exec(
          """{"type":"flashlight","state":"on"}""",
          if (tamil) "டார்ச் லைட் ஆன் செய்துவிட்டேன்." else null
        )

      q.contains("flashlight off") || q.contains("torch off") || q == "turn off light" ||
        q == "flash off" || q.contains("light off") || q.contains("டார்ச் ஆஃப்") ||
        q.contains("டார்ச் நிறுத்து") || q.contains("லைட் ஆஃப்") || q.contains("லைட் நிறுத்து") ||
        q.contains("ஃபிளாஷ் ஆஃப்") ->
        exec(
          """{"type":"flashlight","state":"off"}""",
          if (tamil) "டார்ச் லைட் ஆஃப் செய்துவிட்டேன்." else null
        )

      q == "toggle flashlight" || q == "flashlight" || q == "flash" || q == "டார்ச்" ->
        exec(
          """{"type":"flashlight","state":"toggle"}""",
          if (tamil) "டார்ச் லைட் நிலையை மாற்றிவிட்டேன்." else null
        )

      q == "volume up" || q == "increase volume" || q.contains("satham kootu") ||
        q.contains("volume ethu") || q.contains("சத்தம் கூட்டு") || q.contains("வால்யூம் கூட்டு") ->
        exec(
          """{"type":"volume","action":"up"}""",
          localizedReply(
            "ஒலி அளவை அதிகப்படுத்திவிட்டேன்.",
            pickCasual("Turning the volume up a notch.", "Bumping the volume up for you.", "Got it, making it louder."),
            tamil
          )
        )

      q == "volume down" || q == "decrease volume" || q.contains("satham korai") ||
        q.contains("சத்தம் குறை") || q.contains("வால்யூம் குறை") ->
        exec(
          """{"type":"volume","action":"down"}""",
          localizedReply(
            "ஒலி அளவை குறைத்துவிட்டேன்.",
            pickCasual("Dialing the volume down a bit.", "Lowering the sound for you.", "Bringing it down a notch."),
            tamil
          )
        )

      q == "mute" || q == "mute volume" || q.contains("மியூட்") || q.contains("சத்தம் நிறுத்து") ->
        exec(
          """{"type":"volume","action":"mute"}""",
          localizedReply(
            "போனை மியூட் செய்துவிட்டேன்.",
            pickCasual("All quiet — muted for you.", "Got it, sound's muted.", "Muted, boss."),
            tamil
          )
        )

      q == "unmute" || q == "unmute volume" || q.contains("சத்தம் ஆன்") ->
        exec(
          """{"type":"volume","action":"unmute"}""",
          localizedReply(
            "ஒலியை மீண்டும் இயக்கிவிட்டேன்.",
            pickCasual("Sound's back on.", "Unmuted for you.", "Audio's live again."),
            tamil
          )
        )

      q == "scroll down" || q.contains("கீழே செல்") ->
        exec("""{"type":"scroll","direction":"down"}""")

      q == "scroll up" || q.contains("மேலே செல்") ->
        exec("""{"type":"scroll","direction":"up"}""")

      q.contains("battery") || q == "device status" || q == "what time is it" || q == "time" ||
        q.contains("பேட்டரி") || q.contains("நேரம்") || q.contains("டைம்") -> {
        val st = JarvisDeviceActions.getDeviceStatus(context)
        val pct = st["batteryPercent"]
        val net = st["network"]
        val dt = st["dateTime"]
        actions.add("device_status")
        val reply = localizedReply(
          "உங்கள் பேட்டரி $pct சதவீதம் உள்ளது. நெட்வொர்க் $net. தற்போதைய நேரம் $dt.",
          "Battery is $pct%, network is $net, and the time is $dt.",
          tamil
        )
        BrainResult(raw, reply, actions)
      }

      q == "read notifications" || q == "check notifications" || q == "any notifications" ||
        q.contains("நோட்டிபிகேஷன் படி") ->
        exec("""{"type":"read_notifications"}""")

      q == "read news" || q == "news" || q == "latest news" || q == "headlines" ||
        q == "read the news" || q.contains("news padi") || q.contains("seithi") ||
        q.contains("செய்தி") || q.contains("நியூஸ்") -> {
        val cat = if (tamil || q.contains("tamil") || q.contains("தமிழ்")) "tamil" else cfg.newsCategory
        val out = JarvisActionExecutor.execute(context, JSONObject("""{"type":"read_news","category":"$cat","limit":4}"""))
        actions.add(out.name)
        val spoken = if (out.success && !out.observation.isNullOrBlank()) {
          val prefix = if (tamil || cat == "tamil") {
            "இதோ இன்றைய முக்கிய தமிழ் செய்திகள். "
          } else {
            "Sure thing! Here is your friendly $cat news briefing. "
          }
          prefix + out.observation.lines().take(4).joinToString(if (tamil) " அடுத்த செய்தி: " else " Next up: ")
        } else {
          out.message
        }
        BrainResult(raw, spoken, actions)
      }

      q.startsWith("open ") && q.length > 5 -> {
        val target = raw.trim().substring(5).trim()
        when (target.lowercase()) {
          "wifi", "wi-fi", "wifi settings" -> exec("""{"type":"open_settings","panel":"wifi"}""")
          "bluetooth", "bluetooth settings" -> exec("""{"type":"open_settings","panel":"bluetooth"}""")
          "battery settings" -> exec("""{"type":"open_settings","panel":"battery"}""")
          "storage settings", "storage" -> exec("""{"type":"open_settings","panel":"storage"}""")
          "display", "display settings", "brightness settings" -> exec("""{"type":"open_settings","panel":"display"}""")
          "sound", "sound settings" -> exec("""{"type":"open_settings","panel":"sound"}""")
          "dnd", "do not disturb", "dnd settings" -> exec("""{"type":"open_settings","panel":"dnd"}""")
          "notifications", "notification settings" -> exec("""{"type":"open_settings","panel":"notifications"}""")
          "accessibility settings" -> exec("""{"type":"open_settings","panel":"accessibility"}""")
          else -> exec("""{"type":"open_app","app":${JSONObject.quote(target)}}""")
        }
      }

      q == "change" || q == "next" || q == "skip" || q == "change it" || q == "skip it" ||
        q == "next one" || q == "change one" || q == "change please" || q == "next please" ||
        q.contains("change song") || q.contains("change the song") || q.contains("change track") ||
        q.contains("change music") || q.contains("change the music") || q.contains("next song") ||
        q.contains("next track") || q.contains("next music") || q.contains("skip song") ||
        q.contains("skip track") || q.contains("play next") || q.contains("another song") ||
        q == "song change" || q == "மாற்று" || q == "மாத்து" || q == "அடுத்தது" ||
        q.contains("அடுத்த பாட்டு") || q.contains("அடுத்த பாடல்") || q.contains("பாட்டு மாற்று") ||
        q.contains("பாட்டு மாத்து") || q.contains("பாட்டை மாற்று") || q.contains("பாட்டை மாத்து") ||
        q.contains("வேற பாட்டு") || q.contains("வேற பாடல்") || q.contains("புது பாட்டு") ||
        q.contains("paattu maathu") || q.contains("pattu maathu") || q.contains("song maathu") ||
        q.contains("music maathu") || q.contains("vera paattu") || q.contains("vera pattu") ||
        q.contains("adutha paattu") || q.contains("adutha pattu") || q.contains("next paattu") ||
        q.contains("next pattu") || q.contains("change paattu") || q.contains("change pattu") ||
        q == "maathu" || q == "aduthu" ->
        exec(
          """{"type":"media","action":"next"}""",
          if (tamil) "அடுத்த பாட்டுக்கு மாற்றுகிறேன்." else null
        )

      q == "previous" || q == "prev" || q.contains("previous song") || q.contains("prev song") ||
        q.contains("previous track") || q.contains("play previous") || q.contains("last song") ||
        q.contains("முந்தைய பாட்டு") || q.contains("முந்தைய பாடல்") || q.contains("பழைய பாட்டு") ||
        q.contains("பின்னால பாட்டு") || q.contains("munthaiya paattu") || q.contains("munthaiya pattu") ||
        q.contains("previous paattu") || q.contains("pazhaya paattu") ->
        exec(
          """{"type":"media","action":"previous"}""",
          if (tamil) "முந்தைய பாட்டுக்குச் செல்கிறேன்." else null
        )

      q == "pause" || q == "pause music" || q == "pause song" || q == "pause the music" ||
        q == "pause the song" || q.contains("pause pannu") || q.contains("பாஸ் பண்ணு") ||
        q.contains("பாட்டு பாஸ்") || q.contains("பாட்டை பாஸ்") ||
        q.contains("பாட்டு நிறுத்து") || q.contains("பாட்டை நிறுத்து") ->
        exec(
          """{"type":"media","action":"pause"}""",
          if (tamil) "பாட்டை தற்காலிகமாக நிறுத்திவிட்டேன்." else null
        )

      q == "stop music" || q == "stop song" || q.contains("stop playing") || q == "stop the music" ||
        q == "stop the song" || q.contains("music stop") || q.contains("song stop") ||
        q.contains("paattu niruthu") || q.contains("pattu niruthu") || q.contains("music niruthu") ||
        q.contains("பாடல் நிறுத்து") ->
        exec(
          """{"type":"media","action":"stop"}""",
          if (tamil) "பாட்டை நிறுத்திவிட்டேன்." else null
        )

      q in listOf(
        "play", "play music", "play song", "play the music", "play a song", "play some music",
        "resume music", "resume song", "resume playing", "music on", "start music",
        "பாட்டு போடு", "மியூசிக் போடு", "பாடல் போடு", "பாட்டு ஆன்",
        "paattu podu", "pattu podu", "music podu", "song podu"
      ) ->
        exec(
          """{"type":"media","action":"play"}""",
          if (tamil) "பாட்டைப் போடுகிறேன்." else null
        )

      q.endsWith(" பாட்டு போடு") || q.endsWith(" பாடல் போடு") || q.endsWith(" பாட்டு பிளே பண்ணு") ||
        q.endsWith(" பாடல் பிளே பண்ணு") || q.endsWith(" paattu podu") || q.endsWith(" pattu podu") ||
        q.endsWith(" song podu") || q.endsWith(" song play pannu") ||
        q.endsWith(" paattu play pannu") || q.endsWith(" pattu play pannu") -> {
        val term = cleanRaw.replace(
          Regex("(?i)(பாட்டு பிளே பண்ணு|பாடல் பிளே பண்ணு|பாட்டு போடு|பாடல் போடு|paattu play pannu|pattu play pannu|paattu podu|pattu podu|song play pannu|song podu)$"),
          ""
        ).trim()
        if (term.isNotEmpty()) {
          exec(
            """{"type":"media","action":"play_song","query":${JSONObject.quote(term)}}""",
            localizedReply("இதோ $term பாடலைப் போடுகிறேன்.", "Playing $term.", true)
          )
        } else {
          exec("""{"type":"media","action":"play"}""", localizedReply("பாட்டைப் போடுகிறேன்.", "Playing your music now.", true))
        }
      }

      q.contains("full brightness") || q.contains("max brightness") || q.contains("brightness max") ||
        q.contains("brightness full") || q.contains("முழு வெளிச்சம்") || q.contains("பிரைட்னஸ் ஃபுல்") ->
        exec("""{"type":"brightness","action":"max"}""", if (tamil) "திரை வெளிச்சத்தை முழுமையாக உயர்த்திவிட்டேன்." else null)

      q.contains("min brightness") || q.contains("low brightness") || q.contains("minimum brightness") ||
        q.contains("குறைந்த வெளிச்சம்") || q.contains("பிரைட்னஸ் கம்மி") ->
        exec("""{"type":"brightness","action":"min"}""", if (tamil) "திரை வெளிச்சத்தைக் குறைந்தபட்சமாக அமைத்துவிட்டேன்." else null)

      q.contains("brightness up") || q.contains("increase brightness") || q.contains("brighter") ||
        q.contains("பிரைட்னஸ் கூட்டு") || q.contains("வெளிச்சம் கூட்டு") || q.contains("வெளிச்சத்தை கூட்டு") ||
        q.contains("brightness ethu") ->
        exec("""{"type":"brightness","action":"up"}""", if (tamil) "திரை வெளிச்சத்தை அதிகரித்துவிட்டேன்." else null)

      q.contains("brightness down") || q.contains("decrease brightness") || q.contains("reduce brightness") ||
        q.contains("dim screen") || q.contains("dim the screen") || q.contains("பிரைட்னஸ் குறை") ||
        q.contains("வெளிச்சம் குறை") || q.contains("வெளிச்சத்தை குறை") || q.contains("brightness korai") ->
        exec("""{"type":"brightness","action":"down"}""", if (tamil) "திரை வெளிச்சத்தைக் குறைத்துவிட்டேன்." else null)

      (q.contains("brightness") || q.contains("வெளிச்சம்") || q.contains("பிரைட்னஸ்")) &&
        Regex("""\d{1,3}""").containsMatchIn(q) -> {
        val pct = Regex("""(\d{1,3})""").find(q)?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(5, 100) ?: 50
        exec("""{"type":"brightness","action":"set","percent":$pct}""", if (tamil) "திரை வெளிச்சத்தை $pct சதவீதமாக அமைத்துவிட்டேன்." else null)
      }

      q.contains("turn off dnd") || q.contains("disable dnd") || q.contains("dnd off") ||
        q.contains("turn off do not disturb") || q.contains("disable do not disturb") ||
        q.contains("do not disturb off") || q.contains("டிஎன்டி ஆஃப்") || q.contains("டூ நாட் டிஸ்டர்ப் ஆஃப்") ->
        exec("""{"type":"dnd","enabled":false}""", if (tamil) "டூ நாட் டிஸ்டர்ப் ஆஃப் செய்யப்பட்டது." else null)

      q.contains("turn on dnd") || q.contains("enable dnd") || q.contains("dnd on") || q == "dnd" ||
        q.contains("turn on do not disturb") || q.contains("enable do not disturb") ||
        q.contains("do not disturb on") || q == "do not disturb" ||
        q.contains("டிஎன்டி ஆன்") || q.contains("டூ நாட் டிஸ்டர்ப் ஆன்") ->
        exec("""{"type":"dnd","enabled":true}""", if (tamil) "டூ நாட் டிஸ்டர்ப் ஆன் செய்யப்பட்டது." else null)

      q.endsWith(" open pannu") || q.endsWith(" திற") || q.endsWith(" ஓபன் பண்ணு") -> {
        val target = raw.trim()
          .replace(Regex("(?i)(open pannu|ஓபன் பண்ணு|திற)$"), "")
          .trim()
        if (target.isNotEmpty()) {
          exec("""{"type":"open_app","app":${JSONObject.quote(target)}}""")
        } else null
      }

      q.endsWith(" call pannu") || q.endsWith(" கால் பண்ணு") || q.endsWith(" போன் பண்ணு") -> {
        val target = raw.trim()
          .replace(Regex("(?i)(call pannu|கால் பண்ணு|போன் பண்ணு|க்கு|ku)$"), "")
          .trim()
        if (target.isNotEmpty()) {
          exec("""{"type":"call","target":${JSONObject.quote(target)},"direct":true}""")
        } else null
      }

      q.startsWith("search for ") || q.startsWith("google ") -> {
        val term = if (q.startsWith("google ")) raw.trim().substring(7) else raw.trim().substring(11)
        exec("""{"type":"web_search","query":${JSONObject.quote(term.trim())}}""", "Searching Google for ${term.trim()}.")
      }

      q.startsWith("play on youtube ") || q.startsWith("youtube ") -> {
        val term = if (q.startsWith("youtube ")) cleanRaw.substring(8) else cleanRaw.substring(16)
        exec("""{"type":"play_youtube","query":${JSONObject.quote(term.trim())}}""")
      }

      q.startsWith("play on spotify ") || q.startsWith("spotify ") -> {
        val term = if (q.startsWith("spotify ")) cleanRaw.substring(8) else cleanRaw.substring(16)
        exec("""{"type":"media","action":"play_song","query":${JSONObject.quote(term.trim())},"platform":"spotify"}""")
      }

      q.startsWith("play on youtube music ") || q.startsWith("youtube music ") -> {
        val term = if (q.startsWith("youtube music ")) cleanRaw.substring(14) else cleanRaw.substring(22)
        exec("""{"type":"media","action":"play_song","query":${JSONObject.quote(term.trim())},"platform":"youtube_music"}""")
      }

      q.startsWith("play song ") && q.length > 10 -> {
        val term = cleanRaw.substring(10).trim()
        exec("""{"type":"media","action":"play_song","query":${JSONObject.quote(term)}}""")
      }

      q.startsWith("play the song ") && q.length > 14 -> {
        val term = cleanRaw.substring(14).trim()
        exec("""{"type":"media","action":"play_song","query":${JSONObject.quote(term)}}""")
      }

      q.startsWith("play ") && q.length > 5 -> {
        val rawTail = cleanRaw.substring(5).trim()
        val term = if (q.contains("youtube music")) {
          rawTail
        } else {
          rawTail.replace(Regex("(?i)\\s+(song|music|audio|track)$"), "").trim()
        }
        if (term.isNotEmpty()) {
          exec("""{"type":"media","action":"play_song","query":${JSONObject.quote(term)}}""")
        } else {
          exec("""{"type":"media","action":"play"}""")
        }
      }

      else -> null
    }
  }

  private fun buildCompactOfflineContext(context: Context): String {
    val st = JarvisDeviceActions.getDeviceStatus(context)
    return "Time ${st["dateTime"]}, Battery ${st["batteryPercent"]}%, Network ${st["network"]}"
  }

  private fun buildDeviceContext(context: Context): String {
    val st = JarvisDeviceActions.getDeviceStatus(context)
    val screen = JarvisAccessibilityService.instance?.getScreenSnapshot(40)?.get("summary")?.toString()
      ?: "Accessibility not active"
    val notifs = if (JarvisNotificationService.isEnabled()) {
      JarvisNotificationService.getReadableSummary(3)
    } else "Notification listener not active"

    return """
Time: ${st["dateTime"]}
Battery: ${st["batteryPercent"]}% (charging=${st["isCharging"]}), Network: ${st["network"]}
Active Screen:
$screen
Recent Notifications: $notifs
""".trimIndent()
  }

  private fun runAgentLoop(
    context: Context,
    cfg: JarvisConfig,
    initialUserPrompt: String,
    wavBytes: ByteArray?,
    attemptTimeoutMs: Long = 0
  ): BrainResult? {
    val executedLogs = mutableListOf<String>()
    var prompt = initialUserPrompt
    var audio = wavBytes
    var lastTranscript: String? = null

    for (step in 0 until 3) {
      val rawJson = callAiProvider(cfg, prompt, audio, attemptTimeoutMs) ?: return null
      audio = null

      val parsed = parseJsonObject(rawJson)
      if (parsed == null) {
        return BrainResult(lastTranscript, rawJson.take(500), executedLogs)
      }

      val transcript = parsed.optString("transcript").ifBlank { null }
      if (transcript != null && lastTranscript == null) {
        lastTranscript = transcript
      }

      val rawReply = parsed.optString("reply").trim()
      val actionsArr = parsed.optJSONArray("actions") ?: JSONArray()
      if (step == 0 && wavBytes != null && transcript == null && rawReply.isEmpty() && actionsArr.length() == 0) {
        return null
      }
      val reply = rawReply.ifBlank { "All done!" }

      if (actionsArr.length() == 0) {
        return BrainResult(lastTranscript, reply, executedLogs)
      }

      val observations = mutableListOf<String>()
      var needsFollowUp = false

      var mediaFailureReply: String? = null
      for (i in 0 until actionsArr.length()) {
        val actObj = actionsArr.optJSONObject(i) ?: continue
        val outcome = JarvisActionExecutor.execute(context, actObj)
        executedLogs.add("${outcome.name}: ${if (outcome.success) "OK" else outcome.message}")
        if (!outcome.success && (outcome.name.startsWith("media") || outcome.name.startsWith("play_youtube"))) {
          mediaFailureReply = outcome.message
        }
        if (!outcome.observation.isNullOrBlank()) {
          observations.add("${outcome.name}:\n${outcome.observation}")
          needsFollowUp = true
        }
      }

      if (!needsFollowUp || step == 2) {
        return BrainResult(lastTranscript, mediaFailureReply ?: reply, executedLogs)
      }

      prompt = "Original prompt:\n$initialUserPrompt\n\nObservation from tools:\n${observations.joinToString("\n\n")}\n\nProvide a warm, friendly humanoid JSON reply and any final actions."
    }
    return null
  }

  private fun callAiProvider(
    cfg: JarvisConfig,
    prompt: String,
    wavBytes: ByteArray?,
    attemptTimeoutMs: Long = 0
  ): String? {
    val sysPrompt = systemInstructionsFor(cfg)
    return when {
      (cfg.aiProvider == "gemini" || cfg.aiProvider == "hybrid") && cfg.geminiApiKey.isNotBlank() ->
        callGemini(cfg.geminiApiKey, cfg.geminiModel, sysPrompt, prompt, wavBytes, attemptTimeoutMs)
      cfg.aiProvider == "groq" && cfg.groqApiKey.isNotBlank() ->
        callGroqChat(cfg.groqApiKey, cfg.groqModel, sysPrompt, prompt, attemptTimeoutMs)
      cfg.geminiApiKey.isNotBlank() ->
        callGemini(cfg.geminiApiKey, cfg.geminiModel, sysPrompt, prompt, wavBytes, attemptTimeoutMs)
      cfg.groqApiKey.isNotBlank() ->
        callGroqChat(cfg.groqApiKey, cfg.groqModel, sysPrompt, prompt, attemptTimeoutMs)
      else -> null
    }
  }

  @Volatile
  private var discoveredGeminiFlashModel: String? = null

  private fun discoverGeminiFlashModel(apiKey: String, attemptTimeoutMs: Long = 0): String? {
    discoveredGeminiFlashModel?.let { return it }
    return try {
      val url = URL("https://generativelanguage.googleapis.com/v1beta/models?key=$apiKey")
      val conn = (url.openConnection() as HttpURLConnection).apply {
        requestMethod = "GET"
        connectTimeout = if (attemptTimeoutMs > 0) (attemptTimeoutMs / 2).coerceIn(250L, 6000L).toInt() else 6000
        readTimeout = if (attemptTimeoutMs > 0) attemptTimeoutMs.coerceAtLeast(250L).toInt() else 8000
      }
      if (conn.responseCode !in 200..299) {
        conn.disconnect()
        return null
      }
      val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
      conn.disconnect()

      val models = JSONObject(body).optJSONArray("models") ?: return null
      val candidates = mutableListOf<String>()
      for (i in 0 until models.length()) {
        val mObj = models.optJSONObject(i) ?: continue
        val name = mObj.optString("name").removePrefix("models/").trim()
        val methods = mObj.optJSONArray("supportedGenerationMethods")?.toString() ?: ""
        if (name.contains("flash", ignoreCase = true) &&
          !name.contains("tts", ignoreCase = true) &&
          !name.contains("image", ignoreCase = true) &&
          methods.contains("generateContent")
        ) {
          candidates.add(name)
        }
      }
      val chosen = candidates.sortedDescending().firstOrNull()
      if (chosen != null) {
        discoveredGeminiFlashModel = chosen
        Log.i(TAG, "Discovered active Gemini model: $chosen")
      }
      chosen
    } catch (_: Throwable) {
      null
    }
  }

  private fun callGemini(
    apiKey: String,
    model: String,
    systemInstruction: String,
    prompt: String,
    wavBytes: ByteArray?,
    attemptTimeoutMs: Long = 0
  ): String? {
    val baseModels = buildList {
      discoveredGeminiFlashModel?.let { add(it) }
      val normalized = model.removePrefix("models/").trim()
      if (normalized.isNotBlank() && normalized !in setOf("gemini-2.5-flash", "gemini-2.0-flash")) {
        add(normalized)
      }
      add("gemini-3.8-flash")
      add("gemini-3.5-flash")
      add("gemini-3.0-flash")
      if (normalized.isNotBlank()) add(normalized)
    }.distinct()

    val tried = HashSet<String>()
    val queue = ArrayDeque(baseModels)
    var triedDiscovery = false

    while (queue.isNotEmpty()) {
      val m = queue.removeFirst()
      if (!tried.add(m)) continue
      try {
        val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$m:generateContent?key=$apiKey")
        val parts = JSONArray().apply {
          put(JSONObject().put("text", prompt))
          if (wavBytes != null && wavBytes.isNotEmpty()) {
            put(
              JSONObject().put(
                "inline_data",
                JSONObject()
                  .put("mime_type", "audio/wav")
                  .put("data", Base64.encodeToString(wavBytes, Base64.NO_WRAP))
              )
            )
          }
        }

        val body = JSONObject()
          .put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemInstruction))))
          .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
          .put(
            "generationConfig",
            JSONObject()
              .put("temperature", 0.45)
              .put("responseMimeType", "application/json")
          )

        val conn = (url.openConnection() as HttpURLConnection).apply {
          requestMethod = "POST"
          connectTimeout = if (attemptTimeoutMs > 0) (attemptTimeoutMs / 2).coerceIn(250L, 4000L).toInt() else 8000
          readTimeout = if (attemptTimeoutMs > 0) attemptTimeoutMs.coerceAtLeast(250L).toInt() else 15000
          doOutput = true
          setRequestProperty("Content-Type", "application/json")
        }
        conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val respText = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
        conn.disconnect()

        if (code in 200..299) {
          val root = JSONObject(respText)
          val partsArr = root.optJSONArray("candidates")
            ?.optJSONObject(0)
            ?.optJSONObject("content")
            ?.optJSONArray("parts")
          if (partsArr != null) {
            val sb = StringBuilder()
            for (i in 0 until partsArr.length()) {
              val partObj = partsArr.optJSONObject(i) ?: continue
              if (partObj.optBoolean("thought", false)) continue
              val t = partObj.optString("text")
              if (t.isNotBlank()) sb.append(t)
            }
            val joined = sb.toString().trim()
            if (joined.isNotEmpty()) return joined
          }
        } else {
          Log.w(TAG, "Gemini ($m) returned HTTP $code: ${respText.take(200)}")
          if (code == 404 && !triedDiscovery) {
            triedDiscovery = true
            discoverGeminiFlashModel(apiKey, attemptTimeoutMs)?.let { fresh ->
              if (fresh !in tried) queue.addFirst(fresh)
            }
          }
        }
      } catch (e: Throwable) {
        Log.w(TAG, "Gemini ($m) call failed: ${e.message}")
      }
    }
    return null
  }

  private fun callGroqChat(
    apiKey: String,
    model: String,
    systemInstruction: String,
    prompt: String,
    attemptTimeoutMs: Long = 0
  ): String? {
    val modelsToTry = listOf(model, "llama-3.3-70b-versatile", "llama-3.1-8b-instant").distinct()
    for (m in modelsToTry) {
      try {
        val url = URL("https://api.groq.com/openai/v1/chat/completions")
        val body = JSONObject()
          .put("model", m)
          .put("temperature", 0.4)
          .put("max_tokens", 220)
          .put("response_format", JSONObject().put("type", "json_object"))
          .put(
            "messages",
            JSONArray()
              .put(JSONObject().put("role", "system").put("content", systemInstruction))
              .put(JSONObject().put("role", "user").put("content", prompt))
          )

        val conn = (url.openConnection() as HttpURLConnection).apply {
          requestMethod = "POST"
          connectTimeout = if (attemptTimeoutMs > 0) (attemptTimeoutMs / 2).coerceIn(250L, 4000L).toInt() else 8000
          readTimeout = if (attemptTimeoutMs > 0) attemptTimeoutMs.coerceAtLeast(250L).toInt() else 14000
          doOutput = true
          setRequestProperty("Content-Type", "application/json")
          setRequestProperty("Authorization", "Bearer $apiKey")
        }
        conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val respText = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
        conn.disconnect()

        if (code in 200..299) {
          val root = JSONObject(respText)
          val text = root.optJSONArray("choices")
            ?.optJSONObject(0)
            ?.optJSONObject("message")
            ?.optString("content")
          if (!text.isNullOrBlank()) return text
        }
      } catch (_: Throwable) {
      }
    }
    return null
  }

  private fun transcribeGroqWhisper(
    apiKey: String,
    wavBytes: ByteArray,
    languageMode: String = "auto",
    attemptTimeoutMs: Long = 0
  ): String? {
    return try {
      val boundary = "----JarvisAudioBoundary${System.currentTimeMillis()}"
      val url = URL("https://api.groq.com/openai/v1/audio/transcriptions")
      val conn = (url.openConnection() as HttpURLConnection).apply {
        requestMethod = "POST"
        connectTimeout = if (attemptTimeoutMs > 0) (attemptTimeoutMs / 2).coerceIn(250L, 8000L).toInt() else 12000
        readTimeout = if (attemptTimeoutMs > 0) attemptTimeoutMs.coerceAtLeast(250L).toInt() else 20000
        doOutput = true
        setRequestProperty("Authorization", "Bearer $apiKey")
        setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
      }

      DataOutputStream(conn.outputStream).use { out ->
        out.writeBytes("--$boundary\r\n")
        out.writeBytes("Content-Disposition: form-data; name=\"model\"\r\n\r\n")
        out.writeBytes("whisper-large-v3-turbo\r\n")

        if (languageMode == "ta" || languageMode == "en") {
          out.writeBytes("--$boundary\r\n")
          out.writeBytes("Content-Disposition: form-data; name=\"language\"\r\n\r\n")
          out.writeBytes("$languageMode\r\n")
        }

        out.writeBytes("--$boundary\r\n")
        out.writeBytes("Content-Disposition: form-data; name=\"response_format\"\r\n\r\n")
        out.writeBytes("json\r\n")

        out.writeBytes("--$boundary\r\n")
        out.writeBytes("Content-Disposition: form-data; name=\"file\"; filename=\"command.wav\"\r\n")
        out.writeBytes("Content-Type: audio/wav\r\n\r\n")
        out.write(wavBytes)
        out.writeBytes("\r\n--$boundary--\r\n")
        out.flush()
      }

      val code = conn.responseCode
      val stream = if (code in 200..299) conn.inputStream else conn.errorStream
      val respText = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
      conn.disconnect()

      if (code in 200..299) {
        JSONObject(respText).optString("text").trim().ifBlank { null }
      } else null
    } catch (_: Throwable) {
      null
    }
  }

  private fun parseJsonObject(raw: String): JSONObject? {
    val trimmed = raw.trim()
      .removePrefix("```json")
      .removePrefix("```")
      .removeSuffix("```")
      .trim()
    return try {
      JSONObject(trimmed)
    } catch (_: Throwable) {
      val start = trimmed.indexOf('{')
      val end = trimmed.lastIndexOf('}')
      if (start >= 0 && end > start) {
        try {
          JSONObject(trimmed.substring(start, end + 1))
        } catch (_: Throwable) {
          null
        }
      } else null
    }
  }

  private fun fallbackHelpReply(clean: String, cfg: JarvisConfig): BrainResult {
    val hasKey = cfg.geminiApiKey.isNotBlank() || cfg.groqApiKey.isNotBlank()
    if (hasKey) return networkIssueReply(cfg)
    return BrainResult(
      clean,
      "I heard \"$clean\", boss, and my offline brain didn't have a solid answer for that one. Pop a free Gemini key into AI Setup if you'd like me to analyze anything online, or I can run phone controls, diagnostics, and news right away.",
      emptyList()
    )
  }

  fun pcmToWav(pcm: ShortArray, sampleRate: Int = 16000): ByteArray {
    val dataSize = pcm.size * 2
    val out = ByteArrayOutputStream(44 + dataSize)
    val dos = DataOutputStream(out)
    fun writeIntLE(v: Int) {
      dos.write(v and 0xff)
      dos.write((v shr 8) and 0xff)
      dos.write((v shr 16) and 0xff)
      dos.write((v shr 24) and 0xff)
    }
    fun writeShortLE(v: Int) {
      dos.write(v and 0xff)
      dos.write((v shr 8) and 0xff)
    }
    dos.writeBytes("RIFF")
    writeIntLE(36 + dataSize)
    dos.writeBytes("WAVE")
    dos.writeBytes("fmt ")
    writeIntLE(16)
    writeShortLE(1)
    writeShortLE(1)
    writeIntLE(sampleRate)
    writeIntLE(sampleRate * 2)
    writeShortLE(2)
    writeShortLE(16)
    dos.writeBytes("data")
    writeIntLE(dataSize)
    for (s in pcm) {
      writeShortLE(s.toInt())
    }
    dos.flush()
    return out.toByteArray()
  }
}
