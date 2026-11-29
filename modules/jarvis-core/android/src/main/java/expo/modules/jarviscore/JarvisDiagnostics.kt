package expo.modules.jarviscore

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.provider.Settings
import androidx.core.content.ContextCompat
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import kotlin.math.roundToInt

object JarvisDiagnostics {

  fun runSpeedTest(context: Context): Map<String, Any?> {
    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    val active = cm.activeNetwork
    val caps = cm.getNetworkCapabilities(active)

    val airplaneOn = Settings.Global.getInt(
      context.contentResolver,
      Settings.Global.AIRPLANE_MODE_ON,
      0
    ) != 0

    val networkType = when {
      airplaneOn -> "Airplane Mode"
      caps == null -> "Offline"
      caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
      caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Mobile Data"
      caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
      else -> "Connected"
    }

    val vpnActive = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
    val validated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true

    var wifiLinkMbps = -1
    var wifiRssiDbm = 0
    if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
      try {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        @Suppress("DEPRECATION")
        val info = wm.connectionInfo
        wifiLinkMbps = info.linkSpeed
        wifiRssiDbm = info.rssi
      } catch (_: Throwable) {
      }
    }

    if (caps == null) {
      return mapOf(
        "connected" to false,
        "networkType" to networkType,
        "airplaneOn" to airplaneOn,
        "vpnActive" to vpnActive,
        "validated" to false,
        "pingMs" to -1,
        "downloadMbps" to 0.0,
        "dnsOk" to false,
        "wifiLinkMbps" to wifiLinkMbps,
        "wifiRssiDbm" to wifiRssiDbm,
        "summary" to if (airplaneOn) {
          "Airplane mode is turned on, so your network is offline."
        } else {
          "You are currently offline. Neither Wi-Fi nor mobile data is connected."
        }
      )
    }

    val dnsOk = try {
      InetAddress.getByName("google.com")
      true
    } catch (_: Throwable) {
      false
    }

    val pingMs = measureLatencyMs()
    val downloadMbps = measureDownloadMbps()

    val quality = when {
      !dnsOk || downloadMbps <= 0.05 -> "No usable internet"
      downloadMbps >= 35.0 -> "Very fast"
      downloadMbps >= 10.0 -> "Fast and healthy"
      downloadMbps >= 2.5 -> "Moderate"
      else -> "Slow"
    }

    val summary = buildString {
      append("Network is $networkType ($quality). ")
      if (downloadMbps > 0.0) append("Download speed is ${"%.1f".format(downloadMbps)} megabits per second. ")
      if (pingMs >= 0) append("Latency is ${pingMs} milliseconds. ")
      if (wifiLinkMbps > 0) append("Wi-Fi link speed is $wifiLinkMbps Mbps. ")
      if (!dnsOk) append("Warning: DNS resolution failed.")
    }.trim()

