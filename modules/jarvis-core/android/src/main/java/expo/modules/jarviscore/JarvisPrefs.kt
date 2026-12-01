package expo.modules.jarviscore

import android.annotation.SuppressLint
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class JarvisConfig(
  val alwaysAwake: Boolean,
  val autoStartOnBoot: Boolean,
  val aiProvider: String, // "hybrid" | "gemini" | "groq" | "offline"
  val geminiApiKey: String,
  val groqApiKey: String,
  val geminiModel: String,
  val groqModel: String,
  val wakeSensitivity: Float,
  val speakResponses: Boolean,
  val speechRate: Float,
  val speechPitch: Float,
  val voiceName: String,
  val newsCategory: String,
  val overlayEnabled: Boolean,
  val keepCpuAwake: Boolean,
  val offlineModelTier: String, // "auto" | "0.5b" | "1.5b"
  val voiceBiometricsEnabled: Boolean,
  val voiceMatchThreshold: Float,
  val languageMode: String, // "auto" (Both EN+TA) | "en" | "ta"
  val farFieldCapture: Boolean,
  val audioCaptureFlow: String, // "legacy" | "oboe_aec3" | "oboe_system_aec3"
  val voiceDenoiser: String, // "gtcrn" | "rnnoise"
  val micSourceMode: String, // "auto" | "voice_recognition" | "mic" | "voice_communication" | "unprocessed"
  val sttEngine: String, // "auto" | "moonshine" | "dolphin" | "whisper"
  val bluetoothMicEnabled: Boolean
)

object JarvisPrefs {
  private const val PREF_NAME = "jarvis_core_prefs"
  private const val MAX_LOGS = 60

  private fun prefs(context: Context) =
    context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

  fun getConfig(context: Context): JarvisConfig {
    val p = prefs(context)
    return JarvisConfig(
      alwaysAwake = p.getBoolean("alwaysAwake", false),
      autoStartOnBoot = p.getBoolean("autoStartOnBoot", true),
      aiProvider = p.getString("aiProvider", "hybrid") ?: "hybrid",
      geminiApiKey = p.getString("geminiApiKey", "") ?: "",
      groqApiKey = p.getString("groqApiKey", "") ?: "",
      geminiModel = (p.getString("geminiModel", "gemini-3.8-flash") ?: "gemini-3.8-flash").let {
        if (it == "gemini-2.5-flash" || it == "gemini-2.0-flash") "gemini-3.8-flash" else it
      },
      groqModel = p.getString("groqModel", "llama-3.3-70b-versatile") ?: "llama-3.3-70b-versatile",
      wakeSensitivity = p.getFloat("wakeSensitivity", 0.25f),
      speakResponses = p.getBoolean("speakResponses", true),
      speechRate = p.getFloat("speechRate", 1.0f),
      speechPitch = p.getFloat("speechPitch", 0.98f),
      voiceName = p.getString("voiceName", "") ?: "",
      newsCategory = p.getString("newsCategory", "general") ?: "general",
      overlayEnabled = p.getBoolean("overlayEnabled", true),
      keepCpuAwake = p.getBoolean("keepCpuAwake", true),
      offlineModelTier = p.getString("offlineModelTier", "auto") ?: "auto",
      voiceBiometricsEnabled = p.getBoolean("voiceBiometricsEnabled", false),
      voiceMatchThreshold = p.getFloat("voiceMatchThreshold", 0.52f),
      languageMode = p.getString("languageMode", "auto") ?: "auto",
      farFieldCapture = p.getBoolean("farFieldCapture", true),
      audioCaptureFlow = p.getString("audioCaptureFlow", "legacy")
        ?.takeIf { it in setOf("legacy", "oboe_aec3", "oboe_system_aec3") } ?: "legacy",
      voiceDenoiser = p.getString("voiceDenoiser", "gtcrn")
        ?.takeIf { it == "gtcrn" || it == "rnnoise" } ?: "gtcrn",
      micSourceMode = p.getString("micSourceMode", "auto") ?: "auto",
      sttEngine = p.getString("sttEngine", "auto")
        ?.takeIf { it in setOf("auto", "moonshine", "dolphin", "whisper") } ?: "auto",
      bluetoothMicEnabled = p.getBoolean("bluetoothMicEnabled", false)
    )
  }

