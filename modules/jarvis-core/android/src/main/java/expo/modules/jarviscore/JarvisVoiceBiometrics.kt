package expo.modules.jarviscore

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.abs

/**
 * Offline neural Speaker Verification / Voice Biometrics powered by Sherpa-ONNX WeSpeaker CAM++.
 * Supports enrolling multiple voice samples per user and multiple authorized users.
 */
object JarvisVoiceBiometrics {
  private const val TAG = "JarvisBiometrics"
  private const val MODEL_ASSET_REL = "speaker/speaker_model.onnx"
  private const val MODEL_FILE_NAME = "speaker_model.onnx"
  private const val PROFILES_FILE = "speakers_v1.json"
  private const val SAMPLE_RATE = 16000
  private const val MAX_SAMPLES_PER_SPEAKER = 5

  data class VerificationOutcome(
    val enforced: Boolean,
    val authorized: Boolean,
    val speakerName: String?,
    val reason: String
  )

  private var extractor: SpeakerEmbeddingExtractor? = null
  private var manager: SpeakerEmbeddingManager? = null

  private fun baseDir(context: Context): File {
    val dir = File(context.filesDir, "speaker_v1")
    if (!dir.exists()) dir.mkdirs()
    return dir
  }

  private fun profilesFile(context: Context): File = File(baseDir(context), PROFILES_FILE)

  fun isModelBundled(context: Context): Boolean {
    return try {
      context.assets.open(MODEL_ASSET_REL).close()
      true
    } catch (_: Throwable) {
      false
    }
  }

  @Synchronized
  private fun ensureModelFile(context: Context): File {
    val dir = JarvisAssetUtils.ensureAssetGroup(
      context,
      assetFolder = "speaker",
      destFolder = "speaker_v1",
      files = listOf(MODEL_FILE_NAME)
    )
    return File(dir, MODEL_FILE_NAME)
  }

  @Synchronized
  private fun ensureExtractor(context: Context): SpeakerEmbeddingExtractor? {
    if (extractor != null) return extractor
    return try {
      val modelFile = ensureModelFile(context)
      val cfg = SpeakerEmbeddingExtractorConfig(
        model = modelFile.absolutePath,
        numThreads = 2,
        debug = false,
        provider = "cpu"
      )
      val ext = SpeakerEmbeddingExtractor(assetManager = null, config = cfg)
      extractor = ext
      ext
    } catch (e: Throwable) {
      Log.e(TAG, "Failed to init SpeakerEmbeddingExtractor", e)
      null
    }
  }

  @Synchronized
  private fun readProfilesJson(context: Context): JSONObject {
    val f = profilesFile(context)
    if (!f.exists()) return JSONObject().put("speakers", JSONArray())
    return try {
      val text = f.readText(Charsets.UTF_8)
      val obj = JSONObject(text)
      if (!obj.has("speakers")) obj.put("speakers", JSONArray())
      obj
    } catch (_: Throwable) {
      JSONObject().put("speakers", JSONArray())
    }
  }

  @Synchronized
  private fun writeProfilesJson(context: Context, root: JSONObject) {
    profilesFile(context).writeText(root.toString(), Charsets.UTF_8)
  }

  @Synchronized
  fun getSpeakerCount(context: Context): Int {
    return readProfilesJson(context).optJSONArray("speakers")?.length() ?: 0
  }

  @Synchronized
  private fun rebuildManagerLocked(context: Context): SpeakerEmbeddingManager? {
    val ext = ensureExtractor(context) ?: return null
    val dim = ext.dim()
    val mgr = SpeakerEmbeddingManager(dim)

    val arr = readProfilesJson(context).optJSONArray("speakers") ?: JSONArray()
    for (i in 0 until arr.length()) {
      val item = arr.optJSONObject(i) ?: continue
      val name = item.optString("name").trim()
      val samplesJson = item.optJSONArray("embeddings") ?: continue
      if (name.isBlank() || samplesJson.length() == 0) continue

      val vectors = ArrayList<FloatArray>()
      for (j in 0 until samplesJson.length()) {
        val vecJson = samplesJson.optJSONArray(j) ?: continue
        if (vecJson.length() != dim) continue
        val vec = FloatArray(dim) { k -> vecJson.optDouble(k, 0.0).toFloat() }
        vectors.add(vec)
      }
      if (vectors.isNotEmpty()) {
        mgr.add(name, vectors.toTypedArray())
      }
    }

    try {
      manager?.release()
    } catch (_: Throwable) {
    }
    manager = mgr
    return mgr
  }

  @Synchronized
  private fun ensureManager(context: Context): SpeakerEmbeddingManager? {
    val current = manager
    if (current != null) return current
    return rebuildManagerLocked(context)
  }

