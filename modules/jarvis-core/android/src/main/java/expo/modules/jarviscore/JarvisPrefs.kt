package expo.modules.jarviscore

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
  val languageMode: String // "auto" (Both EN+TA) | "en" | "ta"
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
      geminiModel = p.getString("geminiModel", "gemini-2.5-flash") ?: "gemini-2.5-flash",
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
      languageMode = p.getString("languageMode", "auto") ?: "auto"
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
    "languageMode" to config.languageMode
  )

  fun setAlwaysAwake(context: Context, enabled: Boolean) {
    prefs(context).edit().putBoolean("alwaysAwake", enabled).apply()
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
