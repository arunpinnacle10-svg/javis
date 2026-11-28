package expo.modules.jarviscore

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

class JarvisForegroundService : Service() {
  companion object {
    private const val TAG = "JarvisSvc"
    private const val CHANNEL_ID = "jarvis_always_awake"
    private const val NOTIF_ID = 9042
    private const val SAMPLE_RATE = 16000

    const val ACTION_START = "expo.modules.jarviscore.START"
    const val ACTION_STOP = "expo.modules.jarviscore.STOP"
    const val ACTION_TRIGGER_LISTEN = "expo.modules.jarviscore.TRIGGER_LISTEN"
    const val ACTION_RELOAD_CONFIG = "expo.modules.jarviscore.RELOAD_CONFIG"
    const val ACTION_CANCEL_ACTIVE = "expo.modules.jarviscore.CANCEL_ACTIVE"

    private class PendingEnrollment(
      val speakerName: String,
      val latch: CountDownLatch = CountDownLatch(1),
      @Volatile var result: Map<String, Any?> = emptyMap()
    )

    @Volatile private var pendingEnrollment: PendingEnrollment? = null

    fun enrollFromActiveOrStandalone(context: Context, speakerName: String): Map<String, Any?> {
      if (!JarvisEventBus.isServiceRunning) {
        return JarvisVoiceBiometrics.recordStandaloneAndEnroll(context, speakerName)
      }
      val req = PendingEnrollment(speakerName)
      pendingEnrollment = req
      val completed = req.latch.await(10, TimeUnit.SECONDS)
      if (!completed) {
        pendingEnrollment = null
        return mapOf("success" to false, "message" to "Timed out waiting for active microphone loop.")
      }
      return req.result
    }

    fun start(context: Context) {
      val intent = Intent(context, JarvisForegroundService::class.java).apply { action = ACTION_START }
      ContextCompat.startForegroundService(context, intent)
    }

    fun stop(context: Context) {
      val intent = Intent(context, JarvisForegroundService::class.java).apply { action = ACTION_STOP }
      context.startService(intent)
    }

    fun triggerListenNow(context: Context) {
      val intent = Intent(context, JarvisForegroundService::class.java).apply { action = ACTION_TRIGGER_LISTEN }
      ContextCompat.startForegroundService(context, intent)
    }

    fun reloadConfig(context: Context) {
      if (!JarvisEventBus.isServiceRunning) return
      val intent = Intent(context, JarvisForegroundService::class.java).apply { action = ACTION_RELOAD_CONFIG }
      context.startService(intent)
    }
  }

  private var wakeLock: PowerManager.WakeLock? = null
  private var wakeEngine: JarvisWakeWordEngine? = null
  private var offlineStt: JarvisOfflineStt? = null
  private var speaker: JarvisSpeechSpeaker? = null
  private var overlay: JarvisOverlayManager? = null
  private var audioThread: Thread? = null

  @Volatile private var running = false
  @Volatile private var commandCaptureRequested = false
  @Volatile private var cancelCurrentInteraction = false
  @Volatile private var reloadWakeRequested = false

  override fun onCreate() {
    super.onCreate()
    createNotificationChannel()
    speaker = JarvisSpeechSpeaker(this)
    overlay = JarvisOverlayManager(this) {
      cancelCurrentInteraction = true
      speaker?.stop()
    }
    wakeEngine = JarvisWakeWordEngine(this)
    offlineStt = JarvisOfflineStt(this)
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    when (intent?.action) {
      ACTION_STOP -> {
        JarvisPrefs.setAlwaysAwake(this, false)
        shutdownService()
        return START_NOT_STICKY
      }
      ACTION_CANCEL_ACTIVE -> {
        cancelCurrentInteraction = true
        speaker?.stop()
        overlay?.hide()
        return START_STICKY
      }
      ACTION_RELOAD_CONFIG -> {
        reloadWakeRequested = true
        syncWakeLock()
        return START_STICKY
      }
      ACTION_TRIGGER_LISTEN -> {
        ensureForegroundAndStartLoop()
        commandCaptureRequested = true
        return START_STICKY
      }
      else -> {
        ensureForegroundAndStartLoop()
        return START_STICKY
      }
    }
  }