  fun updateFromMap(context: Context, map: Map<String, Any?>): JarvisConfig {
    val editor = prefs(context).edit()
    map["alwaysAwake"]?.let { if (it is Boolean) editor.putBoolean("alwaysAwake", it) }
    map["autoStartOnBoot"]?.let { if (it is Boolean) editor.putBoolean("autoStartOnBoot", it) }
    map["aiProvider"]?.let { if (it is String) editor.putString("aiProvider", it) }
    map["geminiApiKey"]?.let { if (it is String) editor.putString("geminiApiKey", it.trim()) }
    map["groqApiKey"]?.let { if (it is String) editor.putString("groqApiKey", it.trim()) }
    map["geminiModel"]?.let { if (it is String && it.isNotBlank()) editor.putString("geminiModel", it.trim()) }
    map["groqModel"]?.let { if (it is String && it.isNotBlank()) editor.putString("groqModel", it.trim()) }
    map["wakeSensitivity"]?.let { if (it is Number) editor.putFloat("wakeSensitivity", it.toFloat().coerceIn(0.05f, 0.9f)) }
    map["speakResponses"]?.let { if (it is Boolean) editor.putBoolean("speakResponses", it) }
    map["speechRate"]?.let { if (it is Number) editor.putFloat("speechRate", it.toFloat().coerceIn(0.6f, 1.8f)) }
    map["speechPitch"]?.let { if (it is Number) editor.putFloat("speechPitch", it.toFloat().coerceIn(0.6f, 1.5f)) }
    map["voiceName"]?.let { if (it is String) editor.putString("voiceName", it) }
    map["newsCategory"]?.let { if (it is String) editor.putString("newsCategory", it) }
    map["overlayEnabled"]?.let { if (it is Boolean) editor.putBoolean("overlayEnabled", it) }
    map["keepCpuAwake"]?.let { if (it is Boolean) editor.putBoolean("keepCpuAwake", it) }
    map["offlineModelTier"]?.let {
      if (it is String && it in setOf("auto", "0.5b", "1.5b")) {
        editor.putString("offlineModelTier", it)
      }
    }
    map["voiceBiometricsEnabled"]?.let { if (it is Boolean) editor.putBoolean("voiceBiometricsEnabled", it) }
    map["voiceMatchThreshold"]?.let { if (it is Number) editor.putFloat("voiceMatchThreshold", it.toFloat().coerceIn(0.30f, 0.85f)) }
    map["languageMode"]?.let {
      if (it is String && it in setOf("auto", "en", "ta")) {
        editor.putString("languageMode", it)
      }
    }
    map["farFieldCapture"]?.let { if (it is Boolean) editor.putBoolean("farFieldCapture", it) }
    map["audioCaptureFlow"]?.let {
      if (it is String && it in setOf("legacy", "oboe_aec3", "oboe_system_aec3")) {
        editor.putString("audioCaptureFlow", it)
      }
    }
    map["voiceDenoiser"]?.let {
      if (it is String && it in setOf("gtcrn", "rnnoise")) {
        editor.putString("voiceDenoiser", it)
      }
    }
    map["micSourceMode"]?.let {
      if (it is String && it in setOf("auto", "voice_recognition", "mic", "voice_communication", "unprocessed")) {
        editor.putString("micSourceMode", it)
      }
    }
    map["sttEngine"]?.let {
      if (it is String && it in setOf("auto", "moonshine", "dolphin", "whisper")) {
        editor.putString("sttEngine", it)
      }
    }
    map["bluetoothMicEnabled"]?.let { if (it is Boolean) editor.putBoolean("bluetoothMicEnabled", it) }
    editor.apply()
    return getConfig(context)
  }

  fun toMap(config: JarvisConfig): Map<String, Any?> = mapOf(
    "alwaysAwake" to config.alwaysAwake,
    "autoStartOnBoot" to config.autoStartOnBoot,
    "aiProvider" to config.aiProvider,
    "geminiApiKey" to config.geminiApiKey,
    "groqApiKey" to config.groqApiKey,
    "geminiModel" to config.geminiModel,
    "groqModel" to config.groqModel,
    "wakeSensitivity" to config.wakeSensitivity.toDouble(),
    "speakResponses" to config.speakResponses,
    "speechRate" to config.speechRate.toDouble(),
    "speechPitch" to config.speechPitch.toDouble(),
    "voiceName" to config.voiceName,
    "newsCategory" to config.newsCategory,
    "overlayEnabled" to config.overlayEnabled,
    "keepCpuAwake" to config.keepCpuAwake,
    "offlineModelTier" to config.offlineModelTier,
    "voiceBiometricsEnabled" to config.voiceBiometricsEnabled,
    "voiceMatchThreshold" to config.voiceMatchThreshold.toDouble(),
    "languageMode" to config.languageMode,
    "farFieldCapture" to config.farFieldCapture,
    "audioCaptureFlow" to config.audioCaptureFlow,
    "voiceDenoiser" to config.voiceDenoiser,
    "micSourceMode" to config.micSourceMode,
    "sttEngine" to config.sttEngine,
    "bluetoothMicEnabled" to config.bluetoothMicEnabled
  )

