package expo.modules.jarviscore

import android.content.Context
import android.util.Base64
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
  private val SYSTEM_INSTRUCTIONS = """
You are JARVIS, a warm, witty, friendly humanoid AI mobile companion inside the user's Android phone.
Speak naturally like an intelligent human co-pilot: upbeat, conversational, reassuring, and concise (usually 1-3 crisp sentences, or a smooth friendly briefing when summarizing news or diagnostics). Avoid robotic markdown bullets in spoken replies.

Always respond with valid JSON matching this schema:
{
  "transcript": "what the user said (or empty string if text input)",
  "reply": "friendly natural spoken response",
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
- {"type":"call","target":"Mom or +123456","direct":true}
- {"type":"send_message","recipient":"name or number","text":"message","app":"whatsapp|sms"}
- {"type":"set_alarm","hour":7,"minute":30,"label":"Wake up"}
- {"type":"set_timer","seconds":120,"label":"Tea"}
- {"type":"open_settings","panel":"wifi|bluetooth|display|sound|battery|storage|accessibility|notifications|assistant|location|airplane"}
- {"type":"web_search","query":"..."}
- {"type":"web_fact","query":"..."}
- {"type":"play_youtube","query":"..."}
- {"type":"open_url","url":"https://..."}
- {"type":"speed_test"}
- {"type":"diagnose_phone"}
- {"type":"auto_fix"}
- {"type":"read_news","category":"general|tech|world|business|science|india","limit":5}
- {"type":"read_notifications"}
- {"type":"reply_notification","target":"sender or app","text":"reply text"}
- {"type":"read_screen"}
- {"type":"device_status"}

If you need live screen nodes, news, speed test, diagnostics, or web facts before giving your final reply, put that inspection action in "actions" first and the runtime will give you the result in the next step. Only run actions the user asked for.
""".trimIndent()

  private val OFFLINE_LLM_SYSTEM = """
You are JARVIS, a friendly, smart mobile assistant running locally offline on an Android phone.
Reply concisely in 1-2 natural friendly sentences.
If the user asks to perform a phone action, respond ONLY with JSON: {"reply":"...","actions":[{"type":"..."}]}.
Otherwise reply in plain friendly text or JSON {"reply":"...","actions":[]}.
""".trimIndent()

  fun processText(context: Context, userText: String, source: String = "text"): BrainResult {
    val clean = userText.trim()
    if (clean.isEmpty()) {
      return BrainResult(null, "I didn't catch that. Go ahead whenever you're ready.", emptyList())
    }

    val offlineFast = tryOfflineCommand(context, clean)
    if (offlineFast != null) return offlineFast

    val cfg = JarvisPrefs.getConfig(context)
    val contextInfo = buildDeviceContext(context)
    val prompt = "Device context:\n$contextInfo\n\nUser request: $clean"

    // 1. Try cloud AI when configured and permitted by aiProvider
    val cloudResult = when (cfg.aiProvider) {
      "gemini" -> if (cfg.geminiApiKey.isNotBlank()) runAgentLoop(context, cfg, prompt, null) else null
      "groq" -> if (cfg.groqApiKey.isNotBlank()) runAgentLoop(context, cfg, prompt, null) else null
      "hybrid" -> {
        if (cfg.geminiApiKey.isNotBlank() || cfg.groqApiKey.isNotBlank()) {
          runAgentLoop(context, cfg, prompt, null)
        } else null
      }
      else -> null // "offline"
    }
    if (cloudResult != null) return cloudResult

    // 2. Fallback or explicit offline mode: RAM-aware on-device Qwen2.5 GGUF LLM (0.5B / 1.5B)
    val offlineLlmReply = runOfflineLlm(context, clean, contextInfo)
    if (offlineLlmReply != null) return offlineLlmReply

    // 3. Final live web answer fallback if online & no LLM ready yet
    val webAns = JarvisDeviceActions.fetchWebSummary(clean)
    if (webAns != null) {
      return BrainResult(clean, webAns, listOf("web_fact"))
    }

    return fallbackHelpReply(clean, cfg)
  }

  fun processVoiceWav(context: Context, wavBytes: ByteArray): BrainResult? {
    val cfg = JarvisPrefs.getConfig(context)
    val contextInfo = buildDeviceContext(context)

    if ((cfg.aiProvider == "gemini" || cfg.aiProvider == "hybrid") && cfg.geminiApiKey.isNotBlank()) {
      val res = runAgentLoop(
        context,
        cfg,
        initialUserPrompt = "Device context:\n$contextInfo\n\nListen to the user's audio command, transcribe it, and reply with JSON.",
        wavBytes = wavBytes
      )
      if (res != null) return res
    }

    if (cfg.groqApiKey.isNotBlank() && (cfg.aiProvider == "groq" || cfg.aiProvider == "hybrid")) {
      val transcript = transcribeGroqWhisper(cfg.groqApiKey, wavBytes)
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

  private fun runOfflineLlm(context: Context, userQuery: String, deviceContext: String): BrainResult? {
    val fullPrompt = "Phone context:\n${deviceContext.take(450)}\n\nUser: $userQuery"
    val raw = JarvisOfflineLlmBridge.queryOfflineLlm(context, fullPrompt, OFFLINE_LLM_SYSTEM) ?: return null
    val parsed = parseJsonObject(raw)
    if (parsed == null) {
      val cleaned = raw.trim().take(420)
      return if (cleaned.isNotEmpty()) BrainResult(userQuery, cleaned, listOf("offline_llm")) else null
    }
    val reply = parsed.optString("reply").ifBlank { "All set." }
    val actionsArr = parsed.optJSONArray("actions") ?: JSONArray()
    val executed = mutableListOf("offline_llm")
    for (i in 0 until actionsArr.length()) {
      val act = actionsArr.optJSONObject(i) ?: continue
      val out = JarvisActionExecutor.execute(context, act)
      executed.add("${out.name}: ${if (out.success) "OK" else out.message}")
    }
    return BrainResult(userQuery, reply, executed)
  }

  /**
   * Zero-latency offline parser for common A-to-Z phone controls, diagnostics, speed test, and news.
   */
  fun tryOfflineCommand(context: Context, raw: String): BrainResult? {
    val q = raw.trim().lowercase()
    val actions = mutableListOf<String>()

    fun exec(jsonStr: String, spokenOverride: String? = null): BrainResult {
      val out = JarvisActionExecutor.execute(context, JSONObject(jsonStr))
      actions.add("${out.name}: ${if (out.success) "OK" else "FAIL"}")
      val msg = spokenOverride ?: out.message
      return BrainResult(raw, msg, actions)
    }

    return when {
      q.contains("speed test") || q.contains("internet speed") || q.contains("network speed") || q.contains("wifi speed") ->
        exec("""{"type":"speed_test"}""")

      q.contains("fix my phone") || q.contains("auto fix") || q.contains("auto resolve") ||
        q.contains("resolve issue") || q.contains("fix problem") || q.contains("clean cache") ->
        exec("""{"type":"auto_fix"}""")

      q.contains("diagnose") || q.contains("phone problem") || q.contains("where is the problem") ||
        q.contains("where is problem") || q.contains("check health") || q.contains("system check") ||
        q.contains("mobile issue") ->
        exec("""{"type":"diagnose_phone"}""")

      q == "go home" || q == "home" || q == "home screen" ->
        exec("""{"type":"system_action","action":"home"}""", "Heading back to your home screen.")

      q == "go back" || q == "back" ->
        exec("""{"type":"system_action","action":"back"}""", "Going back one step.")

      q == "recent apps" || q == "show recents" || q == "recents" ->
        exec("""{"type":"system_action","action":"recents"}""", "Showing your recent apps.")

      q == "take screenshot" || q == "screenshot" ->
        exec("""{"type":"system_action","action":"screenshot"}""", "Got it, capturing your screen now.")

      q == "lock phone" || q == "lock screen" || q == "turn off screen" ->
        exec("""{"type":"system_action","action":"lock_screen"}""", "Locking your phone.")

      q == "open notifications" || q == "show notifications" ->
        exec("""{"type":"system_action","action":"notifications"}""", "Pulling down notifications.")

      q == "quick settings" || q == "open quick settings" ->
        exec("""{"type":"system_action","action":"quick_settings"}""", "Opening quick settings.")

      q.contains("sos") || q.contains("flash blink") || q.contains("blink flash") || q.contains("strobe") ->
        exec("""{"type":"flashlight","state":"${if (q.contains("sos")) "sos" else "blink"}"}""")

      q.contains("flashlight on") || q.contains("torch on") || q == "turn on light" || q == "flash on" ->
        exec("""{"type":"flashlight","state":"on"}""")

      q.contains("flashlight off") || q.contains("torch off") || q == "turn off light" || q == "flash off" ->
        exec("""{"type":"flashlight","state":"off"}""")

      q == "toggle flashlight" || q == "flashlight" || q == "flash" ->
        exec("""{"type":"flashlight","state":"toggle"}""")

      q == "volume up" || q == "increase volume" ->
        exec("""{"type":"volume","action":"up"}""")

      q == "volume down" || q == "decrease volume" ->
        exec("""{"type":"volume","action":"down"}""")

      q == "mute" || q == "mute volume" ->
        exec("""{"type":"volume","action":"mute"}""")

      q == "unmute" || q == "unmute volume" ->
        exec("""{"type":"volume","action":"unmute"}""")

      q == "scroll down" ->
        exec("""{"type":"scroll","direction":"down"}""")

      q == "scroll up" ->
        exec("""{"type":"scroll","direction":"up"}""")

      q.contains("battery") || q == "device status" || q == "what time is it" || q == "time" ->
        exec("""{"type":"device_status"}""")

      q == "read notifications" || q == "check notifications" || q == "any notifications" ->
        exec("""{"type":"read_notifications"}""")

      q == "read news" || q == "news" || q == "latest news" || q == "headlines" || q == "read the news" -> {
        val cat = JarvisPrefs.getConfig(context).newsCategory
        val out = JarvisActionExecutor.execute(context, JSONObject("""{"type":"read_news","category":"$cat","limit":4}"""))
        actions.add(out.name)
        val spoken = if (out.success && !out.observation.isNullOrBlank()) {
          "Sure thing! Here is your friendly $cat news briefing. " +
            out.observation.lines().take(4).joinToString(" Next up: ")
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
          "accessibility settings" -> exec("""{"type":"open_settings","panel":"accessibility"}""")
          else -> exec("""{"type":"open_app","app":${JSONObject.quote(target)}}""")
        }
      }

      q.startsWith("search for ") || q.startsWith("google ") -> {
        val term = if (q.startsWith("google ")) raw.trim().substring(7) else raw.trim().substring(11)
        exec("""{"type":"web_search","query":${JSONObject.quote(term.trim())}}""", "Searching Google for ${term.trim()}.")
      }

      q.startsWith("play on youtube ") || q.startsWith("youtube ") -> {
        val term = if (q.startsWith("youtube ")) raw.trim().substring(8) else raw.trim().substring(16)
        exec("""{"type":"play_youtube","query":${JSONObject.quote(term.trim())}}""", "Opening YouTube for ${term.trim()}.")
      }

      else -> null
    }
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
    wavBytes: ByteArray?
  ): BrainResult? {
    val executedLogs = mutableListOf<String>()
    var prompt = initialUserPrompt
    var audio = wavBytes
    var lastTranscript: String? = null

    for (step in 0 until 3) {
      val rawJson = callAiProvider(cfg, prompt, audio) ?: return null
      audio = null

      val parsed = parseJsonObject(rawJson)
      if (parsed == null) {
        return BrainResult(lastTranscript, rawJson.take(500), executedLogs)
      }

      val transcript = parsed.optString("transcript").ifBlank { null }
      if (transcript != null && lastTranscript == null) {
        lastTranscript = transcript
      }

      val reply = parsed.optString("reply").ifBlank { "All done!" }
      val actionsArr = parsed.optJSONArray("actions") ?: JSONArray()

      if (actionsArr.length() == 0) {
        return BrainResult(lastTranscript, reply, executedLogs)
      }

      val observations = mutableListOf<String>()
      var needsFollowUp = false

      for (i in 0 until actionsArr.length()) {
        val actObj = actionsArr.optJSONObject(i) ?: continue
        val outcome = JarvisActionExecutor.execute(context, actObj)
        executedLogs.add("${outcome.name}: ${if (outcome.success) "OK" else outcome.message}")
        if (!outcome.observation.isNullOrBlank()) {
          observations.add("${outcome.name}:\n${outcome.observation}")
          needsFollowUp = true
        }
      }

      if (!needsFollowUp || step == 2) {
        return BrainResult(lastTranscript, reply, executedLogs)
      }

      prompt = "Original prompt:\n$initialUserPrompt\n\nObservation from tools:\n${observations.joinToString("\n\n")}\n\nProvide a warm, friendly humanoid JSON reply and any final actions."
    }
    return null
  }

  private fun callAiProvider(cfg: JarvisConfig, prompt: String, wavBytes: ByteArray?): String? {
    return when {
      (cfg.aiProvider == "gemini" || cfg.aiProvider == "hybrid") && cfg.geminiApiKey.isNotBlank() ->
        callGemini(cfg.geminiApiKey, cfg.geminiModel, prompt, wavBytes)
      cfg.aiProvider == "groq" && cfg.groqApiKey.isNotBlank() ->
        callGroqChat(cfg.groqApiKey, cfg.groqModel, prompt)
      cfg.geminiApiKey.isNotBlank() ->
        callGemini(cfg.geminiApiKey, cfg.geminiModel, prompt, wavBytes)
      cfg.groqApiKey.isNotBlank() ->
        callGroqChat(cfg.groqApiKey, cfg.groqModel, prompt)
      else -> null
    }
  }

  private fun callGemini(apiKey: String, model: String, prompt: String, wavBytes: ByteArray?): String? {
    val modelsToTry = listOf(model, "gemini-2.5-flash", "gemini-2.0-flash").distinct()
    for (m in modelsToTry) {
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
          .put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", SYSTEM_INSTRUCTIONS))))
          .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
          .put(
            "generationConfig",
            JSONObject()
              .put("temperature", 0.45)
              .put("responseMimeType", "application/json")
          )

        val conn = (url.openConnection() as HttpURLConnection).apply {
          requestMethod = "POST"
          connectTimeout = 12000
          readTimeout = 20000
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
          val text = root.optJSONArray("candidates")
            ?.optJSONObject(0)
            ?.optJSONObject("content")
            ?.optJSONArray("parts")
            ?.optJSONObject(0)
            ?.optString("text")
          if (!text.isNullOrBlank()) return text
        }
      } catch (_: Throwable) {
      }
    }
    return null
  }

  private fun callGroqChat(apiKey: String, model: String, prompt: String): String? {
    val modelsToTry = listOf(model, "llama-3.3-70b-versatile", "llama-3.1-8b-instant").distinct()
    for (m in modelsToTry) {
      try {
        val url = URL("https://api.groq.com/openai/v1/chat/completions")
        val body = JSONObject()
          .put("model", m)
          .put("temperature", 0.45)
          .put("response_format", JSONObject().put("type", "json_object"))
          .put(
            "messages",
            JSONArray()
              .put(JSONObject().put("role", "system").put("content", SYSTEM_INSTRUCTIONS))
              .put(JSONObject().put("role", "user").put("content", prompt))
          )

        val conn = (url.openConnection() as HttpURLConnection).apply {
          requestMethod = "POST"
          connectTimeout = 12000
          readTimeout = 20000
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

  private fun transcribeGroqWhisper(apiKey: String, wavBytes: ByteArray): String? {
    return try {
      val boundary = "----JarvisAudioBoundary${System.currentTimeMillis()}"
      val url = URL("https://api.groq.com/openai/v1/audio/transcriptions")
      val conn = (url.openConnection() as HttpURLConnection).apply {
        requestMethod = "POST"
        connectTimeout = 12000
        readTimeout = 20000
        doOutput = true
        setRequestProperty("Authorization", "Bearer $apiKey")
        setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
      }

      DataOutputStream(conn.outputStream).use { out ->
        out.writeBytes("--$boundary\r\n")
        out.writeBytes("Content-Disposition: form-data; name=\"model\"\r\n\r\n")
        out.writeBytes("whisper-large-v3-turbo\r\n")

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
    val msg = if (!hasKey) {
      "I heard \"$clean\". Right now the offline AI core is still preparing or unavailable, and no Gemini key is added yet. I can run phone controls, diagnostics, speed tests, and news right away."
    } else {
      "I heard \"$clean\", but both the cloud service and offline core couldn't respond right now. Let's run a phone diagnostic if your network looks stuck."
    }
    return BrainResult(clean, msg, emptyList())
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
