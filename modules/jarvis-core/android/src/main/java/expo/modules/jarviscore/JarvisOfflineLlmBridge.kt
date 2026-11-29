package expo.modules.jarviscore

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.StatFs
import com.facebook.react.HeadlessJsTaskService
import com.facebook.react.bridge.Arguments
import com.facebook.react.jstasks.HeadlessJsTaskConfig
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Coordinates requests to on-device GGUF LLMs (bundled Qwen2.5-0.5B + optional downloaded 1.5B)
 * with automatic device-RAM detection so 4 GB phones stay fast and crash-free.
 */
object JarvisOfflineLlmBridge {
  const val MODEL_ASSET_NAME = "qwen2.5-0.5b-instruct-q4_k_m.gguf"
  const val SMART_MODEL_NAME = "qwen2.5-1.5b-instruct-q4_k_m.gguf"
  private const val SMART_MODEL_URL =
    "https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF/resolve/main/qwen2.5-1.5b-instruct-q4_k_m.gguf"
  private const val BUNDLED_EST_BYTES = 491_400_032L
  private const val SMART_EST_BYTES = 1_117_320_736L
  private const val MIN_BUNDLED_BYTES = 450_000_000L
  private const val MIN_SMART_BYTES = 900_000_000L
  private const val SMART_RAM_THRESHOLD_MB = 6144 // >= ~6 GB usable OS RAM (~8 GB+ physical devices)
  private const val LOW_RAM_THRESHOLD_MB = 5120   // <= 5 GB reported RAM (4 GB phones)

  data class DeviceRamProfile(
    val totalRamMb: Int,
    val availRamMb: Int,
    val lowRamDevice: Boolean,
    val recommendedTier: String
  )

  data class ActiveModelSpec(
    val tier: String,
    val modelName: String,
    val modelPath: String,
    val nCtx: Int,
    val nPredict: Int,
    val timeoutSec: Long,
    val lowRamMode: Boolean
  )

  private val pending = ConcurrentHashMap<String, PendingQuery>()
  @Volatile private var smartDownloading = false
  @Volatile private var cancelDownloadRequested = false
  @Volatile private var lastDownloadError: String? = null

  private class PendingQuery(
    val latch: CountDownLatch = CountDownLatch(1),
    @Volatile var resultJson: String? = null
  )

  private fun llmDir(context: Context): File {
    val dir = File(context.filesDir, "llm")
    if (!dir.exists()) dir.mkdirs()
    return dir
  }

  fun getModelFile(context: Context): File = File(llmDir(context), MODEL_ASSET_NAME)

  fun getSmartModelFile(context: Context): File = File(llmDir(context), SMART_MODEL_NAME)

  fun getDeviceRamProfile(context: Context): DeviceRamProfile {
    val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
    val memInfo = ActivityManager.MemoryInfo()
    am.getMemoryInfo(memInfo)
    val totalMb = (memInfo.totalMem / (1024L * 1024L)).toInt()
    val availMb = (memInfo.availMem / (1024L * 1024L)).toInt()
    val lowRam = totalMb <= LOW_RAM_THRESHOLD_MB || am.isLowRamDevice
    val recommended = if (totalMb >= SMART_RAM_THRESHOLD_MB && !am.isLowRamDevice) "1.5b" else "0.5b"
    return DeviceRamProfile(totalMb, availMb, lowRam, recommended)
  }

  fun resolveActiveModel(context: Context): ActiveModelSpec {
    val cfg = JarvisPrefs.getConfig(context)
    val ram = getDeviceRamProfile(context)
    val smartReady = isSmartModelReadyOnDisk(context)

    val useSmart = when (cfg.offlineModelTier) {
      "1.5b" -> smartReady
      "0.5b" -> false
      else -> ram.recommendedTier == "1.5b" && smartReady
    }

    val tier = if (useSmart) "1.5b" else "0.5b"
    val file = if (useSmart) getSmartModelFile(context) else getModelFile(context)
    val nCtx = if (ram.lowRamDevice) 1024 else 1536
    val nPredict = if (ram.lowRamDevice) 72 else 96
    val timeoutSec = if (useSmart) 40L else 28L

    return ActiveModelSpec(
      tier = tier,
      modelName = if (useSmart) SMART_MODEL_NAME else MODEL_ASSET_NAME,
      modelPath = file.absolutePath,
      nCtx = nCtx,
      nPredict = nPredict,
      timeoutSec = timeoutSec,
      lowRamMode = ram.lowRamDevice
    )
  }

  fun isModelBundledInApk(context: Context): Boolean {
    return try {
      context.assets.openFd(MODEL_ASSET_NAME).close()
      true
    } catch (_: Throwable) {
      try {
        context.assets.list("")?.contains(MODEL_ASSET_NAME) == true
      } catch (_: Throwable) {
        false
      }
    }
  }

  fun isModelReadyOnDisk(context: Context): Boolean {
    val f = getModelFile(context)
    return f.exists() && f.length() > MIN_BUNDLED_BYTES
  }