  @Synchronized
  fun extractEmbedding(context: Context, pcm: ShortArray): FloatArray? {
    if (pcm.size < SAMPLE_RATE / 2) return null // Need at least 0.5s audio
    val ext = ensureExtractor(context) ?: return null
    val cfg = JarvisPrefs.getConfig(context)
    val conditioned = JarvisAudioDsp.preparePcmForStt(
      pcm,
      leadSilenceMs = 0,
      trailSilenceMs = 0,
      farFieldMode = cfg.farFieldCapture,
      neuralDenoiser = { samples -> JarvisNeuralAudio.denoiseUtterance(context, samples) }
    )
    val floats = FloatArray(conditioned.size) { idx -> conditioned[idx] / 32768.0f }
    val stream = ext.createStream()
    return try {
      stream.acceptWaveform(floats, SAMPLE_RATE)
      stream.inputFinished()
      if (!ext.isReady(stream)) return null
      ext.compute(stream)
    } catch (e: Throwable) {
      Log.e(TAG, "Embedding compute failed", e)
      null
    } finally {
      try {
        stream.release()
      } catch (_: Throwable) {
      }
    }
  }

  @Synchronized
  fun verifySpeaker(context: Context, pcm: ShortArray): VerificationOutcome {
    val cfg = JarvisPrefs.getConfig(context)
    if (!cfg.voiceBiometricsEnabled) {
      return VerificationOutcome(enforced = false, authorized = true, speakerName = null, reason = "disabled")
    }
    if (getSpeakerCount(context) == 0) {
      return VerificationOutcome(enforced = false, authorized = true, speakerName = null, reason = "no_enrolled_voices")
    }

    val mgr = ensureManager(context)
      ?: return VerificationOutcome(enforced = true, authorized = false, speakerName = null, reason = "model_unavailable")
    val embedding = extractEmbedding(context, pcm)
      ?: return VerificationOutcome(enforced = true, authorized = false, speakerName = null, reason = "speech_too_short")

    val matched = mgr.search(embedding, cfg.voiceMatchThreshold.coerceIn(0.30f, 0.85f)).trim()
    return if (matched.isNotBlank()) {
      VerificationOutcome(enforced = true, authorized = true, speakerName = matched, reason = "matched")
    } else {
      VerificationOutcome(enforced = true, authorized = false, speakerName = null, reason = "speaker_mismatch")
    }
  }

  @Synchronized
  fun enrollFromPcm(context: Context, rawName: String, pcm: ShortArray): Map<String, Any?> {
    val speakerName = rawName.trim().ifBlank { "Owner" }.take(32)
    val embedding = extractEmbedding(context, pcm)
      ?: return mapOf(
        "success" to false,
        "message" to "Voice sample was too short or unclear. Please speak normally for 2 to 4 seconds."
      )

    val root = readProfilesJson(context)
    val arr = root.optJSONArray("speakers") ?: JSONArray()
    var targetObj: JSONObject? = null
    for (i in 0 until arr.length()) {
      val obj = arr.optJSONObject(i) ?: continue
      if (obj.optString("name").equals(speakerName, ignoreCase = true)) {
        targetObj = obj
        break
      }
    }

    val vecArr = JSONArray().apply {
      for (v in embedding) put(v.toDouble())
    }

    if (targetObj == null) {
      val embeddingsList = JSONArray().put(vecArr)
      targetObj = JSONObject()
        .put("name", speakerName)
        .put("createdAt", System.currentTimeMillis())
        .put("embeddings", embeddingsList)
      arr.put(targetObj)
    } else {
      val embeddingsList = targetObj.optJSONArray("embeddings") ?: JSONArray()
      while (embeddingsList.length() >= MAX_SAMPLES_PER_SPEAKER) {
        embeddingsList.remove(0)
      }
      embeddingsList.put(vecArr)
      targetObj.put("embeddings", embeddingsList)
    }

    root.put("speakers", arr)
    writeProfilesJson(context, root)
    rebuildManagerLocked(context)

    val sampleCount = targetObj.optJSONArray("embeddings")?.length() ?: 1
    return mapOf(
      "success" to true,
      "speakerName" to speakerName,
      "sampleCount" to sampleCount,
      "totalSpeakers" to arr.length(),
      "message" to "Enrolled voice sample #$sampleCount for $speakerName."
    )
  }