  @SuppressLint("ApplySharedPref")
  fun setAlwaysAwake(context: Context, enabled: Boolean) {
    prefs(context).edit().putBoolean("alwaysAwake", enabled).commit()
  }

  /**
   * Synchronous crash-loop guards so a native crash (e.g. C++ _Exit / SIGSEGV) during startup
   * or voice wake automatically disables auto-restart on the next launch instead of looping.
   */
  @SuppressLint("ApplySharedPref")
  fun markNativeInitAttempt(context: Context) {
    val p = prefs(context)
    val nextStreak = p.getInt("nativeCrashStreak", 0) + 1
    p.edit()
      .putBoolean("nativeInitPending", true)
      .putInt("nativeCrashStreak", nextStreak)
      .commit()
  }

  @SuppressLint("ApplySharedPref")
  fun clearNativeInitSuccess(context: Context) {
    prefs(context).edit()
      .putBoolean("nativeInitPending", false)
      .putInt("nativeCrashStreak", 0)
      .commit()
  }

  @SuppressLint("ApplySharedPref")
  fun markSessionStart(context: Context) {
    val p = prefs(context)
    val nextStreak = p.getInt("sessionCrashStreak", 0) + 1
    p.edit().putInt("sessionCrashStreak", nextStreak).commit()
  }

  @SuppressLint("ApplySharedPref")
  fun clearSessionEnd(context: Context) {
    prefs(context).edit().putInt("sessionCrashStreak", 0).commit()
  }

  fun shouldBlockAutoStart(context: Context): Boolean {
    val p = prefs(context)
    return p.getBoolean("nativeInitPending", false) ||
      p.getInt("nativeCrashStreak", 0) >= 1 ||
      p.getInt("sessionCrashStreak", 0) >= 2
  }

  @SuppressLint("ApplySharedPref")
  fun consumeCrashRecoveryBlock(context: Context): Boolean {
    if (!shouldBlockAutoStart(context)) return false
    prefs(context).edit()
      .putBoolean("alwaysAwake", false)
      .putBoolean("nativeInitPending", false)
      .putInt("nativeCrashStreak", 0)
      .putInt("sessionCrashStreak", 0)
      .commit()
    return true
  }

  @SuppressLint("ApplySharedPref")
  fun resetCrashGuards(context: Context) {
    prefs(context).edit()
      .putBoolean("nativeInitPending", false)
      .putInt("nativeCrashStreak", 0)
      .putInt("sessionCrashStreak", 0)
      .commit()
  }

  @Synchronized
  fun appendLog(
    context: Context,
    role: String,
    text: String,
    source: String = "voice",
    actions: List<String> = emptyList()
  ): Map<String, Any?> {
    val p = prefs(context)
    val raw = p.getString("historyJson", "[]") ?: "[]"
    val arr = try { JSONArray(raw) } catch (_: Exception) { JSONArray() }
    val item = JSONObject().apply {
      put("id", "${System.currentTimeMillis()}-${(100..999).random()}")
      put("role", role)
      put("text", text)
      put("source", source)
      put("timestamp", System.currentTimeMillis())
      put("actions", JSONArray(actions))
    }
    arr.put(item)
    val trimmed = JSONArray()
    val start = maxOf(0, arr.length() - MAX_LOGS)
    for (i in start until arr.length()) {
      trimmed.put(arr.getJSONObject(i))
    }
    p.edit().putString("historyJson", trimmed.toString()).apply()

    return mapOf(
      "id" to item.getString("id"),
      "role" to role,
      "text" to text,
      "source" to source,
      "timestamp" to item.getLong("timestamp"),
      "actions" to actions
    )
  }

  @Synchronized
  fun getLogs(context: Context): List<Map<String, Any?>> {
    val raw = prefs(context).getString("historyJson", "[]") ?: "[]"
    val arr = try { JSONArray(raw) } catch (_: Exception) { return emptyList() }
    val list = mutableListOf<Map<String, Any?>>()
    for (i in 0 until arr.length()) {
      val obj = arr.optJSONObject(i) ?: continue
      val actionsArr = obj.optJSONArray("actions")
      val actions = mutableListOf<String>()
      if (actionsArr != null) {
        for (j in 0 until actionsArr.length()) {
          actions.add(actionsArr.optString(j))
        }
      }
      list.add(
        mapOf(
          "id" to obj.optString("id"),
          "role" to obj.optString("role"),
          "text" to obj.optString("text"),
          "source" to obj.optString("source", "voice"),
          "timestamp" to obj.optLong("timestamp"),
          "actions" to actions
        )
      )
    }
    return list
  }

  @Synchronized
  fun clearLogs(context: Context) {
    prefs(context).edit().putString("historyJson", "[]").apply()
  }
}