  private fun ensureForegroundAndStartLoop() {
    if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
      JarvisEventBus.emitState("error", "Microphone permission required", "RECORD_AUDIO denied")
      stopSelf()
      return
    }

    val notif = buildNotification("Listening for \"Hey Jarvis\"")
    try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
      } else {
        startForeground(NOTIF_ID, notif)
      }
    } catch (e: Throwable) {
      Log.e(TAG, "Failed to promote foreground service", e)
      JarvisEventBus.emitState("error", "Background mic blocked by OS", e.message)
      stopSelf()
      return
    }

    JarvisEventBus.isServiceRunning = true
    JarvisPrefs.setAlwaysAwake(this, true)
    syncWakeLock()

    if (!running) {
      running = true
      audioThread = Thread(::runAudioLoop, "JarvisAudioWorker").apply { start() }
    }
  }

  private fun syncWakeLock() {
    val cfg = JarvisPrefs.getConfig(this)
    if (cfg.keepCpuAwake) {
      if (wakeLock == null) {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "JarvisCore::AlwaysAwakeLock")
      }
      if (wakeLock?.isHeld == false) {
        @SuppressLint("WakelockTimeout")
        wakeLock?.acquire()
      }
    } else {
      if (wakeLock?.isHeld == true) wakeLock?.release()
    }
  }

  @SuppressLint("MissingPermission")
  private fun runAudioLoop() {
    val cfg = JarvisPrefs.getConfig(this)
    try {
      wakeEngine?.init(cfg.wakeSensitivity)
    } catch (e: Throwable) {
      Log.e(TAG, "Wake-word init error", e)
      JarvisEventBus.emitState("error", "Wake-word model failed to load", e.message)
      shutdownService()
      return
    }

    // Extract bundled 0.5B GGUF once; on 6 GB+ RAM devices also pre-warm Moonshine STT
    val ramProfile = JarvisOfflineLlmBridge.getDeviceRamProfile(this)
    Thread {
      if (!ramProfile.lowRamDevice || cfg.aiProvider == "offline") {
        offlineStt?.ensureInitialized()
      }
      if (!JarvisOfflineLlmBridge.isModelReadyOnDisk(this)) {
        JarvisOfflineLlmBridge.ensureModelExtracted(this)
      }
    }.start()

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
      JarvisEventBus.emitState("error", "Microphone hardware unavailable", "AudioRecord init failed")
      shutdownService()
      return
    }

    val frameSize = 1280 // 80ms @ 16kHz
    val shortBuf = ShortArray(frameSize)
    val floatBuf = FloatArray(frameSize)
    var lastLevelEmit = 0L

    try {
      recorder.startRecording()
      JarvisEventBus.emitState("listening_wake", "Always awake — say \"Hey Jarvis\"")

      while (running) {
        if (reloadWakeRequested) {
          reloadWakeRequested = false
          val newCfg = JarvisPrefs.getConfig(this)
          wakeEngine?.init(newCfg.wakeSensitivity)
        }

        val enrollReq = pendingEnrollment
        if (enrollReq != null) {
          pendingEnrollment = null
          speaker?.stop()
          JarvisEventBus.emit(
            "onVoiceBiometricsEvent",
            mapOf("status" to "listening", "speakerName" to enrollReq.speakerName)
          )
          updateNotification("Enrolling voice: ${enrollReq.speakerName}...")
          val pcm = JarvisVoiceBiometrics.captureEnrollmentPcm(recorder)
          JarvisEventBus.emit(
            "onVoiceBiometricsEvent",
            mapOf("status" to "processing", "speakerName" to enrollReq.speakerName)
          )
          enrollReq.result = JarvisVoiceBiometrics.enrollFromPcm(this, enrollReq.speakerName, pcm)
          enrollReq.latch.countDown()
          wakeEngine?.reset()
          updateNotification("Listening for \"Hey Jarvis\"")
          continue
        }

        val read = recorder.read(shortBuf, 0, shortBuf.size)
        if (read <= 0) {
          Thread.sleep(20)
          continue
        }

        if (speaker?.isSpeaking == true) {
          continue
        }

        var sumSq = 0.0
        for (i in 0 until read) {
          val v = shortBuf[i] / 32768.0f
          floatBuf[i] = v
          sumSq += v * v
        }
        val rms = sqrt(sumSq / read).toFloat()

        val now = System.currentTimeMillis()
        if (now - lastLevelEmit >= 90L) {
          lastLevelEmit = now
          JarvisEventBus.emitAudioLevel((rms * 5.0f).coerceIn(0f, 1f))
        }

        val slice = if (read == floatBuf.size) floatBuf else floatBuf.copyOf(read)
        val detectedKeyword = if (commandCaptureRequested) {
          commandCaptureRequested = false
          "manual_trigger"
        } else {
          wakeEngine?.acceptAudio(slice)
        }

        if (detectedKeyword != null) {
          handleWakeSession(recorder, detectedKeyword)
          wakeEngine?.reset()
          if (running) {
            updateNotification("Listening for \"Hey Jarvis\"")
            JarvisEventBus.emitState("listening_wake", "Always awake — say \"Hey Jarvis\"")
          }
        }
      }
    } catch (e: Throwable) {
      Log.e(TAG, "Audio loop terminated", e)
      if (running) {
        JarvisEventBus.emitState("error", "Audio service interrupted", e.message)
      }
    } finally {
      try {
        recorder.stop()
      } catch (_: Throwable) {
      }
      try {
        recorder.release()
      } catch (_: Throwable) {
      }
    }
  }

  private fun requestTransientDuckFocus(): AudioFocusRequest? {
    return try {
      val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        val attrs = AudioAttributes.Builder()
          .setUsage(AudioAttributes.USAGE_ASSISTANT)
          .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
          .build()
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
          .setAudioAttributes(attrs)
          .setAcceptsDelayedFocusGain(false)
          .setOnAudioFocusChangeListener { }
          .build()
        am.requestAudioFocus(req)
        req
      } else {
        @Suppress("DEPRECATION")
        am.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        null
      }
    } catch (_: Throwable) {
      null
    }
  }

  private fun abandonDuckFocus(req: AudioFocusRequest?) {
    try {
      val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && req != null) {
        am.abandonAudioFocusRequest(req)
      }
    } catch (_: Throwable) {
    }
  }

  private fun handleWakeSession(recorder: AudioRecord, keyword: String) {
    cancelCurrentInteraction = false
    JarvisEventBus.emitWakeWord(keyword)
    JarvisEventBus.emitState("listening_command", "Listening for your command...")
    updateNotification("Listening for command...")
    overlay?.show("J.A.R.V.I.S // LISTENING", "I'm listening, go ahead...", Color.parseColor("#00E5FF"))

    val duckReq = requestTransientDuckFocus()
    val pcm = try {
      playWakeBeep()
      recordCommandWithVad(recorder)
    } finally {
      abandonDuckFocus(duckReq)
    }
    if (cancelCurrentInteraction) {
      overlay?.hide()
      return
    }

    val cfg = JarvisPrefs.getConfig(this)
    val tamilPref = cfg.languageMode == "ta"
    val brainResult: BrainResult = if (pcm.isEmpty()) {
      BrainResult(
        null,
        if (tamilPref) "நீங்கள் பேசியது கேட்கவில்லை. எப்போது வேண்டுமானாலும் அழைக்கலாம்." else "I didn't hear anything. Call me anytime if you need me.",
        emptyList()
      )
    } else {
      val verification = JarvisVoiceBiometrics.verifySpeaker(this, pcm)
      if (!verification.authorized) {
        overlay?.show("J.A.R.V.I.S // VOICE DENIED", "Unrecognized voice — command blocked", Color.parseColor("#FF5252"))
        BrainResult(
          null,
          if (tamilPref) "அனுமதி மறுக்கப்பட்டது. உங்கள் குரல் அங்கீகரிக்கப்படவில்லை." else "Access denied. Your voice is not recognized as an authorized user.",
          listOf("voice_biometrics:blocked")
        )
      } else {
        JarvisEventBus.emitState(
          "thinking",
          verification.speakerName?.let { "Verified ($it) — Thinking..." } ?: "Thinking..."
        )
        updateNotification("Thinking...")
        overlay?.show(
          verification.speakerName?.let { "J.A.R.V.I.S // $it" } ?: "J.A.R.V.I.S // THINKING",
          "Processing your request...",
          Color.parseColor("#FFB300")
        )

        val wav = JarvisBrain.pcmToWav(pcm, SAMPLE_RATE)

        // Prefer Gemini multimodal WAV when online & configured; otherwise run 100% offline STT + Brain
        val cloudVoiceResult = if (cfg.aiProvider != "offline") {
          JarvisBrain.processVoiceWav(this, wav)
        } else null

        if (cloudVoiceResult != null) {
          cloudVoiceResult
        } else {
          val spoken = offlineStt?.transcribePcm(pcm)
          if (spoken.isNullOrBlank()) {
            BrainResult(
              null,
              if (tamilPref) "மன்னிக்கவும், நீங்கள் சொன்னது தெளிவாகப் புரியவில்லை. மீண்டும் சொல்லுங்கள்." else "Sorry, I couldn't quite make that out. Could you repeat it?",
              emptyList()
            )
          } else {
            overlay?.show("J.A.R.V.I.S // RUNNING", spoken, Color.parseColor("#FFB300"))
            JarvisBrain.processText(this, spoken, source = "voice")
          }
        }
      }
    }

    if (cancelCurrentInteraction) {
      overlay?.hide()
      return
    }

    if (!brainResult.transcript.isNullOrBlank()) {
      val userLog = JarvisPrefs.appendLog(this, "user", brainResult.transcript, source = "voice")
      JarvisEventBus.emitLog(userLog)
    }
    val assistantLog = JarvisPrefs.appendLog(
      this,
      "assistant",
      brainResult.reply,
      source = "voice",
      actions = brainResult.executedActions
    )
    JarvisEventBus.emitLog(assistantLog)

    if (cfg.speakResponses) {
      JarvisEventBus.emitState("speaking", brainResult.reply.take(80))
      updateNotification("Speaking response...")
      overlay?.show("J.A.R.V.I.S // ACTIVE", brainResult.reply, Color.parseColor("#00E676"))
      speaker?.speakAndWait(brainResult.reply)
    }

    overlay?.hide()
  }

  private fun recordCommandWithVad(recorder: AudioRecord): ShortArray {
    val chunk = ShortArray(1280) // 80ms
    val collected = ArrayList<Short>(SAMPLE_RATE * 6)
    val startMs = System.currentTimeMillis()
    var speechStarted = false
    var lastVoiceMs = startMs
    val speechThreshold = 480.0
    val maxWaitNoSpeechMs = 3600L
    val silenceStopMs = 1150L
    val maxRecordMs = 8000L

    val settleUntil = startMs + 180L

    while (running && !cancelCurrentInteraction) {
      val read = recorder.read(chunk, 0, chunk.size)
      if (read <= 0) continue

      val now = System.currentTimeMillis()
      if (now < settleUntil) continue

      var sum = 0.0
      for (i in 0 until read) {
        sum += kotlin.math.abs(chunk[i].toInt())
      }
      val avgAmp = sum / read
      JarvisEventBus.emitAudioLevel((avgAmp / 4500.0).toFloat().coerceIn(0f, 1f))

      if (avgAmp >= speechThreshold) {
        speechStarted = true
        lastVoiceMs = now
      }

      for (i in 0 until read) {
        collected.add(chunk[i])
      }

      if (!speechStarted && now - startMs >= maxWaitNoSpeechMs) {
        return ShortArray(0)
      }
      if (speechStarted && now - lastVoiceMs >= silenceStopMs) {
        break
      }
      if (now - startMs >= maxRecordMs) {
        break
      }
    }

    return if (speechStarted) collected.toShortArray() else ShortArray(0)
  }

  private fun playWakeBeep() {
    try {
      val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 75)
      tg.startTone(ToneGenerator.TONE_PROP_ACK, 130)
      Handler(Looper.getMainLooper()).postDelayed({
        try { tg.release() } catch (_: Throwable) {}
      }, 250)
    } catch (_: Throwable) {
    }
  }

  private fun createNotificationChannel() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val nm = getSystemService(NotificationManager::class.java)
      val channel = NotificationChannel(
        CHANNEL_ID,
        "JARVIS Always-Awake Service",
        NotificationManager.IMPORTANCE_LOW
      ).apply {
        description = "Keeps JARVIS listening for 'Hey Jarvis' in the background"
        setShowBadge(false)
      }
      nm.createNotificationChannel(channel)
    }
  }

  private fun buildNotification(statusText: String): Notification {
    val openIntent = packageManager.getLaunchIntentForPackage(packageName)
    val openPi = PendingIntent.getActivity(
      this,
      1,
      openIntent,
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    val wakeIntent = Intent(this, JarvisForegroundService::class.java).apply { action = ACTION_TRIGGER_LISTEN }
    val wakePi = PendingIntent.getService(
      this,
      2,
      wakeIntent,
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    val stopIntent = Intent(this, JarvisForegroundService::class.java).apply { action = ACTION_STOP }
    val stopPi = PendingIntent.getService(
      this,
      3,
      stopIntent,
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      Notification.Builder(this, CHANNEL_ID)
    } else {
      @Suppress("DEPRECATION")
      Notification.Builder(this)
    }

    return builder
      .setContentTitle("J.A.R.V.I.S Active")
      .setContentText(statusText)
      .setSmallIcon(android.R.drawable.ic_btn_speak_now)
      .setOngoing(true)
      .setContentIntent(openPi)
      .addAction(Notification.Action.Builder(null, "Wake Now", wakePi).build())
      .addAction(Notification.Action.Builder(null, "Stop", stopPi).build())
      .build()
  }

  private fun updateNotification(statusText: String) {
    try {
      val nm = getSystemService(NotificationManager::class.java)
      nm.notify(NOTIF_ID, buildNotification(statusText))
    } catch (_: Throwable) {
    }
  }

  private fun shutdownService() {
    running = false
    JarvisEventBus.isServiceRunning = false
    JarvisEventBus.emitState("off", "Standby")
    overlay?.hide()
    speaker?.stop()
    try {
      audioThread?.interrupt()
    } catch (_: Throwable) {
    }
    audioThread = null
    if (wakeLock?.isHeld == true) {
      try { wakeLock?.release() } catch (_: Throwable) {}
    }
    try {
      stopForeground(STOP_FOREGROUND_REMOVE)
    } catch (_: Throwable) {
    }
    stopSelf()
  }

  override fun onLowMemory() {
    super.onLowMemory()
    offlineStt?.release()
    JarvisVoiceBiometrics.release()
  }

  @Suppress("DEPRECATION")
  override fun onTrimMemory(level: Int) {
    super.onTrimMemory(level)
    if (level >= TRIM_MEMORY_RUNNING_LOW) {
      offlineStt?.release()
      JarvisVoiceBiometrics.release()
    }
  }

  override fun onDestroy() {
    super.onDestroy()
    running = false
    JarvisEventBus.isServiceRunning = false
    overlay?.hide()
    wakeEngine?.release()
    offlineStt?.release()
    JarvisVoiceBiometrics.release()
    speaker?.release()
    if (wakeLock?.isHeld == true) {
      try { wakeLock?.release() } catch (_: Throwable) {}
    }
  }

  override fun onBind(intent: Intent?): IBinder? = null
}
