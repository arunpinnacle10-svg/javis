package expo.modules.jarviscore

import android.Manifest
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.app.NotificationManager
import android.app.SearchManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.media.session.MediaSessionManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.SystemClock
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class NewsArticle(
  val title: String,
  val source: String,
  val summary: String,
  val url: String,
  val publishedAt: String
)

object JarvisDeviceActions {
  @Volatile
  private var torchOn = false

  fun openApp(context: Context, query: String): Pair<Boolean, String> {
    val q = query.trim().lowercase()
    if (q.isEmpty()) return false to "No app name specified."

    val aliasMap = mapOf(
      "yt" to "youtube",
      "wa" to "whatsapp",
      "ig" to "instagram",
      "fb" to "facebook",
      "chrome" to "chrome",
      "browser" to "chrome",
      "camera" to "camera",
      "photos" to "photos",
      "gallery" to "gallery",
      "phone" to "phone",
      "dialer" to "phone",
      "messages" to "messages",
      "sms" to "messages",
      "settings" to "settings",
      "play store" to "play store",
      "maps" to "maps",
      "gmail" to "gmail",
      "calculator" to "calculator",
      "clock" to "clock"
    )
    val searchKey = aliasMap[q] ?: q

    val pm = context.packageManager
    val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    val apps = pm.queryIntentActivities(launcherIntent, 0)

    val exact = apps.firstOrNull {
      it.loadLabel(pm).toString().lowercase() == searchKey
    }
    val startsWith = apps.firstOrNull {
      it.loadLabel(pm).toString().lowercase().startsWith(searchKey)
    }
    val contains = apps.firstOrNull {
      val label = it.loadLabel(pm).toString().lowercase()
      val pkg = it.activityInfo.packageName.lowercase()
      label.contains(searchKey) || pkg.contains(searchKey.replace(" ", ""))
    }

    val chosen = exact ?: startsWith ?: contains
    if (chosen != null) {
      val pkg = chosen.activityInfo.packageName
      val launch = pm.getLaunchIntentForPackage(pkg)?.apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
      }
      if (launch != null) {
        context.startActivity(launch)
        val label = chosen.loadLabel(pm).toString()
        return true to "On it — opening $label."
      }
    }
    return false to "I could not find an installed app matching \"$query\"."
  }

  fun listInstalledAppNames(context: Context): List<String> {
    val pm = context.packageManager
    val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    return pm.queryIntentActivities(launcherIntent, 0)
      .map { it.loadLabel(pm).toString() }
      .distinct()
      .sorted()
  }

  fun toggleFlashlight(context: Context, enable: Boolean? = null): Pair<Boolean, String> {
    return try {
      val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
      val camId = cm.cameraIdList.firstOrNull { id ->
        cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
      } ?: return false to "No flashlight hardware found on this device."
      val target = enable ?: !torchOn
      cm.setTorchMode(camId, target)
      torchOn = target
      true to if (target) "Got it — flashlight's on." else "Flashlight's back off."
    } catch (e: Throwable) {
      false to "Unable to control flashlight: ${e.message}"
    }
  }

  fun blinkFlashlight(context: Context, sos: Boolean = false, blinks: Int = 4): Pair<Boolean, String> {
    return try {
      val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
      val camId = cm.cameraIdList.firstOrNull { id ->
        cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
      } ?: return false to "No flashlight hardware found."

      Thread {
        try {
          val pattern = if (sos) {
            listOf(160L, 120L, 160L, 120L, 160L, 260L, 420L, 140L, 420L, 140L, 420L, 260L, 160L, 120L, 160L, 120L, 160L)
          } else {
            List(blinks.coerceIn(2, 10) * 2) { 180L }
          }
          var on = true
          for (duration in pattern) {
            cm.setTorchMode(camId, on)
            torchOn = on
            Thread.sleep(duration)
            on = !on
          }
          cm.setTorchMode(camId, false)
          torchOn = false
        } catch (_: Throwable) {
        }
      }.start()
      true to if (sos) "Flashing SOS light signal now." else "Blinking flashlight now."
    } catch (e: Throwable) {
      false to "Flashlight signal failed: ${e.message}"
    }
  }

  fun controlVolume(context: Context, action: String, percent: Int? = null): Pair<Boolean, String> {
    return try {
      val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
      val stream = AudioManager.STREAM_MUSIC
      val max = am.getStreamMaxVolume(stream)
      val current = am.getStreamVolume(stream)
      when (action.lowercase()) {
        "up" -> {
          am.adjustStreamVolume(stream, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
          true to "Volume turned up."
        }
        "down" -> {
          am.adjustStreamVolume(stream, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
          true to "Volume turned down."
        }
        "mute" -> {
          am.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
          true to "Audio muted."
        }
        "unmute" -> {
          am.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
          true to "Audio unmuted."
        }
        "set" -> {
          val p = (percent ?: 50).coerceIn(0, 100)
          val vol = (max * (p / 100.0)).toInt().coerceIn(0, max)
          am.setStreamVolume(stream, vol, AudioManager.FLAG_SHOW_UI)
          true to "Media volume set to $p percent."
        }
        else -> {
          val pct = ((current.toFloat() / max.coerceAtLeast(1)) * 100).toInt()
          true to "Media volume is currently at $pct percent."
        }
      }
    } catch (e: Throwable) {
      false to "Volume control failed: ${e.message}"
    }
  }

  @SuppressLint("MissingPermission")
  fun callTarget(context: Context, target: String, direct: Boolean = true): Pair<Boolean, String> {
    val clean = target.trim()
    if (clean.isEmpty()) return false to "Tell me who you'd like to call."

    var phoneNumber = clean.filter { it.isDigit() || it == '+' }
    var displayName = clean

    if (phoneNumber.length < 3) {
      val resolved = findContactPhone(context, clean)
      if (resolved != null) {
        displayName = resolved.first
        phoneNumber = resolved.second
      } else {
        return false to "I couldn't find a phone number for \"$clean\" in your contacts."
      }
    }

    val hasCallPerm = ContextCompat.checkSelfPermission(
      context,
      Manifest.permission.CALL_PHONE
    ) == PackageManager.PERMISSION_GRANTED

    val action = if (direct && hasCallPerm) Intent.ACTION_CALL else Intent.ACTION_DIAL
    val intent = Intent(action, Uri.parse("tel:${Uri.encode(phoneNumber)}")).apply {
      addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    return try {
      context.startActivity(intent)
      if (action == Intent.ACTION_CALL) {
        true to "Calling $displayName now."
      } else {
        true to "Opening the dialer for $displayName."
      }
    } catch (e: Throwable) {
      false to "Call failed: ${e.message}"
    }
  }

  private fun findContactPhone(context: Context, query: String): Pair<String, String>? {
    if (ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.READ_CONTACTS
      ) != PackageManager.PERMISSION_GRANTED
    ) {
      return null
    }
    return try {
      val cursor = context.contentResolver.query(
        ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
        arrayOf(
          ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
          ContactsContract.CommonDataKinds.Phone.NUMBER
        ),
        "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?",
        arrayOf("%$query%"),
        null
      )
      cursor?.use {
        if (it.moveToFirst()) {
          val name = it.getString(0) ?: query
          val num = it.getString(1) ?: ""
          if (num.isNotBlank()) return name to num
        }
      }
      null
    } catch (_: Throwable) {
      null
    }
  }

  fun sendMessageApp(context: Context, recipient: String, text: String, app: String = "sms"): Pair<Boolean, String> {
    return try {
      if (app.lowercase().contains("whatsapp")) {
        val number = if (recipient.any { it.isDigit() }) {
          recipient.filter { it.isDigit() }
        } else {
          findContactPhone(context, recipient)?.second?.filter { it.isDigit() } ?: ""
        }
        val uri = if (number.isNotEmpty()) {
          Uri.parse("https://wa.me/$number?text=${URLEncoder.encode(text, "UTF-8")}")
        } else {
          Uri.parse("whatsapp://send?text=${URLEncoder.encode(text, "UTF-8")}")
        }
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
          addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        true to "WhatsApp message draft opened."
      } else {
        val number = if (recipient.any { it.isDigit() }) {
          recipient
        } else {
          findContactPhone(context, recipient)?.second ?: recipient
        }
        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(number)}")).apply {
          putExtra("sms_body", text)
          addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        true to "SMS draft opened for $recipient."
      }
    } catch (e: Throwable) {
      false to "Could not launch messaging: ${e.message}"
    }
  }

  fun setAlarm(context: Context, hour: Int, minute: Int, label: String = "Jarvis Alarm"): Pair<Boolean, String> {
    return try {
      val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
        putExtra(AlarmClock.EXTRA_HOUR, hour.coerceIn(0, 23))
        putExtra(AlarmClock.EXTRA_MINUTES, minute.coerceIn(0, 59))
        putExtra(AlarmClock.EXTRA_MESSAGE, label)
        putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
      context.startActivity(intent)
      true to "Alarm set for %02d:%02d.".format(hour.coerceIn(0, 23), minute.coerceIn(0, 59))
    } catch (e: Throwable) {
      false to "Could not set alarm: ${e.message}"
    }
  }

  fun setTimer(context: Context, seconds: Int, label: String = "Jarvis Timer"): Pair<Boolean, String> {
    return try {
      val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
        putExtra(AlarmClock.EXTRA_LENGTH, seconds.coerceAtLeast(1))
        putExtra(AlarmClock.EXTRA_MESSAGE, label)
        putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
      context.startActivity(intent)
      true to "Timer started for $seconds seconds."
    } catch (e: Throwable) {
      false to "Could not set timer: ${e.message}"
    }
  }

  fun openSettingsPanel(context: Context, panel: String): Pair<Boolean, String> {
    val action = when (panel.lowercase()) {
      "wifi" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Settings.Panel.ACTION_INTERNET_CONNECTIVITY else Settings.ACTION_WIFI_SETTINGS
      "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
      "display" -> Settings.ACTION_DISPLAY_SETTINGS
      "sound", "volume" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Settings.Panel.ACTION_VOLUME else Settings.ACTION_SOUND_SETTINGS
      "battery" -> Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS
      "storage" -> Settings.ACTION_INTERNAL_STORAGE_SETTINGS
      "accessibility" -> Settings.ACTION_ACCESSIBILITY_SETTINGS
      "notifications" -> Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS
      "assistant" -> Settings.ACTION_VOICE_INPUT_SETTINGS
      "location" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
      "airplane" -> Settings.ACTION_AIRPLANE_MODE_SETTINGS
      "overlay" -> Settings.ACTION_MANAGE_OVERLAY_PERMISSION
      "app_info" -> Settings.ACTION_APPLICATION_DETAILS_SETTINGS
      "tts_install" -> "com.android.settings.TTS_SETTINGS"
      "write_settings" -> Settings.ACTION_MANAGE_WRITE_SETTINGS
      "dnd" -> Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS
      else -> Settings.ACTION_SETTINGS
    }
    if (panel.lowercase() == "tts_install") {
      try {
        val installIntent = Intent(android.speech.tts.TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA).apply {
          addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(installIntent)
        return true to "Opened TTS voice data installer."
      } catch (_: Throwable) {
      }
    }
    return try {
      val intent = Intent(action).apply {
        if (action == Settings.ACTION_MANAGE_OVERLAY_PERMISSION ||
          action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS ||
          action == Settings.ACTION_MANAGE_WRITE_SETTINGS
        ) {
          data = Uri.parse("package:${context.packageName}")
        }
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
      context.startActivity(intent)
      true to "Opened $panel settings."
    } catch (_: Throwable) {
      val fallback = Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      context.startActivity(fallback)
      true to "Opened device settings."
    }
  }

  fun openUrl(context: Context, url: String): Pair<Boolean, String> {
    return try {
      val normalized = if (url.startsWith("http://") || url.startsWith("https://")) url else "https://$url"
      val intent = Intent(Intent.ACTION_VIEW, Uri.parse(normalized)).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
      context.startActivity(intent)
      true to "Opening $normalized."
    } catch (e: Throwable) {
      false to "Failed to open URL: ${e.message}"
    }
  }

  fun webSearch(context: Context, query: String): Pair<Boolean, String> {
    val encoded = URLEncoder.encode(query, "UTF-8")
    return openUrl(context, "https://www.google.com/search?q=$encoded")
  }

  fun isDeviceLocked(context: Context): Boolean {
    return try {
      val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager ?: return false
      km.isKeyguardLocked
    } catch (_: Throwable) {
      false
    }
  }

  private fun hasInternetConnection(context: Context): Boolean {
    return try {
      val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
      val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
      caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    } catch (_: Throwable) {
      false
    }
  }

  private fun isPackageInstalled(context: Context, packageName: String): Boolean {
    return try {
      context.packageManager.getPackageInfo(packageName, 0)
      true
    } catch (_: Throwable) {
      false
    }
  }

  fun playYouTube(context: Context, query: String): Pair<Boolean, String> {
    val clean = query.trim()
    if (isDeviceLocked(context)) {
      return false to "Please unlock your phone first to open YouTube${if (clean.isNotEmpty()) " for \"$clean\"" else ""}, or say \"play online radio\" to listen hands-free while locked."
    }
    if (clean.isNotEmpty() && isPackageInstalled(context, "com.google.android.youtube")) {
      try {
        val intent = Intent(Intent.ACTION_SEARCH).apply {
          setPackage("com.google.android.youtube")
          putExtra("query", clean)
          addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (intent.resolveActivity(context.packageManager) != null) {
          context.startActivity(intent)
          return true to "Opening YouTube for \"$clean\"."
        }
      } catch (_: Throwable) {
      }
    }
    val encoded = URLEncoder.encode(clean, "UTF-8")
    return openUrl(context, "https://www.youtube.com/results?search_query=$encoded")
  }

  fun controlMedia(
    context: Context,
    action: String,
    query: String = "",
    platform: String = ""
  ): Pair<Boolean, String> {
    val op = action.trim().lowercase()
    val rawSongQuery = query.trim()
    val (resolvedPlatform, cleanSong) = extractPlatformAndQuery(rawSongQuery, platform)

    if (op == "play_song" || op == "search_play" || (op == "play" && cleanSong.isNotEmpty())) {
      return playSongOrStream(context, cleanSong, rawSongQuery, resolvedPlatform)
    }

    // 1. Control JARVIS's own background/offline/radio player when active (works even when locked)
    if (JarvisMusicPlayer.hasActiveMedia()) {
      return when (op) {
        "next", "change", "skip" -> JarvisMusicPlayer.next(context)
        "previous", "prev", "back" -> JarvisMusicPlayer.previous(context)
        "pause" -> JarvisMusicPlayer.pause()
        "stop" -> JarvisMusicPlayer.stop()
        else -> JarvisMusicPlayer.resume(context)
      }
    }

    // 2. Direct MediaController transport controls for Spotify/YT Music when Notification Listener is active (works locked)
    if (JarvisNotificationService.isEnabled()) {
      try {
        val msm = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
        val comp = ComponentName(context, JarvisNotificationService::class.java)
        val controllers = msm.getActiveSessions(comp)
        val active = controllers.firstOrNull()
        if (active != null) {
          val tc = active.transportControls
          var usedSession = false
          when (op) {
            "next", "change", "skip" -> {
              tc.skipToNext()
              usedSession = true
            }
            "previous", "prev", "back" -> {
              tc.skipToPrevious()
              usedSession = true
            }
            "pause" -> {
              tc.pause()
              usedSession = true
            }
            "stop" -> {
              tc.stop()
              usedSession = true
            }
            "play", "resume" -> {
              tc.play()
              usedSession = true
            }
          }
          if (usedSession) {
            return true to when (op) {
              "next", "change", "skip" -> "Changed to the next track."
              "previous", "prev", "back" -> "Switched back to the previous track."
              "pause" -> "Paused your music."
              "stop" -> "Stopped music playback."
              else -> "Resumed playback."
            }
          }
        }
      } catch (_: Throwable) {
      }
    }

    // 3. When idle and user says "play music" / "resume", start in-service offline tracks or live online radio (works locked)
    val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    if ((op == "play" || op == "resume") && !am.isMusicActive) {
      val localStarted = JarvisMusicPlayer.playLocal(context, "")
      if (localStarted != null) return localStarted

      if (hasInternetConnection(context)) {
        val radioStarted = JarvisMusicPlayer.playOnlineRadio(context, "top hits")
        if (radioStarted.first) return radioStarted
      }
    }

    // 4. Fallback to Android hardware media key dispatch
    val keyCode = when (op) {
      "next", "change", "skip" -> KeyEvent.KEYCODE_MEDIA_NEXT
      "previous", "prev", "back" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
      "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
      "stop" -> KeyEvent.KEYCODE_MEDIA_STOP
      else -> KeyEvent.KEYCODE_MEDIA_PLAY
    }

    return try {
      val now = SystemClock.uptimeMillis()
      am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
      am.dispatchMediaKeyEvent(KeyEvent(now, now + 10L, KeyEvent.ACTION_UP, keyCode, 0))
      true to when (op) {
        "next", "change", "skip" -> "Changed to the next song."
        "previous", "prev", "back" -> "Switched to the previous song."
        "pause" -> "Music paused."
        "stop" -> "Music stopped."
        else -> "Sent play signal to your music player."
      }
    } catch (e: Throwable) {
      false to "Could not control media playback: ${e.message}"
    }
  }

  private fun extractPlatformAndQuery(rawQuery: String, explicitPlatform: String): Pair<String, String> {
    var platform = explicitPlatform.trim().lowercase()
    var song = rawQuery.trim()
    val lower = song.lowercase()

    if (platform.isBlank()) {
      platform = when {
        Regex("\\bspotify\\b").containsMatchIn(lower) -> "spotify"
        Regex("\\b(youtube music|yt music)\\b").containsMatchIn(lower) -> "youtube_music"
        Regex("\\byoutube\\b").containsMatchIn(lower) -> "youtube"
        Regex("\\b(radio|fm|station|lofi|stream|streaming)\\b").containsMatchIn(lower) -> "radio"
        else -> ""
      }
    }

    song = song
      .replace(Regex("(?i)\\b(on|in|from|via)\\s+(spotify|youtube music|yt music|youtube)\\b"), " ")
      .replace(Regex("(?i)\\b(spotify|youtube music|yt music|youtube)\\b"), " ")
      .replace(Regex("\\s+"), " ")
      .trim()

    return platform to song
  }

  private fun playSongOrStream(
    context: Context,
    songQuery: String,
    rawQuery: String,
    platform: String
  ): Pair<Boolean, String> {
    val clean = songQuery.trim()
    return when (platform) {
      "radio" -> JarvisMusicPlayer.playOnlineRadio(context, clean.ifBlank { "top hits" })
      "youtube" -> playYouTube(context, clean)
      "spotify" -> launchExternalMusicApp(context, clean, "com.spotify.music", "Spotify")
      "youtube_music" -> launchExternalMusicApp(
        context,
        clean,
        "com.google.android.apps.youtube.music",
        "YouTube Music"
      )
      else -> {
        // 1. Prefer offline local tracks inside JARVIS background MediaPlayer (works locked)
        val localMatch = JarvisMusicPlayer.playLocal(context, clean)
        if (localMatch != null) return localMatch

        // 2. If user asked for online playback without naming Spotify/YouTube, stream open HTTPS radio (works locked)
        if (rawQuery.contains("online", ignoreCase = true) || clean.isBlank()) {
          return JarvisMusicPlayer.playOnlineRadio(context, clean.ifBlank { "top hits" })
        }

        // 3. Otherwise play via installed music apps (requires screen unlocked)
        if (isDeviceLocked(context)) {
          return false to "I couldn't find \"$clean\" in your phone's local music. Say \"play radio <genre>\" for online music while locked, or unlock your phone to open it on Spotify or YouTube."
        }
        tryExternalPlayers(context, clean)
      }
    }
  }

  private fun launchExternalMusicApp(
    context: Context,
    query: String,
    packageName: String,
    appLabel: String
  ): Pair<Boolean, String> {
    if (isDeviceLocked(context)) {
      return false to "Unlock your phone first to play \"$query\" on $appLabel, or say \"play online radio\" to stream hands-free while locked."
    }
    if (!isPackageInstalled(context, packageName)) {
      return if (packageName == "com.google.android.apps.youtube.music") {
        val encoded = URLEncoder.encode(query, "UTF-8")
        openUrl(context, "https://music.youtube.com/search?q=$encoded")
        true to "Opening \"$query\" on YouTube Music web."
      } else {
        false to "$appLabel isn't installed on this phone."
      }
    }

    try {
      val searchIntent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
        setPackage(packageName)
        putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/audio")
        putExtra(SearchManager.QUERY, query)
        putExtra(MediaStore.EXTRA_MEDIA_TITLE, query)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
      if (searchIntent.resolveActivity(context.packageManager) != null) {
        context.startActivity(searchIntent)
        return true to "Opening \"$query\" in $appLabel."
      }
    } catch (_: Throwable) {
    }

    if (packageName == "com.spotify.music") {
      try {
        val deepLink = Intent(
          Intent.ACTION_VIEW,
          Uri.parse("spotify:search:${Uri.encode(query)}")
        ).apply {
          setPackage(packageName)
          addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (deepLink.resolveActivity(context.packageManager) != null) {
          context.startActivity(deepLink)
          return true to "Searching \"$query\" in Spotify."
        }
      } catch (_: Throwable) {
      }
    }

    return openApp(context, appLabel)
  }

  private fun tryExternalPlayers(context: Context, songQuery: String): Pair<Boolean, String> {
    for ((pkg, label) in listOf(
      "com.spotify.music" to "Spotify",
      "com.google.android.apps.youtube.music" to "YouTube Music"
    )) {
      if (isPackageInstalled(context, pkg)) {
        val res = launchExternalMusicApp(context, songQuery, pkg, label)
        if (res.first) return res
      }
    }

    try {
      val searchIntent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
        putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/audio")
        putExtra(SearchManager.QUERY, songQuery)
        putExtra(MediaStore.EXTRA_MEDIA_TITLE, songQuery)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
      if (searchIntent.resolveActivity(context.packageManager) != null) {
        context.startActivity(searchIntent)
        return true to "Playing \"$songQuery\" in your music app."
      }
    } catch (_: Throwable) {
    }

    val encoded = URLEncoder.encode(songQuery, "UTF-8")
    openUrl(context, "https://music.youtube.com/search?q=$encoded")
    return true to "Searching \"$songQuery\" on YouTube Music."
  }

  fun controlBrightness(context: Context, action: String, percent: Int? = null): Pair<Boolean, String> {
    if (!Settings.System.canWrite(context)) {
      openSettingsPanel(context, "write_settings")
      return false to "Please allow Modify System Settings for Jarvis to change screen brightness."
    }
    return try {
      val cr = context.contentResolver
      Settings.System.putInt(
        cr,
        Settings.System.SCREEN_BRIGHTNESS_MODE,
        Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
      )
      val cur = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, 128).coerceIn(10, 255)
      val nextVal = when (action.lowercase()) {
        "max", "full" -> 255
        "min", "low" -> 20
        "up" -> (cur + 55).coerceIn(15, 255)
        "down" -> (cur - 55).coerceIn(15, 255)
        "set" -> {
          val p = (percent ?: 50).coerceIn(5, 100)
          ((p / 100.0) * 255.0).toInt().coerceIn(15, 255)
        }
        else -> cur
      }
      Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, nextVal)
      val pct = ((nextVal * 100.0) / 255.0).toInt().coerceIn(1, 100)
      true to "Screen brightness set to $pct percent."
    } catch (e: Throwable) {
      false to "Could not change brightness: ${e.message}"
    }
  }

  fun controlDoNotDisturb(context: Context, enable: Boolean): Pair<Boolean, String> {
    val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    if (!nm.isNotificationPolicyAccessGranted) {
      openSettingsPanel(context, "dnd")
      return false to "Please grant Do Not Disturb access to Jarvis so I can toggle DND for you."
    }
    return try {
      nm.setInterruptionFilter(
        if (enable) NotificationManager.INTERRUPTION_FILTER_PRIORITY else NotificationManager.INTERRUPTION_FILTER_ALL
      )
      true to if (enable) "Do Not Disturb turned on." else "Do Not Disturb turned off."
    } catch (e: Throwable) {
      false to "Do Not Disturb failed: ${e.message}"
    }
  }

  fun fetchWebSummary(query: String): String? {
    val clean = query.trim()
    if (clean.isEmpty()) return null
    try {
      val ddgUrl = "https://api.duckduckgo.com/?q=${URLEncoder.encode(clean, "UTF-8")}&format=json&no_html=1&skip_disambig=1"
      val conn = (URL(ddgUrl).openConnection() as HttpURLConnection).apply {
        connectTimeout = 5000
        readTimeout = 5000
        setRequestProperty("User-Agent", "JarvisMobileAssistant/1.0")
      }
      val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
      conn.disconnect()
      val json = JSONObject(body)
      val abs = json.optString("AbstractText").trim()
      if (abs.isNotEmpty()) return abs.take(420)
      val answer = json.optString("Answer").trim()
      if (answer.isNotEmpty()) return answer.take(420)
    } catch (_: Throwable) {
    }

    return try {
      val wikiSlug = URLEncoder.encode(clean.replace(" ", "_"), "UTF-8")
      val wikiUrl = "https://en.wikipedia.org/api/rest_v1/page/summary/$wikiSlug"
      val conn = (URL(wikiUrl).openConnection() as HttpURLConnection).apply {
        connectTimeout = 5000
        readTimeout = 5000
        setRequestProperty("User-Agent", "JarvisMobileAssistant/1.0")
      }
      if (conn.responseCode in 200..299) {
        val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        conn.disconnect()
        JSONObject(body).optString("extract").trim().take(420).ifBlank { null }
      } else {
        conn.disconnect()
        null
      }
    } catch (_: Throwable) {
      null
    }
  }

  fun getDeviceStatus(context: Context): Map<String, Any?> {
    val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
    val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
    val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
    val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
      status == BatteryManager.BATTERY_STATUS_FULL
    val pct = if (level >= 0 && scale > 0) (level * 100 / scale) else -1

    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    val caps = cm.getNetworkCapabilities(cm.activeNetwork)
    val networkType = when {
      caps == null -> "Offline"
      caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
      caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Mobile Data"
      else -> "Connected"
    }

    val timeStr = SimpleDateFormat("EEEE, MMM d, h:mm a", Locale.getDefault()).format(Date())
    return mapOf(
      "batteryPercent" to pct,
      "isCharging" to isCharging,
      "network" to networkType,
      "dateTime" to timeStr,
      "torchOn" to torchOn,
      "accessibilityConnected" to JarvisAccessibilityService.isEnabled(),
      "notificationsConnected" to JarvisNotificationService.isEnabled()
    )
  }

  fun fetchNews(category: String = "general", limit: Int = 6): List<NewsArticle> {
    val feedUrl = when (category.lowercase()) {
      "tech", "technology" -> "https://techcrunch.com/feed/"
      "world" -> "https://feeds.bbci.co.uk/news/world/rss.xml"
      "business" -> "https://feeds.bbci.co.uk/news/business/rss.xml"
      "science" -> "https://feeds.bbci.co.uk/news/science_and_environment/rss.xml"
      "india" -> "https://news.google.com/rss?hl=en-IN&gl=IN&ceid=IN:en"
      "tamil" -> "https://news.google.com/rss?hl=ta&gl=IN&ceid=IN:ta"
      else -> "https://feeds.bbci.co.uk/news/rss.xml"
    }
    return fetchRssFeed(feedUrl, category, limit)
  }

  private fun fetchRssFeed(urlStr: String, sourceLabel: String, limit: Int): List<NewsArticle> {
    val results = mutableListOf<NewsArticle>()
    try {
      val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
        connectTimeout = 8000
        readTimeout = 8000
        setRequestProperty("User-Agent", "Mozilla/5.0 JarvisMobileAssistant/1.0")
      }
      val xml = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
      conn.disconnect()

      val factory = XmlPullParserFactory.newInstance()
      factory.isNamespaceAware = false
      val parser = factory.newPullParser()
      parser.setInput(StringReader(xml))

      var inItem = false
      var title = ""
      var desc = ""
      var link = ""
      var pubDate = ""
      var source = sourceLabel.replaceFirstChar { it.uppercase() }
      var currentTag = ""

      var eventType = parser.eventType
      while (eventType != XmlPullParser.END_DOCUMENT && results.size < limit) {
        when (eventType) {
          XmlPullParser.START_TAG -> {
            currentTag = parser.name.lowercase()
            if (currentTag == "item" || currentTag == "entry") {
              inItem = true
              title = ""
              desc = ""
              link = ""
              pubDate = ""
            } else if (inItem && currentTag == "link") {
              val href = parser.getAttributeValue(null, "href")
              if (!href.isNullOrBlank()) link = href
            }
          }
          XmlPullParser.TEXT -> {
            if (inItem) {
              val txt = parser.text ?: ""
              when (currentTag) {
                "title" -> title += txt
                "description", "summary" -> desc += txt
                "link" -> if (link.isBlank()) link += txt
                "pubdate", "published", "updated" -> pubDate += txt
                "source" -> if (txt.isNotBlank()) source = txt
              }
            }
          }
          XmlPullParser.END_TAG -> {
            val endName = parser.name.lowercase()
            if (inItem && (endName == "item" || endName == "entry")) {
              val cleanTitle = stripHtml(title).trim()
              val cleanDesc = stripHtml(desc).trim().take(220)
              if (cleanTitle.isNotEmpty()) {
                results.add(
                  NewsArticle(
                    title = cleanTitle,
                    source = source.trim(),
                    summary = cleanDesc,
                    url = link.trim(),
                    publishedAt = pubDate.trim()
                  )
                )
              }
              inItem = false
            }
            currentTag = ""
          }
        }
        eventType = parser.next()
      }
    } catch (_: Throwable) {
    }
    return results
  }

  private fun stripHtml(raw: String): String =
    raw.replace(Regex("<[^>]*>"), " ")
      .replace("&amp;", "&")
      .replace("&quot;", "\"")
      .replace("&#39;", "'")
      .replace("&lt;", "<")
      .replace("&gt;", ">")
      .replace("&nbsp;", " ")
      .replace(Regex("\\s+"), " ")
}