  fun captureEnrollmentPcm(readAudio: (ShortArray) -> Int): ShortArray {
    val chunk = ShortArray(1280) // 80ms @ 16kHz
    val collected = ArrayList<Short>(SAMPLE_RATE * 5)
    val startMs = System.currentTimeMillis()
    var speechStarted = false
    var lastVoiceMs = startMs
    val speechThreshold = 135.0
    val maxWaitMs = 6000L
    val minCaptureAfterSpeechMs = 1800L
    val silenceStopMs = 1350L

    var speechStartTime = 0L
    while (true) {
      val read = readAudio(chunk)
      if (read <= 0) continue

      val now = System.currentTimeMillis()
      var sum = 0.0
      for (i in 0 until read) {
        sum += abs(chunk[i].toInt())
      }
      val avg = sum / read
      if (avg >= speechThreshold) {
        if (!speechStarted) {
          speechStarted = true
          speechStartTime = now
        }
        lastVoiceMs = now
      }

      if (speechStarted) {
        for (i in 0 until read) collected.add(chunk[i])
      } else {
        // Keep brief pre-roll so syllable onset isn't clipped
        if (collected.size > SAMPLE_RATE / 2) {
          repeat(read.coerceAtMost(collected.size)) { collected.removeAt(0) }
        }
        for (i in 0 until read) collected.add(chunk[i])
      }

      if (!speechStarted && now - startMs >= maxWaitMs) {
        return ShortArray(0)
      }
      if (speechStarted && now - speechStartTime >= minCaptureAfterSpeechMs && now - lastVoiceMs >= silenceStopMs) {
        break
      }
      if (now - startMs >= maxWaitMs + 1500L) {
        break
      }
    }

    return if (speechStarted && collected.size >= SAMPLE_RATE / 2) collected.toShortArray() else ShortArray(0)
  }

  @SuppressLint("MissingPermission")
  fun recordStandaloneAndEnroll(context: Context, speakerName: String): Map<String, Any?> {
    val minBuf = AudioRecord.getMinBufferSize(
      SAMPLE_RATE,
      AudioFormat.CHANNEL_IN_MONO,
      AudioFormat.ENCODING_PCM_16BIT
    ).coerceAtLeast(3200)

    val recorder = AudioRecord(
      MediaRecorder.AudioSource.VOICE_RECOGNITION,
      SAMPLE_RATE,
      AudioFormat.CHANNEL_IN_MONO,
      AudioFormat.ENCODING_PCM_16BIT,
      minBuf * 2
    )
    if (recorder.state != AudioRecord.STATE_INITIALIZED) {
      return mapOf("success" to false, "message" to "Microphone unavailable to record voice sample.")
    }

    return try {
      JarvisEventBus.emit(
        "onVoiceBiometricsEvent",
        mapOf("status" to "listening", "speakerName" to speakerName)
      )
      recorder.startRecording()
      val pcm = captureEnrollmentPcm { chunk -> recorder.read(chunk, 0, chunk.size) }
      JarvisEventBus.emit(
        "onVoiceBiometricsEvent",
        mapOf("status" to "processing", "speakerName" to speakerName)
      )
      enrollFromPcm(context, speakerName, pcm)
    } finally {
      try { recorder.stop() } catch (_: Throwable) {}
      try { recorder.release() } catch (_: Throwable) {}
    }
  }

  @Synchronized
  fun getBiometricsStatus(context: Context): Map<String, Any?> {
    val cfg = JarvisPrefs.getConfig(context)
    val arr = readProfilesJson(context).optJSONArray("speakers") ?: JSONArray()
    val speakers = ArrayList<Map<String, Any?>>()
    for (i in 0 until arr.length()) {
      val obj = arr.optJSONObject(i) ?: continue
      speakers.add(
        mapOf(
          "name" to obj.optString("name"),
          "sampleCount" to (obj.optJSONArray("embeddings")?.length() ?: 0),
          "createdAt" to obj.optLong("createdAt", 0L)
        )
      )
    }
    return mapOf(
      "enabled" to cfg.voiceBiometricsEnabled,
      "threshold" to cfg.voiceMatchThreshold.toDouble(),
      "modelBundled" to isModelBundled(context),
      "speakers" to speakers
    )
  }

  @Synchronized
  fun removeSpeaker(context: Context, speakerName: String): Boolean {
    val root = readProfilesJson(context)
    val arr = root.optJSONArray("speakers") ?: JSONArray()
    val next = JSONArray()
    var removed = false
    for (i in 0 until arr.length()) {
      val obj = arr.optJSONObject(i) ?: continue
      if (obj.optString("name").equals(speakerName.trim(), ignoreCase = true)) {
        removed = true
      } else {
        next.put(obj)
      }
    }
    if (removed) {
      root.put("speakers", next)
      writeProfilesJson(context, root)
      rebuildManagerLocked(context)
    }
    return removed
  }

  @Synchronized
  fun clearAllSpeakers(context: Context): Boolean {
    writeProfilesJson(context, JSONObject().put("speakers", JSONArray()))
    try {
      manager?.release()
    } catch (_: Throwable) {
    }
    manager = null
    return true
  }

  @Synchronized
  fun release() {
    try {
      manager?.release()
    } catch (_: Throwable) {
    }
    try {
      extractor?.release()
    } catch (_: Throwable) {
    }
    manager = null
    extractor = null
  }
}