    return mapOf(
      "connected" to (dnsOk || validated),
      "networkType" to networkType,
      "airplaneOn" to airplaneOn,
      "vpnActive" to vpnActive,
      "validated" to validated,
      "pingMs" to pingMs,
      "downloadMbps" to ((downloadMbps * 100.0).roundToInt() / 100.0),
      "dnsOk" to dnsOk,
      "wifiLinkMbps" to wifiLinkMbps,
      "wifiRssiDbm" to wifiRssiDbm,
      "summary" to summary
    )
  }

  private fun measureLatencyMs(): Int {
    val endpoints = listOf(
      "https://clients3.google.com/generate_204",
      "https://1.1.1.1/cdn-cgi/trace"
    )
    for (urlStr in endpoints) {
      try {
        val t0 = System.nanoTime()
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
          connectTimeout = 4000
          readTimeout = 4000
          requestMethod = "HEAD"
        }
        conn.responseCode
        conn.disconnect()
        return ((System.nanoTime() - t0) / 1_000_000L).toInt().coerceAtLeast(1)
      } catch (_: Throwable) {
      }
    }
    return -1
  }

  private fun measureDownloadMbps(): Double {
    val urls = listOf(
      "https://speed.cloudflare.com/__down?bytes=1500000",
      "https://www.google.com/images/branding/googlelogo/2x/googlelogo_color_272x92dp.png"
    )
    for (urlStr in urls) {
      try {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
          connectTimeout = 5000
          readTimeout = 8000
          useCaches = false
          setRequestProperty("User-Agent", "JarvisSpeedProbe/1.0")
        }
        val t0 = System.nanoTime()
        var totalBytes = 0L
        val buf = ByteArray(16384)
        conn.inputStream.use { stream ->
          while (true) {
            val n = stream.read(buf)
            if (n <= 0) break
            totalBytes += n
          }
        }
        val elapsedSec = (System.nanoTime() - t0) / 1_000_000_000.0
        conn.disconnect()
        if (totalBytes > 4096 && elapsedSec > 0.005) {
          return (totalBytes * 8.0) / (elapsedSec * 1_000_000.0)
        }
      } catch (_: Throwable) {
      }
    }
    return 0.0
  }

  fun runFullDiagnostics(context: Context): Map<String, Any?> {
    val issues = mutableListOf<Map<String, Any?>>()

    fun addIssue(
      id: String,
      category: String,
      severity: String,
      title: String,
      detail: String,
      autoFixable: Boolean,
      fixPanel: String? = null
    ) {
      issues.add(
        mapOf(
          "id" to id,
          "category" to category,
          "severity" to severity,
          "title" to title,
          "detail" to detail,
          "autoFixable" to autoFixable,
          "fixPanel" to fixPanel
        )
      )
    }

    // 1. Storage
    val stat = StatFs(Environment.getDataDirectory().path)
    val totalStorageGb = stat.totalBytes / (1024.0 * 1024.0 * 1024.0)
    val freeStorageGb = stat.availableBytes / (1024.0 * 1024.0 * 1024.0)
    val usedStoragePct = if (totalStorageGb > 0) ((totalStorageGb - freeStorageGb) / totalStorageGb * 100).toInt() else 0
    val cacheBytes = dirSize(context.cacheDir) + (context.codeCacheDir?.let { dirSize(it) } ?: 0L)
    val cacheMb = (cacheBytes / (1024.0 * 1024.0)).roundToInt()

    when {
      freeStorageGb < 1.0 -> addIssue(
        "storage_low", "Storage", "critical",
        "Critical low storage (${"%.1f".format(freeStorageGb)} GB free)",
        "Phone storage is $usedStoragePct% full. App cache can be cleared automatically, or free space in Settings.",
        true, "storage"
      )
      freeStorageGb < 3.0 -> addIssue(
        "storage_warn", "Storage", "warn",
        "Storage getting full (${"%.1f".format(freeStorageGb)} GB free)",
        "$usedStoragePct% used. $cacheMb MB temporary Jarvis cache can be cleaned.",
        true, "storage"
      )
      else -> addIssue(
        "storage_ok", "Storage", "ok",
        "Storage healthy (${"%.1f".format(freeStorageGb)} GB free)",
        "$usedStoragePct% used of ${"%.1f".format(totalStorageGb)} GB.",
        false
      )
    }

    // 2. RAM
    val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
    val memInfo = ActivityManager.MemoryInfo()
    am.getMemoryInfo(memInfo)
    val totalRamGb = memInfo.totalMem / (1024.0 * 1024.0 * 1024.0)
    val availRamMb = (memInfo.availMem / (1024.0 * 1024.0)).toInt()
    val availRamPct = if (memInfo.totalMem > 0) ((memInfo.availMem.toDouble() / memInfo.totalMem) * 100).toInt() else 50

    if (memInfo.lowMemory || availRamPct < 14) {
      addIssue(
        "ram_low", "Memory", "warn",
        "Memory pressure high ($availRamMb MB free)",
        "Available RAM is $availRamPct% of ${"%.1f".format(totalRamGb)} GB. Running memory trim can help.",
        true, null
      )
    } else {
      addIssue(
        "ram_ok", "Memory", "ok",
        "RAM healthy ($availRamMb MB free)",
        "$availRamPct% free of ${"%.1f".format(totalRamGb)} GB total.",
        false
      )
    }

    // 3. Battery & Thermal + Background restriction
    val batIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    val level = batIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
    val scale = batIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
    val tempTenths = batIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 300) ?: 300
    val tempC = tempTenths / 10.0
    val batPct = if (level >= 0 && scale > 0) (level * 100 / scale) else -1
    val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    val batteryUnrestricted = pm.isIgnoringBatteryOptimizations(context.packageName)

    if (tempC >= 43.0) {
      addIssue(
        "thermal_hot", "Thermals", "critical",
        "Phone temperature warm (${"%.1f".format(tempC)}°C)",
        "Device is running hot. Pause heavy apps or AI loops briefly to cool down.",
        false, "battery"
      )
    } else if (batPct in 0..14) {
      addIssue(
        "battery_low", "Battery", "warn",
        "Low battery ($batPct%)",
        "Consider charging soon or switching wake-word off to save power.",
        false, "battery"
      )
    } else {
      addIssue(
        "battery_ok", "Battery", "ok",
        "Battery $batPct% (${"%.1f".format(tempC)}°C)",
        if (batteryUnrestricted) "Unrestricted background execution enabled." else "Battery optimization may sleep Jarvis when screen is off.",
        !batteryUnrestricted, if (!batteryUnrestricted) "battery" else null
      )
    }

    if (!batteryUnrestricted) {
      addIssue(
        "battery_opt", "Always-Awake", "warn",
        "Battery optimization restricts background",
        "Set Battery to Unrestricted so Android doesn't pause Jarvis while locked.",
        false, "battery"
      )
    }

    // 4. Network & DNS
    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
    val airplaneOn = Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0
    val dnsOk = if (caps != null) {
      try {
        InetAddress.getByName("google.com")
        true
      } catch (_: Throwable) {
        false
      }
    } else false

    when {
      airplaneOn -> addIssue(
        "net_airplane", "Network", "warn",
        "Airplane mode is ON",
        "Offline mode active: local wake-word, speech, and offline AI still work.",
        false, "airplane"
      )
      caps == null -> addIssue(
        "net_offline", "Network", "critical",
        "No network connection",
        "Neither Wi-Fi nor cellular data is active. Open Wi-Fi settings to reconnect.",
        false, "wifi"
      )
      !dnsOk -> addIssue(
        "net_dns", "Network", "critical",
        "Connected but internet/DNS failed",
        "Network interface is up, but DNS lookup failed (captive portal or router issue).",
        false, "wifi"
      )
      else -> addIssue(
        "net_ok", "Network", "ok",
        "Internet & DNS verified",
        "Live connectivity and DNS resolution are working normally.",
        false
      )
    }

    // 5. Audio & Permissions
    val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    val mediaVol = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
    if (mediaVol == 0) {
      addIssue(
        "audio_muted", "Audio", "warn",
        "Media volume is 0 (muted)",
        "Jarvis voice responses won't be heard until volume is raised.",
        true, "volume"
      )
    }

    val micOk = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    if (!micOk) {
      addIssue(
        "mic_missing", "Permissions", "critical",
        "Microphone permission missing",
        "Grant Microphone permission so Jarvis can hear voice commands.",
        false, "app_info"
      )
    }

    if (!JarvisAccessibilityService.isEnabled()) {
      addIssue(
        "acc_missing", "Permissions", "warn",
        "Accessibility phone control disabled",
        "Enable JARVIS Phone Control in Accessibility settings for screen reading, taps, and system navigation.",
        false, "accessibility"
      )
    }

    val criticalCount = issues.count { it["severity"] == "critical" }
    val warnCount = issues.count { it["severity"] == "warn" }
    val healthScore = (100 - criticalCount * 22 - warnCount * 8).coerceIn(10, 100)

    val spokenSummary = buildString {
      append("System scan complete. Overall health score is $healthScore percent. ")
      val problems = issues.filter { it["severity"] != "ok" }
      if (problems.isEmpty()) {
        append("Everything looks clean and running smoothly.")
      } else {
        append("I detected ${problems.size} issue${if (problems.size == 1) "" else "s"}: ")
        append(problems.take(3).joinToString(". ") { it["title"].toString() })
        append(".")
      }
    }

    return mapOf(
      "healthScore" to healthScore,
      "freeStorageGb" to ((freeStorageGb * 10.0).roundToInt() / 10.0),
      "totalStorageGb" to ((totalStorageGb * 10.0).roundToInt() / 10.0),
      "availRamMb" to availRamMb,
      "batteryPercent" to batPct,
      "temperatureC" to tempC,
      "cacheMb" to cacheMb,
      "issues" to issues,
      "summary" to spokenSummary
    )
  }

  fun autoResolveIssues(context: Context): Map<String, Any?> {
    val fixed = mutableListOf<String>()
    val needsManual = mutableListOf<String>()

    // 1. Clear temporary app caches
    val freedBytes = clearDirContents(context.cacheDir) +
      (context.codeCacheDir?.let { clearDirContents(it) } ?: 0L)
    val freedMb = (freedBytes / (1024.0 * 1024.0))
    if (freedBytes > 1024) {
      fixed.add("Cleared ${"%.1f".format(freedMb)} MB of temporary cache")
    }

    // 2. Trim Java heap / GC
    System.gc()
    fixed.add("Ran memory cleanup")

    // 3. Restore muted media volume so Jarvis can answer audibly
    val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
    val curVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
    if (curVol == 0 && maxVol > 0) {
      am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
      am.setStreamVolume(AudioManager.STREAM_MUSIC, (maxVol * 0.45).toInt().coerceAtLeast(1), 0)
      fixed.add("Unmuted media volume to 45%")
    }

    // 4. Restart background service if Always-Awake is configured on
    val cfg = JarvisPrefs.getConfig(context)
    val micOk = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    if (cfg.alwaysAwake && micOk && !JarvisEventBus.isServiceRunning && !JarvisPrefs.shouldBlockAutoStart(context)) {
      if (JarvisForegroundService.start(context)) {
        fixed.add("Restarted Always-Awake background listener")
      }
    }

    // 5. Check things Android blocks programmatic fixing for and guide/open if needed
    val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    if (!pm.isIgnoringBatteryOptimizations(context.packageName)) {
      needsManual.add("Battery optimization is still restricting background mode")
    }
    if (!JarvisAccessibilityService.isEnabled()) {
      needsManual.add("Accessibility phone control is turned off")
    }

    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
    val dnsOk = if (caps != null) {
      try {
        InetAddress.getByName("google.com")
        true
      } catch (_: Throwable) {
        false
      }
    } else false

    if (caps == null || !dnsOk) {
      needsManual.add("Internet connection is offline or DNS unreachable")
      JarvisDeviceActions.openSettingsPanel(context, "wifi")
    }

    val diagAfter = runFullDiagnostics(context)
    val summary = buildString {
      append("Auto-repair finished. ")
      if (fixed.isNotEmpty()) {
        append(fixed.joinToString(", "))
        append(". ")
      }
      if (needsManual.isNotEmpty()) {
        append("Remaining item${if (needsManual.size == 1) "" else "s"} requiring your tap: ")
        append(needsManual.joinToString(", "))
        append(".")
      } else {
        append("All checks look good.")
      }
    }

    return mapOf(
      "fixed" to fixed,
      "needsManual" to needsManual,
      "healthScore" to diagAfter["healthScore"],
      "summary" to summary
    )
  }

  private fun dirSize(dir: File?): Long {
    if (dir == null || !dir.exists()) return 0L
    var total = 0L
    dir.listFiles()?.forEach { f ->
      total += if (f.isDirectory) dirSize(f) else f.length()
    }
    return total
  }

  private fun clearDirContents(dir: File?): Long {
    if (dir == null || !dir.exists()) return 0L
    var freed = 0L
    dir.listFiles()?.forEach { f ->
      if (f.isDirectory) {
        freed += clearDirContents(f)
        f.delete()
      } else {
        val len = f.length()
        if (f.delete()) freed += len
      }
    }
    return freed
  }
}