  fun isSmartModelReadyOnDisk(context: Context): Boolean {
    val f = getSmartModelFile(context)
    return f.exists() && f.length() > MIN_SMART_BYTES
  }

  fun getOfflineModelStatusMap(context: Context): Map<String, Any?> {
    val cfg = JarvisPrefs.getConfig(context)
    val ram = getDeviceRamProfile(context)
    val spec = resolveActiveModel(context)
    val baseFile = getModelFile(context)
    val smartFile = getSmartModelFile(context)
    val stat = StatFs(context.filesDir.absolutePath)
    val freeStorageGb = ((stat.availableBytes / 1_073_741_824.0) * 10.0).roundToInt() / 10.0

    val activeFile = if (spec.tier == "1.5b") smartFile else baseFile
    return mapOf(
      "modelName" to spec.modelName,
      "activeTier" to spec.tier,
      "configuredTier" to cfg.offlineModelTier,
      "bundled" to isModelBundledInApk(context),
      "extracted" to isModelReadyOnDisk(context),
      "smartDownloaded" to isSmartModelReadyOnDisk(context),
      "smartDownloading" to smartDownloading,
      "modelPath" to activeFile.absolutePath,
      "sizeMb" to if (activeFile.exists()) (activeFile.length() / (1024 * 1024)).toInt() else 0,
      "smartSizeMb" to if (smartFile.exists()) (smartFile.length() / (1024 * 1024)).toInt() else 0,
      "totalRamMb" to ram.totalRamMb,
      "availRamMb" to ram.availRamMb,
      "lowRamMode" to ram.lowRamDevice,
      "recommendedTier" to ram.recommendedTier,
      "freeStorageGb" to freeStorageGb,
      "downloadError" to lastDownloadError
    )
  }

  @Synchronized
  fun ensureModelExtracted(context: Context): String? {
    val dest = getModelFile(context)
    if (dest.exists() && dest.length() > MIN_BUNDLED_BYTES) {
      return dest.absolutePath
    }
    return try {
      if (dest.exists()) dest.delete()
      val totalBytes = try {
        context.assets.openFd(MODEL_ASSET_NAME).use { it.length }
      } catch (_: Throwable) {
        BUNDLED_EST_BYTES
      }
      var lastPct = -1
      val ok = context.assets.open(MODEL_ASSET_NAME).use { input ->
        JarvisAssetUtils.copyStreamAtomically(
          input = input,
          dest = dest,
          minBytes = MIN_BUNDLED_BYTES,
          onBytesCopied = { copied ->
            val pct = ((copied * 100L) / totalBytes.coerceAtLeast(1L)).toInt().coerceIn(0, 100)
            if (pct != lastPct && (pct % 5 == 0 || pct == 100)) {
              lastPct = pct
              JarvisEventBus.emit(
                "onOfflineModelProgress",
                mapOf("percent" to pct, "ready" to (pct == 100), "mode" to "extract")
              )
            }
          }
        )
      }
      if (!ok) {
        throw IllegalStateException("Extracted GGUF model failed integrity size check")
      }
      JarvisEventBus.emit(
        "onOfflineModelProgress",
        mapOf("percent" to 100, "ready" to true, "mode" to "extract")
      )
      dest.absolutePath
    } catch (_: Throwable) {
      try {
        dest.delete()
      } catch (_: Throwable) {
      }
      null
    }
  }

