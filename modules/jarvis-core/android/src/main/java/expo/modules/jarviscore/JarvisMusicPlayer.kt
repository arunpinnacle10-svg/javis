package expo.modules.jarviscore

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.ContextCompat
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * In-service background music & live HTTPS radio player so JARVIS can start, pause,
 * skip, and resume offline audio or open online radio stations even when the screen is locked.
 */
object JarvisMusicPlayer {
  private const val TAG = "JarvisMusic"
  private val RADIO_MIRRORS = listOf(
    "https://de1.api.radio-browser.info",
    "https://nl1.api.radio-browser.info",
    "https://all.api.radio-browser.info"
  )

  data class AudioTrack(
    val title: String,
    val subtitle: String,
    val uri: Uri,
    val isRemoteStream: Boolean = false
  )

  private val stateLock = Any()
  private var mediaPlayer: MediaPlayer? = null
  private val queue = mutableListOf<AudioTrack>()
  private var queueIndex = -1
  private var mediaFocusRequest: AudioFocusRequest? = null
  private var audioManagerRef: AudioManager? = null

  @Volatile private var userPaused = false
  @Volatile private var pausedForVoice = false
  @Volatile private var playbackTouchedDuringVoice = false

  fun hasAudioPermission(context: Context): Boolean {
    val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      Manifest.permission.READ_MEDIA_AUDIO
    } else {
      Manifest.permission.READ_EXTERNAL_STORAGE
    }
    return ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
  }

  fun hasActiveMedia(): Boolean = synchronized(stateLock) {
    mediaPlayer != null && queue.isNotEmpty() && queueIndex in queue.indices
  }

  fun isPlayingNow(): Boolean = synchronized(stateLock) {
    try {
      mediaPlayer?.isPlaying == true
    } catch (_: Throwable) {
      false
    }
  }

  /**
   * Queries on-device audio files and plays matching tracks in the background (works locked).
   * Returns null if no local matching track is found or audio permission is missing.
   */
  fun playLocal(context: Context, query: String): Pair<Boolean, String>? {
    if (!hasAudioPermission(context)) return null
    val tracks = queryLocalTracks(context, query)
    if (tracks.isEmpty()) return null

    val appCtx = context.applicationContext
    synchronized(stateLock) {
      queue.clear()
      queue.addAll(tracks)
      queueIndex = 0
      playbackTouchedDuringVoice = true
      pausedForVoice = false
    }

    val chosen = tracks[0]
    val ok = startTrack(appCtx, chosen)
    return if (ok) {
      val desc = if (chosen.subtitle.isNotBlank()) "${chosen.title} by ${chosen.subtitle}" else chosen.title
      true to "Playing \"$desc\"."
    } else {
      stopAndRelease()
      false to "Could not play local track \"${chosen.title}\"."
    }
  }

  /**
   * Fetches open HTTPS music radio streams from Radio Browser and plays them in the background (works locked).
   */
  fun playOnlineRadio(context: Context, rawQuery: String): Pair<Boolean, String> {
    val cleanQuery = cleanRadioQuery(rawQuery)
    val stations = fetchRadioStations(cleanQuery)
    if (stations.isEmpty()) {
      return false to if (cleanQuery.isBlank()) {
        "I couldn't reach online radio stations right now — check your internet connection."
      } else {
        "I couldn't find a playable online radio stream for \"$cleanQuery\" right now."
      }
    }

    val appCtx = context.applicationContext
    val tryLimit = stations.size.coerceAtMost(3)
    for (idx in 0 until tryLimit) {
      val station = stations[idx]
      if (startTrack(appCtx, station)) {
        synchronized(stateLock) {
          queue.clear()
          queue.addAll(stations)
          queueIndex = idx
          playbackTouchedDuringVoice = true
          pausedForVoice = false
        }
        return true to "Streaming ${station.title} online."
      }
    }

    stopAndRelease()
    return false to "Online radio streams timed out right now — please try again."
  }

  fun pause(): Pair<Boolean, String> {
    val trackTitle = synchronized(stateLock) {
      val mp = mediaPlayer ?: return false to "Nothing is playing in JARVIS right now."
      try {
        if (mp.isPlaying) mp.pause()
      } catch (_: Throwable) {
      }
      userPaused = true
      pausedForVoice = false
      playbackTouchedDuringVoice = true
      queue.getOrNull(queueIndex)?.title ?: "music"
    }
    return true to "Paused \"$trackTitle\"."
  }

  fun resume(context: Context): Pair<Boolean, String> {
    val track = synchronized(stateLock) {
      val mp = mediaPlayer
      val current = queue.getOrNull(queueIndex)
      if (mp != null && current != null) {
        if (!current.isRemoteStream) {
          requestMediaAudioFocus(context.applicationContext)
          try {
            mp.start()
            userPaused = false
            pausedForVoice = false
            playbackTouchedDuringVoice = true
            return true to "Resumed \"${current.title}\"."
          } catch (_: Throwable) {
          }
        }
        current
      } else {
        return false to "Nothing queued to resume."
      }
    }
    val ok = startTrack(context.applicationContext, track)
    return if (ok) true to "Resumed \"${track.title}\"." else false to "Could not resume \"${track.title}\"."
  }

  fun stop(): Pair<Boolean, String> {
    stopAndRelease()
    return true to "Stopped music playback."
  }

  fun next(context: Context): Pair<Boolean, String> {
    val nextPair = synchronized(stateLock) {
      if (queue.isEmpty()) return false to "No music queue active."
      val nextIdx = (queueIndex + 1) % queue.size
      queueIndex = nextIdx
      playbackTouchedDuringVoice = true
      pausedForVoice = false
      nextIdx to queue[nextIdx]
    }
    val appCtx = context.applicationContext
    val limit = queue.size.coerceAtMost(3)
    var idx = nextPair.first
    repeat(limit) {
      val track = synchronized(stateLock) { queue.getOrNull(idx) } ?: return@repeat
      if (startTrack(appCtx, track)) {
        synchronized(stateLock) { queueIndex = idx }
        return true to "Switched to \"${track.title}\"."
      }
      idx = synchronized(stateLock) { (idx + 1) % queue.size.coerceAtLeast(1) }
    }
    stopAndRelease()
    return false to "Could not play the next track."
  }

  fun previous(context: Context): Pair<Boolean, String> {
    val prevTrack = synchronized(stateLock) {
      if (queue.isEmpty()) return false to "No music queue active."
      val prevIdx = if (queueIndex <= 0) queue.lastIndex else queueIndex - 1
      queueIndex = prevIdx
      playbackTouchedDuringVoice = true
      pausedForVoice = false
      queue[prevIdx]
    }
    return if (startTrack(context.applicationContext, prevTrack)) {
      true to "Switched back to \"${prevTrack.title}\"."
    } else {
      false to "Could not play \"${prevTrack.title}\"."
    }
  }

  /**
   * Temporarily pauses active playback while JARVIS captures a voice command & speaks.
   * Returns true if playback should auto-resume unless changed by a music action.
   */
  fun pauseForVoiceSession(): Boolean = synchronized(stateLock) {
    playbackTouchedDuringVoice = false
    val mp = mediaPlayer ?: return false
    val active = try { mp.isPlaying } catch (_: Throwable) { false }
    if (!active) return false
    try {
      mp.pause()
      pausedForVoice = true
      true
    } catch (_: Throwable) {
      pausedForVoice = false
      false
    }
  }

  fun resumeAfterVoiceSession(context: Context, wasPlayingBeforeSession: Boolean) {
    if (!wasPlayingBeforeSession) return
    val current = synchronized(stateLock) {
      if (playbackTouchedDuringVoice || userPaused || !pausedForVoice) {
        pausedForVoice = false
        return
      }
      val mp = mediaPlayer
      val track = queue.getOrNull(queueIndex)
      if (mp != null && track != null && !track.isRemoteStream) {
        requestMediaAudioFocus(context.applicationContext)
        try {
          mp.start()
          pausedForVoice = false
          return
        } catch (_: Throwable) {
        }
      }
      pausedForVoice = false
      track
    } ?: return

    // Remote live radio resumes freshly in background so stream doesn't replay stale buffer
    Thread {
      startTrack(context.applicationContext, current)
    }.start()
  }

  fun stopAndRelease() {
    val oldPlayer: MediaPlayer?
    synchronized(stateLock) {
      oldPlayer = mediaPlayer
      mediaPlayer = null
      userPaused = false
      pausedForVoice = false
      playbackTouchedDuringVoice = true
    }
    releasePlayerQuietly(oldPlayer)
    abandonMediaAudioFocus()
  }

  private fun startTrack(appCtx: Context, track: AudioTrack): Boolean {
    requestMediaAudioFocus(appCtx)

    val prevPlayer: MediaPlayer?
    synchronized(stateLock) {
      prevPlayer = mediaPlayer
      mediaPlayer = null
    }
    releasePlayerQuietly(prevPlayer)

    val mp = MediaPlayer()
    val prepLatch = CountDownLatch(1)
    val prepOk = AtomicBoolean(false)

    return try {
      mp.setAudioAttributes(
        AudioAttributes.Builder()
          .setUsage(AudioAttributes.USAGE_MEDIA)
          .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
          .build()
      )
      mp.setWakeMode(appCtx, PowerManager.PARTIAL_WAKE_LOCK)

      if (track.isRemoteStream) {
        mp.setDataSource(track.uri.toString())
      } else {
        mp.setDataSource(appCtx, track.uri)
      }

      mp.setOnPreparedListener {
        prepOk.set(true)
        prepLatch.countDown()
      }
      mp.setOnErrorListener { failedMp, _, _ ->
        prepOk.set(false)
        prepLatch.countDown()
        synchronized(stateLock) {
          if (mediaPlayer === failedMp) {
            mediaPlayer = null
          }
        }
        releasePlayerQuietly(failedMp)
        true
      }
      mp.setOnCompletionListener { completedMp ->
        val shouldAdvance = synchronized(stateLock) {
          mediaPlayer === completedMp && !track.isRemoteStream && queue.size > 1 && !userPaused
        }
        if (shouldAdvance) {
          Thread { next(appCtx) }.start()
        } else {
          synchronized(stateLock) {
            if (mediaPlayer === completedMp) {
              mediaPlayer = null
            }
          }
          releasePlayerQuietly(completedMp)
        }
      }

      mp.prepareAsync()
      val timeoutSec = if (track.isRemoteStream) 6L else 3L
      val ready = prepLatch.await(timeoutSec, TimeUnit.SECONDS)
      if (!ready || !prepOk.get()) {
        mp.setOnPreparedListener(null)
        mp.setOnErrorListener(null)
        mp.setOnCompletionListener(null)
        releasePlayerQuietly(mp)
        return false
      }

      synchronized(stateLock) {
        mediaPlayer = mp
        userPaused = false
        pausedForVoice = false
      }
      mp.start()
      true
    } catch (e: Throwable) {
      Log.w(TAG, "Failed to start ${track.title}: ${e.message}")
      releasePlayerQuietly(mp)
      false
    }
  }

  private fun queryLocalTracks(context: Context, rawQuery: String): List<AudioTrack> {
    val clean = rawQuery.trim()
    val projection = arrayOf(
      MediaStore.Audio.Media._ID,
      MediaStore.Audio.Media.TITLE,
      MediaStore.Audio.Media.ARTIST
    )

    val allMatches = mutableListOf<AudioTrack>()
    val keywords = clean.lowercase()
      .split(Regex("\\s+"))
      .filter { it.length >= 2 }

    try {
      val sel = "${MediaStore.Audio.Media.IS_MUSIC} != 0"
      context.contentResolver.query(
        MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
        projection,
        sel,
        null,
        "${MediaStore.Audio.Media.DATE_ADDED} DESC"
      )?.use { cursor ->
        while (cursor.moveToNext() && allMatches.size < 250) {
          val id = cursor.getLong(0)
          val title = (cursor.getString(1) ?: "Unknown Track").trim()
          val artist = (cursor.getString(2) ?: "").let {
            if (it.equals("<unknown>", ignoreCase = true)) "" else it.trim()
          }
          val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
          allMatches.add(AudioTrack(title = title, subtitle = artist, uri = uri, isRemoteStream = false))
        }
      }
    } catch (e: Throwable) {
      Log.w(TAG, "MediaStore query failed: ${e.message}")
      return emptyList()
    }

    if (allMatches.isEmpty()) return emptyList()
    if (clean.isEmpty()) return allMatches

    val lowerQuery = clean.lowercase()
    val exactOrPhrase = allMatches.filter { t ->
      t.title.lowercase().contains(lowerQuery) || t.subtitle.lowercase().contains(lowerQuery)
    }
    if (exactOrPhrase.isNotEmpty()) {
      val rest = allMatches.filterNot { exactOrPhrase.contains(it) }
      return exactOrPhrase + rest
    }

    if (keywords.isNotEmpty()) {
      val tokenMatches = allMatches
        .map { t ->
          val hay = "${t.title} ${t.subtitle}".lowercase()
          val score = keywords.count { k -> hay.contains(k) }
          t to score
        }
        .filter { it.second > 0 }
        .sortedByDescending { it.second }
        .map { it.first }
      if (tokenMatches.isNotEmpty()) {
        val rest = allMatches.filterNot { tokenMatches.contains(it) }
        return tokenMatches + rest
      }
    }

    return emptyList()
  }

  private fun cleanRadioQuery(raw: String): String {
    return raw.trim()
      .replace(Regex("(?i)\\b(play|online|radio|fm|station|music|songs|song|audio|stream|streaming|channel)\\b"), " ")
      .replace(Regex("\\s+"), " ")
      .trim()
  }

  private fun fetchRadioStations(cleanQuery: String): List<AudioTrack> {
    val endpoints = if (cleanQuery.isBlank()) {
      listOf("/json/stations/search?hidebroken=true&order=votes&reverse=true&limit=25&is_https=true")
    } else {
      val qEnc = URLEncoder.encode(cleanQuery.lowercase(), "UTF-8")
      listOf(
        "/json/stations/search?tag=$qEnc&hidebroken=true&order=votes&reverse=true&limit=25&is_https=true",
        "/json/stations/search?name=$qEnc&hidebroken=true&order=votes&reverse=true&limit=25&is_https=true"
      )
    }

    for (path in endpoints) {
      for (mirror in RADIO_MIRRORS) {
        val parsed = fetchRadioJson("$mirror$path")
        if (parsed.isNotEmpty()) return parsed
      }
    }
    return emptyList()
  }

  private fun fetchRadioJson(fullUrl: String): List<AudioTrack> {
    return try {
      val conn = (URL(fullUrl).openConnection() as HttpURLConnection).apply {
        connectTimeout = 4500
        readTimeout = 4500
        setRequestProperty("User-Agent", "JarvisAndroid/1.0")
      }
      if (conn.responseCode !in 200..299) {
        conn.disconnect()
        return emptyList()
      }
      val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
      conn.disconnect()

      val arr = JSONArray(body)
      val out = mutableListOf<AudioTrack>()
      val seenUrls = HashSet<String>()
      for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i) ?: continue
        val url = obj.optString("url_resolved").ifBlank { obj.optString("url") }.trim()
        if (!isPlayableHttpsStream(url)) continue
        if (!seenUrls.add(url)) continue

        val name = obj.optString("name").trim().ifBlank { "Online Radio" }.take(64)
        val tags = obj.optString("tags").trim().split(",").take(2).joinToString(", ")
        out.add(AudioTrack(title = name, subtitle = tags, uri = Uri.parse(url), isRemoteStream = true))
        if (out.size >= 10) break
      }
      out
    } catch (_: Throwable) {
      emptyList()
    }
  }

  private fun isPlayableHttpsStream(url: String): Boolean {
    if (!url.startsWith("https://", ignoreCase = true)) return false
    val pathOnly = url.substringBefore('?').lowercase()
    return !pathOnly.endsWith(".m3u") &&
      !pathOnly.endsWith(".m3u8") &&
      !pathOnly.endsWith(".pls") &&
      !pathOnly.endsWith(".asx") &&
      !pathOnly.endsWith(".xspf")
  }

  private fun requestMediaAudioFocus(appCtx: Context) {
    try {
      val am = (appCtx.getSystemService(Context.AUDIO_SERVICE) as AudioManager).also {
        audioManagerRef = it
      }
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        val existing = mediaFocusRequest
        if (existing != null) {
          am.requestAudioFocus(existing)
          return
        }
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
          .setAudioAttributes(
            AudioAttributes.Builder()
              .setUsage(AudioAttributes.USAGE_MEDIA)
              .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
              .build()
          )
          .setAcceptsDelayedFocusGain(true)
          .setOnAudioFocusChangeListener { change ->
            if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
              synchronized(stateLock) {
                try {
                  if (mediaPlayer?.isPlaying == true) mediaPlayer?.pause()
                } catch (_: Throwable) {
                }
              }
            }
          }
          .build()
        mediaFocusRequest = req
        am.requestAudioFocus(req)
      } else {
        @Suppress("DEPRECATION")
        am.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
      }
    } catch (_: Throwable) {
    }
  }

  private fun abandonMediaAudioFocus() {
    try {
      val am = audioManagerRef ?: return
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        mediaFocusRequest?.let { am.abandonAudioFocusRequest(it) }
      }
    } catch (_: Throwable) {
    }
  }

  private fun releasePlayerQuietly(mp: MediaPlayer?) {
    if (mp == null) return
    try {
      if (mp.isPlaying) mp.stop()
    } catch (_: Throwable) {
    }
    try {
      mp.release()
    } catch (_: Throwable) {
    }
  }
}