  fun downloadSmartModel(context: Context): Map<String, Any?> {
    if (isSmartModelReadyOnDisk(context)) {
      lastDownloadError = null
      return mapOf("success" to true, "message" to "Qwen2.5-1.5B is already downloaded.")
    }
    if (smartDownloading) {
      return mapOf("success" to false, "message" to "Download already in progress.")
    }

    val stat = StatFs(context.filesDir.absolutePath)
    val neededBytes = SMART_EST_BYTES + 300_000_000L
    if (stat.availableBytes < neededBytes) {
      val msg = "Need ~1.4 GB free phone storage to download Qwen2.5-1.5B."
      lastDownloadError = msg
      return mapOf("success" to false, "message" to msg)
    }

    smartDownloading = true
    cancelDownloadRequested = false
    lastDownloadError = null

    val partFile = File(llmDir(context), "$SMART_MODEL_NAME.part")
    val finalFile = getSmartModelFile(context)

    return try {
      val conn = openFollowingRedirects(SMART_MODEL_URL)
      val code = conn.responseCode
      if (code !in 200..299) {
        conn.disconnect()
        throw IllegalStateException("Download server returned HTTP $code")
      }
      val totalBytes = conn.contentLengthLong.takeIf { it > 0L } ?: SMART_EST_BYTES
      var downloaded = 0L
      var lastPct = -1

      conn.inputStream.use { input ->
        FileOutputStream(partFile, false).use { output ->
          val buf = ByteArray(256 * 1024)
          while (true) {
            if (cancelDownloadRequested) {
              throw InterruptedException("Download cancelled")
            }
            val n = input.read(buf)
            if (n <= 0) break
            output.write(buf, 0, n)
            downloaded += n
            val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 99)
            if (pct != lastPct) {
              lastPct = pct
              JarvisEventBus.emit(
                "onOfflineModelProgress",
                mapOf(
                  "percent" to pct,
                  "ready" to false,
                  "mode" to "download",
                  "downloadedMb" to (downloaded / (1024 * 1024)).toInt(),
                  "totalMb" to (totalBytes / (1024 * 1024)).toInt()
                )
              )
            }
          }
          output.flush()
        }
      }
      conn.disconnect()

      if (partFile.length() < MIN_SMART_BYTES) {
        partFile.delete()
        throw IllegalStateException("Downloaded file was incomplete.")
      }
      if (finalFile.exists()) finalFile.delete()
      if (!partFile.renameTo(finalFile)) {
        throw IllegalStateException("Failed to save downloaded model file.")
      }

      JarvisEventBus.emit(
        "onOfflineModelProgress",
        mapOf("percent" to 100, "ready" to true, "mode" to "download")
      )
      mapOf("success" to true, "message" to "Qwen2.5-1.5B downloaded (~1.07 GB).")
    } catch (e: Throwable) {
      partFile.delete()
      val msg = e.message ?: "Download failed"
      lastDownloadError = msg
      JarvisEventBus.emit(
        "onOfflineModelProgress",
        mapOf("percent" to 0, "ready" to false, "mode" to "download", "error" to msg)
      )
      mapOf("success" to false, "message" to msg)
    } finally {
      smartDownloading = false
      cancelDownloadRequested = false
    }
  }

  fun cancelSmartModelDownload() {
    cancelDownloadRequested = true
  }

  fun deleteSmartModel(context: Context): Boolean {
    cancelDownloadRequested = true
    val part = File(llmDir(context), "$SMART_MODEL_NAME.part")
    val file = getSmartModelFile(context)
    var deleted = false
    try {
      if (part.exists()) part.delete()
      if (file.exists()) deleted = file.delete()
    } catch (_: Throwable) {
    }
    return deleted
  }

  private fun openFollowingRedirects(startUrl: String): HttpURLConnection {
    var currentUrl = startUrl
    repeat(6) {
      val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
        instanceFollowRedirects = false
        connectTimeout = 20_000
        readTimeout = 45_000
        setRequestProperty("User-Agent", "JarvisAndroid/1.0")
      }
      val code = conn.responseCode
      if (code in setOf(301, 302, 303, 307, 308)) {
        val location = conn.getHeaderField("Location")
        conn.disconnect()
        if (location.isNullOrBlank()) {
          throw IllegalStateException("Empty redirect URL")
        }
        currentUrl = URL(URL(currentUrl), location).toString()
      } else {
        return conn
      }
    }
    throw IllegalStateException("Too many redirects while downloading model")
  }

  fun queryOfflineLlm(context: Context, prompt: String, systemPrompt: String): String? {
    var spec = resolveActiveModel(context)
    if (spec.tier == "0.5b" && !isModelReadyOnDisk(context)) {
      val extracted = ensureModelExtracted(context) ?: return null
      if (extracted.isEmpty()) return null
      spec = resolveActiveModel(context)
    }

    val requestId = UUID.randomUUID().toString()
    val entry = PendingQuery()
    pending[requestId] = entry

    if (JarvisEventBus.hasListeners()) {
      JarvisEventBus.emit(
        "onOfflineLlmRequest",
        mapOf(
          "requestId" to requestId,
          "prompt" to prompt,
          "systemPrompt" to systemPrompt,
          "modelPath" to spec.modelPath,
          "modelName" to spec.modelName,
          "activeTier" to spec.tier,
          "nCtx" to spec.nCtx,
          "nPredict" to spec.nPredict,
          "lowRamMode" to spec.lowRamMode
        )
      )
    } else {
      val intent = Intent(context, JarvisHeadlessLlmService::class.java).apply {
        putExtra("requestId", requestId)
        putExtra("prompt", prompt)
        putExtra("systemPrompt", systemPrompt)
        putExtra("modelPath", spec.modelPath)
        putExtra("modelName", spec.modelName)
        putExtra("activeTier", spec.tier)
        putExtra("nCtx", spec.nCtx)
        putExtra("nPredict", spec.nPredict)
        putExtra("lowRamMode", spec.lowRamMode)
      }
      try {
        context.startService(intent)
      } catch (_: Throwable) {
        pending.remove(requestId)
        return null
      }
    }

    entry.latch.await(spec.timeoutSec, TimeUnit.SECONDS)
    pending.remove(requestId)
    return entry.resultJson
  }

  fun resolveRequest(requestId: String, responseText: String) {
    val entry = pending[requestId] ?: return
    entry.resultJson = responseText
    entry.latch.countDown()
  }
}

class JarvisHeadlessLlmService : HeadlessJsTaskService() {
  override fun getTaskConfig(intent: Intent?): HeadlessJsTaskConfig? {
    val extras: Bundle = intent?.extras ?: return null
    return HeadlessJsTaskConfig(
      "JarvisOfflineLlmTask",
      Arguments.fromBundle(extras),
      46000L,
      true
    )
  }
}
