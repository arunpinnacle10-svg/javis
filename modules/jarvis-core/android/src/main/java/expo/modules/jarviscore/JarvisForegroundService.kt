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
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class JarvisForegroundService : Service() {
  private interface PcmRecorder {
    val isRecording: Boolean
    fun read(buffer: ShortArray, offset: Int, length: Int): Int
    fun drainStaleAudio()
    fun release()
  }

  private class PlatformPcmRecorder(private val recorder: AudioRecord) : PcmRecorder {
    override val isRecording: Boolean
      get() = recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING

    override fun read(buffer: ShortArray, offset: Int, length: Int): Int =
      recorder.read(buffer, offset, length)

    override fun drainStaleAudio() {
      val buffer = ShortArray(FRAME_SIZE)
      repeat(25) {
        val count = recorder.read(buffer, 0, buffer.size, AudioRecord.READ_NON_BLOCKING)
        if (count <= 0) return
      }
    }

    override fun release() {
      try { recorder.stop() } catch (_: Throwable) {}
      try { recorder.release() } catch (_: Throwable) {}
    }
  }

  private class OboePcmRecorder : PcmRecorder {
    override val isRecording: Boolean
      get() = JarvisOboeAudio.isRunning

    override fun read(buffer: ShortArray, offset: Int, length: Int): Int {
      if (offset == 0 && length == buffer.size) return JarvisOboeAudio.readPcm16(buffer)
      val temp = ShortArray(length)
      val count = JarvisOboeAudio.readPcm16(temp)
      if (count > 0) System.arraycopy(temp, 0, buffer, offset, count)
      return count
    }

    override fun drainStaleAudio() = Unit

    override fun release() = JarvisOboeAudio.stop()
  }

  companion object {
    private const val TAG = "JarvisSvc"
    private const val CHANNEL_ID = "jarvis_always_awake"
    private const val NOTIF_ID = 9042
    private const val SAMPLE_RATE = 16000
    private const val FRAME_SIZE = 1280 // 80ms @ 16kHz
    private const val STAY_AWAKE_MS = 10 * 60 * 1000L // 10 minutes active listening after tap or wake

    const val ACTION_START = "expo.modules.jarviscore.START"
    const val ACTION_STOP = "expo.modules.jarviscore.STOP"
    const val ACTION_TRIGGER_LISTEN = "expo.modules.jarviscore.TRIGGER_LISTEN"
    const val ACTION_RELOAD_CONFIG = "expo.modules.jarviscore.RELOAD_CONFIG"
    const val ACTION_CANCEL_ACTIVE = "expo.modules.jarviscore.CANCEL_ACTIVE"
    const val ACTION_SLEEP = "expo.modules.jarviscore.SLEEP"

    private val SLEEP_COMMAND_REGEX = Regex(
      "^(?i)(?:ok|okay|hey|please|just|jarvis|javis|javirs)?[\\s,]*(?:go\\s+to\\s+sleep|stop\\s+listening|sleep(?:\\s+now|\\s+mode)?|standby|stand\\s+by|pause\\s+listening|turn\\s+off\\s+mic|exit\\s+awake|deactivate|bye\\s+jarvis|goodbye\\s+jarvis|that's\\s+all|thats\\s+all|never\\s*mind|தூங்கு|போதும்)[\\s.!?,]*$"
    )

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

    private fun startMicForegroundService(context: Context, serviceAction: String): Boolean {
      val micGranted = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.RECORD_AUDIO
      ) == PackageManager.PERMISSION_GRANTED
      if (!micGranted) {
        JarvisEventBus.emitState("error", "Microphone permission required", "RECORD_AUDIO denied")
        return false
      }
      val intent = Intent(context, JarvisForegroundService::class.java).apply { action = serviceAction }
      return try {
        ContextCompat.startForegroundService(context, intent)
        true
      } catch (e: Throwable) {
        Log.e(TAG, "Failed to start microphone foreground service ($serviceAction)", e)
        JarvisEventBus.emitState("error", "Background mic blocked by OS", e.message)
        false
      }
    }

    fun start(context: Context): Boolean = startMicForegroundService(context, ACTION_START)

    fun stop(context: Context) {
      val intent = Intent(context, JarvisForegroundService::class.java).apply { action = ACTION_STOP }
      try {
        context.startService(intent)
      } catch (_: Throwable) {
      }
    }

    fun triggerListenNow(context: Context): Boolean = startMicForegroundService(context, ACTION_TRIGGER_LISTEN)

    fun extendStayAwake(context: Context): Boolean = startMicForegroundService(context, ACTION_TRIGGER_LISTEN)

    fun sleepStayAwake(context: Context) {
      if (!JarvisEventBus.isServiceRunning) return
      val intent = Intent(context, JarvisForegroundService::class.java).apply { action = ACTION_SLEEP }
      try {
        context.startService(intent)
      } catch (_: Throwable) {
      }
    }

    fun reloadConfig(context: Context) {
      if (!JarvisEventBus.isServiceRunning) return
      val intent = Intent(context, JarvisForegroundService::class.java).apply { action = ACTION_RELOAD_CONFIG }
      try {
        context.startService(intent)
      } catch (_: Throwable) {
      }
    }

    fun isSleepCommand(text: String): Boolean = SLEEP_COMMAND_REGEX.matches(text.trim())
  }

  private class VadCaptureResult(
    val pcm: ShortArray,
    val avgSpeechRawRms: Float
  )

  private var wakeLock: PowerManager.WakeLock? = null
  private var wakeEngine: JarvisWakeWordEngine? = null
  private var offlineStt: JarvisOfflineStt? = null
  private var speaker: JarvisSpeechSpeaker? = null
  private var overlay: JarvisOverlayManager? = null
  private var audioThread: Thread? = null

  private var hardwareAgc: AutomaticGainControl? = null
  private var hardwareNs: NoiseSuppressor? = null
  private var hardwareAec: AcousticEchoCanceler? = null

  @Volatile private var running = false
  @Volatile private var commandCaptureRequested = false
  @Volatile private var cancelCurrentInteraction = false
  @Volatile private var reloadWakeRequested = false
  @Volatile private var stayAwakeUntilMs = 0L
  @Volatile private var bluetoothScoStarted = false
  private var previousAudioMode: Int? = null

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
      ACTION_SLEEP -> {
        stayAwakeUntilMs = 0L
        JarvisEventBus.stayAwakeUntilMs = 0L
        commandCaptureRequested = false
        cancelCurrentInteraction = true
        speaker?.stop()
        overlay?.hide()
        if (!JarvisPrefs.getConfig(this).alwaysAwake) {
          shutdownService()
          return START_NOT_STICKY
        }
        updateNotification("Listening for \"Hey Jarvis\"")
        JarvisEventBus.emitState("listening_wake", "Always awake — say \"Hey Jarvis\"")
        return START_STICKY
      }
      ACTION_CANCEL_ACTIVE -> {
        // Interrupt current speech/thinking/capture while preserving active 10m Stay-Awake session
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
        // Barge-in if speaking/thinking, enter/refresh 10m Stay-Awake, and start command capture immediately
        cancelCurrentInteraction = true
        speaker?.stop()
        val deadline = System.currentTimeMillis() + STAY_AWAKE_MS
        stayAwakeUntilMs = deadline
        JarvisEventBus.stayAwakeUntilMs = deadline
        ensureForegroundAndStartLoop(initialStatus = "Awake — listening now (10m active)")
        commandCaptureRequested = true
        return START_STICKY
      }
      else -> {
        ensureForegroundAndStartLoop()
        return START_STICKY
      }
    }
  }

  private fun ensureForegroundAndStartLoop(initialStatus: String = "Listening for \"Hey Jarvis\"") {
    if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
      JarvisEventBus.emitState("error", "Microphone permission required", "RECORD_AUDIO denied")
      stopSelf()
      return
    }

    val notif = buildNotification(initialStatus)
    try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
      } else {
        startForeground(NOTIF_ID, notif)
      }
    } catch (e: Throwable) {
      Log.e(TAG, "Failed to promote foreground service", e)
      JarvisPrefs.setAlwaysAwake(this, false)
      JarvisEventBus.emitState("error", "Background mic blocked by OS", e.message)
      stopSelf()
      return
    }

    JarvisEventBus.isServiceRunning = true
    syncWakeLock()

    if (!running) {
      running = true
      audioThread = Thread(::runAudioLoop, "JarvisAudioWorker").apply { start() }
    }
  }

  private fun syncWakeLock() {
    val cfg = JarvisPrefs.getConfig(this)
    if (cfg.keepCpuAwake || stayAwakeUntilMs > System.currentTimeMillis()) {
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

  private fun attachHardwareEffects(
    audioSessionId: Int,
    cfg: JarvisConfig,
    enableAgc: Boolean = true,
    enableNs: Boolean = true,
    enableAec: Boolean = true,
    respectUnprocessedMode: Boolean = true
  ) {
    releaseHardwareEffects()
    if (respectUnprocessedMode && cfg.micSourceMode == "unprocessed") return
    if (enableAgc) {
      try {
        if (AutomaticGainControl.isAvailable()) {
          hardwareAgc = AutomaticGainControl.create(audioSessionId)?.apply { enabled = true }
        }
      } catch (_: Throwable) {
      }
    }
    if (enableNs) {
      try {
        if (NoiseSuppressor.isAvailable()) {
          hardwareNs = NoiseSuppressor.create(audioSessionId)?.apply { enabled = true }
        }
      } catch (_: Throwable) {
      }
    }
    if (enableAec) {
      try {
        if (AcousticEchoCanceler.isAvailable()) {
          hardwareAec = AcousticEchoCanceler.create(audioSessionId)?.apply { enabled = true }
        }
      } catch (_: Throwable) {
      }
    }
  }

  private fun releaseHardwareEffects() {
    try { hardwareAgc?.release() } catch (_: Throwable) {}
    try { hardwareNs?.release() } catch (_: Throwable) {}
    try { hardwareAec?.release() } catch (_: Throwable) {}
    hardwareAgc = null
    hardwareNs = null
    hardwareAec = null
  }

  private fun hasBluetoothConnectPermission(): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      ContextCompat.checkSelfPermission(
        this,
        Manifest.permission.BLUETOOTH_CONNECT
      ) == PackageManager.PERMISSION_GRANTED
    } else true
  }

  private fun releaseBluetoothSco() {
    try {
      val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        am.clearCommunicationDevice()
      }
      if (bluetoothScoStarted) {
        @Suppress("DEPRECATION")
        am.stopBluetoothSco()
        @Suppress("DEPRECATION")
        am.isBluetoothScoOn = false
      }
    } catch (_: Throwable) {
    } finally {
      bluetoothScoStarted = false
    }
  }

  private fun routePreferredInputDevice(rec: AudioRecord, cfg: JarvisConfig): String? {
    return try {
      val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
      val inputs = am.getDevices(AudioManager.GET_DEVICES_INPUTS)

      // 1. Always prefer wired / USB external headset mics (zero A2DP quality loss, near mouth)
      val wiredOrUsb = inputs.firstOrNull { dev ->
        dev.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
          dev.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
          dev.type == AudioDeviceInfo.TYPE_WIRED_HEADSET
      }
      if (wiredOrUsb != null) {
        rec.setPreferredDevice(wiredOrUsb)
        val label = wiredOrUsb.productName?.toString()?.takeIf { it.isNotBlank() } ?: "Wired/USB Mic"
        return "$label (External)"
      }

      // 2. Route Bluetooth headset / earbuds mic when explicitly enabled & permitted
      if (cfg.bluetoothMicEnabled && hasBluetoothConnectPermission()) {
        val btIn = inputs.firstOrNull { dev ->
          dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
            dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
          val commDev = am.availableCommunicationDevices.firstOrNull { dev ->
            dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
              dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
          }
          if (commDev != null) {
            am.setCommunicationDevice(commDev)
            if (btIn != null) rec.setPreferredDevice(btIn)
            val label = commDev.productName?.toString()?.takeIf { it.isNotBlank() } ?: "Bluetooth Mic"
            return "$label (BT)"
          }
        } else if (btIn != null) {
          @Suppress("DEPRECATION")
          if (am.isBluetoothScoAvailableOffCall) {
            @Suppress("DEPRECATION")
            am.startBluetoothSco()
            @Suppress("DEPRECATION")
            am.isBluetoothScoOn = true
            bluetoothScoStarted = true
            rec.setPreferredDevice(btIn)
            val label = btIn.productName?.toString()?.takeIf { it.isNotBlank() } ?: "Bluetooth SCO"
            return "$label (BT)"
          }
        }
      }
      null
    } catch (e: Throwable) {
      Log.w(TAG, "External mic routing skipped: ${e.message}")
      null
    }
  }

  private fun audioSourcesForMode(mode: String): List<Pair<Int, String>> {
    val vr = MediaRecorder.AudioSource.VOICE_RECOGNITION to "VOICE_RECOGNITION"
    val mic = MediaRecorder.AudioSource.MIC to "MIC"
    val vc = MediaRecorder.AudioSource.VOICE_COMMUNICATION to "VOICE_COMMUNICATION"
    val raw = MediaRecorder.AudioSource.UNPROCESSED to "UNPROCESSED"
    return when (mode) {
      "mic" -> listOf(mic, vr, vc)
      "voice_communication" -> listOf(vc, vr, mic)
      "unprocessed" -> listOf(raw, vr, mic)
      "voice_recognition" -> listOf(vr, mic, vc)
      else -> listOf(vr, mic, vc)
    }
  }

  @SuppressLint("MissingPermission")
  private fun createAndStartRecorder(cfg: JarvisConfig = JarvisPrefs.getConfig(this)): PcmRecorder? {
    releaseBluetoothSco()
    if (cfg.audioCaptureFlow != "legacy") return createAndStartOboeRecorder(cfg)

    val minBuf = AudioRecord.getMinBufferSize(
      SAMPLE_RATE,
      AudioFormat.CHANNEL_IN_MONO,
      AudioFormat.ENCODING_PCM_16BIT
    ).coerceAtLeast(3200)

    val sources = audioSourcesForMode(cfg.micSourceMode)
    for ((src, srcLabel) in sources) {
      val rec = AudioRecord(
        src,
        SAMPLE_RATE,
        AudioFormat.CHANNEL_IN_MONO,
        AudioFormat.ENCODING_PCM_16BIT,
        minBuf * 4
      )
      if (rec.state == AudioRecord.STATE_INITIALIZED) {
        try {
          attachHardwareEffects(rec.audioSessionId, cfg)
          val externalLabel = routePreferredInputDevice(rec, cfg)
          rec.startRecording()
          if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
            val activeLabel = buildString {
              append(externalLabel ?: srcLabel)
              if (cfg.farFieldCapture) append(" • Far-Field")
            }
            JarvisEventBus.activeMicLabel = activeLabel
            Log.i(TAG, "AudioRecord started ($activeLabel)")
            return PlatformPcmRecorder(rec)
          }
        } catch (_: Throwable) {
        }
      }
      releaseHardwareEffects()
      releaseBluetoothSco()
      try {
        rec.release()
      } catch (_: Throwable) {
      }
    }
    JarvisEventBus.activeMicLabel = ""
    return null
  }

  private fun createAndStartOboeRecorder(cfg: JarvisConfig): PcmRecorder? {
    val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
    previousAudioMode = audioManager.mode
    val systemEffects = cfg.audioCaptureFlow == "oboe_system_aec3"
    audioManager.mode = if (systemEffects) AudioManager.MODE_IN_COMMUNICATION else AudioManager.MODE_NORMAL

    val sessionId = JarvisOboeAudio.prepare(cfg.audioCaptureFlow)
    if (sessionId < 0) {
      Log.e(TAG, "Oboe/AEC3 prepare failed (result=$sessionId)")
      restoreAudioMode()
      return null
    }
    if (systemEffects && sessionId > 0) {
      attachHardwareEffects(
        audioSessionId = sessionId,
        cfg = cfg,
        enableAgc = false,
        enableNs = true,
        enableAec = true,
        respectUnprocessedMode = false
      )
    } else {
      releaseHardwareEffects()
    }

    if (!JarvisOboeAudio.start()) {
      Log.e(TAG, "Oboe/AEC3 failed to start")
      releaseHardwareEffects()
      JarvisOboeAudio.stop()
      restoreAudioMode()
      return null
    }

    val effectsLabel = when {
      !systemEffects -> "WebRTC AEC3 + NS"
      hardwareAec != null && hardwareNs != null -> "System AEC/NS + WebRTC AEC3"
      else -> "WebRTC AEC3 (system effects unavailable)"
    }
    JarvisEventBus.activeMicLabel = "Google Oboe 48 kHz • $effectsLabel"
    Log.i(TAG, "Oboe capture started ($effectsLabel)")
    return OboePcmRecorder()
  }

  private fun restoreAudioMode() {
    val previous = previousAudioMode ?: return
    try {
      (getSystemService(Context.AUDIO_SERVICE) as AudioManager).mode = previous
    } catch (error: Throwable) {
      Log.w(TAG, "Failed to restore audio mode", error)
    }
    previousAudioMode = null
  }

  private fun releaseRecorderQuietly(rec: PcmRecorder?) {
    releaseHardwareEffects()
    releaseBluetoothSco()
    JarvisEventBus.activeMicLabel = ""
    if (rec == null) return
    try { rec.release() } catch (_: Throwable) {}
    restoreAudioMode()
  }

  private fun drainStaleAudio(rec: PcmRecorder) = rec.drainStaleAudio()

  private fun snapshotChunks(ring: ArrayDeque<ShortArray>): ShortArray {
    if (ring.isEmpty()) return ShortArray(0)
    var total = 0
    for (arr in ring) total += arr.size
    val out = ShortArray(total)
    var pos = 0
    for (arr in ring) {
      System.arraycopy(arr, 0, out, pos, arr.size)
      pos += arr.size
    }
    return out
  }

  @SuppressLint("MissingPermission")
  private fun runAudioLoop() {
    val cfg = JarvisPrefs.getConfig(this)
    JarvisPrefs.markNativeInitAttempt(this)
    try {
      wakeEngine?.init(cfg.wakeSensitivity, cfg.farFieldCapture)
    } catch (e: Throwable) {
      Log.e(TAG, "Wake-word init error", e)
      JarvisPrefs.setAlwaysAwake(this, false)
      JarvisPrefs.clearNativeInitSuccess(this)
      JarvisEventBus.emitState("error", "Wake-word model failed to load", e.message)
      shutdownService()
      return
    }

    var recorder: PcmRecorder? = createAndStartRecorder(cfg)
    if (recorder == null) {
      JarvisPrefs.setAlwaysAwake(this, false)
      JarvisPrefs.clearNativeInitSuccess(this)
      JarvisEventBus.emitState(
        "error",
        "Microphone hardware unavailable",
        if (cfg.audioCaptureFlow == "legacy") "AudioRecord init failed" else "Oboe/AEC3 initialization failed"
      )
      shutdownService()
      return
    }

    val shortBuf = ShortArray(FRAME_SIZE)
    val conditionedShortBuf = ShortArray(FRAME_SIZE)
    val wakeFloatBuf = FloatArray(FRAME_SIZE)
    val conditioner = JarvisAudioDsp.StreamingConditioner()
    var neuralVad = if (cfg.farFieldCapture) JarvisNeuralAudio.ensureVad(this) else null
    val neuralVadHook: ((FloatArray, Float) -> Boolean)? = if (neuralVad != null) {
      { slice, nf -> JarvisNeuralAudio.detectStreamingSpeech(neuralVad, slice, nf) }
    } else null

    // ~720ms pre-roll before voice onset + ~1.76s ring for KWS speaker verification context
    val preRoll = ArrayDeque<ShortArray>(10)
    val kwsContextRing = ArrayDeque<ShortArray>(23)
    val wakeBurstSamples = ArrayList<Short>(SAMPLE_RATE * 5)

    var currentCfg = cfg
    var activeVadHook = neuralVadHook
    var lastLevelEmit = 0L
    var lastNotifUpdateMs = 0L
    var burstSpeechStarted = false
    var burstMidChecked = false
    var burstLastVoiceMs = 0L
    var voicedOnsetStreak = 0
    var quietSinceMs = System.currentTimeMillis()
    var consecutiveReadErrors = 0
    var recoveryFailures = 0
    var wasStayAwake = stayAwakeUntilMs > System.currentTimeMillis()

    fun resetBurstAndPreRoll() {
      preRoll.clear()
      wakeBurstSamples.clear()
      burstSpeechStarted = false
      burstMidChecked = false
      burstLastVoiceMs = 0L
      voicedOnsetStreak = 0
    }

    fun emitIdleStateForMode(nowMs: Long) {
      if (nowMs < stayAwakeUntilMs) {
        JarvisEventBus.stayAwakeUntilMs = stayAwakeUntilMs
        val remMin = ((stayAwakeUntilMs - nowMs) / 60_000L + 1).coerceAtLeast(1)
        val statusMsg = "Awake (${remMin}m left) — speak anytime, no wake word needed"
        updateNotification(statusMsg)
        JarvisEventBus.emitState("listening_awake", statusMsg)
      } else {
        stayAwakeUntilMs = 0L
        JarvisEventBus.stayAwakeUntilMs = 0L
        updateNotification("Listening for \"Hey Jarvis\"")
        JarvisEventBus.emitState("listening_wake", "Always awake — say \"Hey Jarvis\"")
      }
    }

    try {
      JarvisPrefs.clearNativeInitSuccess(this)
      if (currentCfg.alwaysAwake) {
        JarvisPrefs.setAlwaysAwake(this, true)
      }

      // Extract bundled 0.5B GGUF once & pre-warm Moonshine/Dolphin STT + optional GTCRN denoiser in background
      val ramProfile = JarvisOfflineLlmBridge.getDeviceRamProfile(this)
      Thread {
        if (currentCfg.languageMode != "ta" || !ramProfile.lowRamDevice || currentCfg.aiProvider == "offline") {
          offlineStt?.ensureInitialized()
        }
        if (currentCfg.farFieldCapture && currentCfg.voiceDenoiser == "gtcrn") {
          JarvisNeuralAudio.ensureDenoiser(this)
        }
        if (!JarvisOfflineLlmBridge.isModelReadyOnDisk(this)) {
          JarvisOfflineLlmBridge.ensureModelExtracted(this)
        }
      }.start()

      emitIdleStateForMode(System.currentTimeMillis())

      while (running) {
        if (reloadWakeRequested) {
          reloadWakeRequested = false
          val prevCfg = currentCfg
          val newCfg = JarvisPrefs.getConfig(this)
          currentCfg = newCfg
          JarvisPrefs.markNativeInitAttempt(this)
          try {
            wakeEngine?.init(newCfg.wakeSensitivity, newCfg.farFieldCapture)
            JarvisPrefs.clearNativeInitSuccess(this)
          } catch (e: Throwable) {
            Log.e(TAG, "Wake-word reload error", e)
            JarvisPrefs.clearNativeInitSuccess(this)
          }
          neuralVad = if (newCfg.farFieldCapture) JarvisNeuralAudio.ensureVad(this) else null
          activeVadHook = if (neuralVad != null) {
            { slice, nf -> JarvisNeuralAudio.detectStreamingSpeech(neuralVad, slice, nf) }
          } else null
          if (prevCfg.voiceDenoiser != newCfg.voiceDenoiser) {
            if (newCfg.voiceDenoiser == "rnnoise") {
              JarvisNeuralAudio.releaseDenoiser()
            } else if (newCfg.farFieldCapture) {
              Thread { JarvisNeuralAudio.ensureDenoiser(this) }.start()
            }
          }
          if (prevCfg.micSourceMode != newCfg.micSourceMode ||
            prevCfg.bluetoothMicEnabled != newCfg.bluetoothMicEnabled ||
            prevCfg.farFieldCapture != newCfg.farFieldCapture ||
            prevCfg.audioCaptureFlow != newCfg.audioCaptureFlow
          ) {
            releaseRecorderQuietly(recorder)
            recorder = createAndStartRecorder(newCfg)
          }
          conditioner.resetNoiseProfile()
          JarvisNeuralAudio.resetVad()
          resetBurstAndPreRoll()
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
          val activeRec = recorder
          if (activeRec != null) {
            val pcm = JarvisVoiceBiometrics.captureEnrollmentPcm { buffer ->
              activeRec.read(buffer, 0, buffer.size)
            }
            JarvisEventBus.emit(
              "onVoiceBiometricsEvent",
              mapOf("status" to "processing", "speakerName" to enrollReq.speakerName)
            )
            enrollReq.result = JarvisVoiceBiometrics.enrollFromPcm(this, enrollReq.speakerName, pcm)
          } else {
            enrollReq.result = mapOf("success" to false, "message" to "Microphone unavailable.")
          }
          enrollReq.latch.countDown()
          resetBurstAndPreRoll()
          conditioner.resetNoiseProfile()
          wakeEngine?.reset()
          emitIdleStateForMode(System.currentTimeMillis())
          continue
        }

        val activeRec = recorder
        if (activeRec == null) {
          recorder = createAndStartRecorder(currentCfg)
          if (recorder == null) {
            recoveryFailures++
            if (recoveryFailures >= 5) {
              JarvisEventBus.emitState("error", "Microphone interrupted by system", "Could not reopen microphone")
              shutdownService()
              break
            }
            Thread.sleep(500)
          } else {
            consecutiveReadErrors = 0
            recoveryFailures = 0
            conditioner.resetNoiseProfile()
            JarvisNeuralAudio.resetVad()
            resetBurstAndPreRoll()
            wakeEngine?.reset()
          }
          continue
        }

        val read = activeRec.read(shortBuf, 0, shortBuf.size)
        if (read <= 0 || !activeRec.isRecording) {
          consecutiveReadErrors++
          if (read < 0 || consecutiveReadErrors >= 20 || !activeRec.isRecording) {
            Log.w(TAG, "Audio capture interrupted (read=$read); attempting recovery")
            releaseRecorderQuietly(recorder)
            recorder = null
            Thread.sleep(300)
            if (!running) break
            recorder = createAndStartRecorder(currentCfg)
            if (recorder == null) {
              recoveryFailures++
              if (recoveryFailures >= 5) {
                JarvisEventBus.emitState("error", "Microphone interrupted by system", "Could not reopen microphone")
                shutdownService()
                break
              }
              Thread.sleep(500)
            } else {
              consecutiveReadErrors = 0
              recoveryFailures = 0
              conditioner.resetNoiseProfile()
              JarvisNeuralAudio.resetVad()
              resetBurstAndPreRoll()
              wakeEngine?.reset()
            }
          } else {
            Thread.sleep(15)
          }
          continue
        }
        consecutiveReadErrors = 0
        recoveryFailures = 0

        if (speaker?.isSpeaking == true ||
          JarvisSpeechSpeaker.isAnySpeaking ||
          (System.currentTimeMillis() - JarvisSpeechSpeaker.lastSpeakEndedAtMs) < 280L
        ) {
          resetBurstAndPreRoll()
          continue
        }

        val now = System.currentTimeMillis()
        val metrics = conditioner.processFrame(
          shortBuf = shortBuf,
          count = read,
          outFloat = wakeFloatBuf,
          outConditionedPcm = conditionedShortBuf,
          farFieldMode = currentCfg.farFieldCapture,
          neuralVadHint = activeVadHook
        )
        val rawChunkCopy = shortBuf.copyOf(read)

        if (kwsContextRing.size >= 22) kwsContextRing.removeFirst()
        kwsContextRing.addLast(rawChunkCopy)

        if (metrics.isVoicedSpeech) {
          quietSinceMs = now
        } else if (now - quietSinceMs >= 20_000L) {
          wakeEngine?.reset()
          quietSinceMs = now
        }

        if (now - lastLevelEmit >= 85L) {
          lastLevelEmit = now
          JarvisEventBus.emitAudioLevel((metrics.conditionedRms * metrics.activeGain * 4.0f).coerceIn(0f, 1f))
        }

        // Check if 10-minute Stay-Awake timer just expired
        val isStayAwake = now < stayAwakeUntilMs
        if (wasStayAwake && !isStayAwake) {
          wasStayAwake = false
          resetBurstAndPreRoll()
          if (!currentCfg.alwaysAwake && !commandCaptureRequested) {
            Log.i(TAG, "10-minute awake session ended; returning to Standby.")
            shutdownService()
            break
          }
          syncWakeLock()
          emitIdleStateForMode(now)
        }

        // Path A: Manual Orb tap / Wake trigger / Barge-in
        if (commandCaptureRequested) {
          commandCaptureRequested = false
          Log.i(TAG, "Manual capture trigger activated (10m stay-awake)")
          resetBurstAndPreRoll()
          val deadline = System.currentTimeMillis() + STAY_AWAKE_MS
          stayAwakeUntilMs = deadline
          JarvisEventBus.stayAwakeUntilMs = deadline
          wasStayAwake = true
          syncWakeLock()

          JarvisPrefs.markSessionStart(this)
          try {
            handleWakeSession(
              recorder = activeRec,
              keyword = "manual_trigger",
              conditioner = conditioner,
              fromStayAwake = false
            )
          } finally {
            JarvisPrefs.clearSessionEnd(this)
          }
          if (!running) break
          currentCfg = JarvisPrefs.getConfig(this)
          val postNow = System.currentTimeMillis()
          if (!currentCfg.alwaysAwake && postNow >= stayAwakeUntilMs && !commandCaptureRequested) {
            shutdownService()
            break
          }
          drainStaleAudio(activeRec)
          quietSinceMs = postNow
          wakeEngine?.reset()
          wasStayAwake = postNow < stayAwakeUntilMs
          emitIdleStateForMode(postNow)
          continue
        }

        // Path B: Active 10-Minute Stay-Awake Continuous Command Listening (zero wake word required)
        if (isStayAwake) {
          wasStayAwake = true
          if (metrics.isVoicedSpeech) {
            voicedOnsetStreak++
            val strongOnset = metrics.conditionedRms >= (metrics.noiseFloorRms * 2.5f + 0.008f)
            if (voicedOnsetStreak >= 2 || strongOnset) {
              val seedChunks = ArrayList<Short>(preRoll.size * read + read)
              while (preRoll.isNotEmpty()) {
                val p = preRoll.removeFirst()
                for (s in p) seedChunks.add(s)
              }
              for (i in 0 until read) seedChunks.add(rawChunkCopy[i])
              resetBurstAndPreRoll()

              Log.i(TAG, "Stay-awake voice onset detected (${seedChunks.size} seed samples)")
              JarvisPrefs.markSessionStart(this)
              try {
                handleWakeSession(
                  recorder = activeRec,
                  keyword = "stay_awake",
                  conditioner = conditioner,
                  seedSpeechPcm = seedChunks.toShortArray(),
                  fromStayAwake = true
                )
              } finally {
                JarvisPrefs.clearSessionEnd(this)
              }
              if (!running) break
              currentCfg = JarvisPrefs.getConfig(this)
              val postNow = System.currentTimeMillis()
              if (!currentCfg.alwaysAwake && postNow >= stayAwakeUntilMs && !commandCaptureRequested) {
                shutdownService()
                break
              }
              drainStaleAudio(activeRec)
              quietSinceMs = postNow
              wakeEngine?.reset()
              wasStayAwake = postNow < stayAwakeUntilMs
              emitIdleStateForMode(postNow)
              continue
            } else {
              if (preRoll.size >= 8) preRoll.removeFirst()
              preRoll.addLast(rawChunkCopy)
            }
          } else {
            voicedOnsetStreak = 0
            if (preRoll.size >= 8) preRoll.removeFirst()
            preRoll.addLast(rawChunkCopy)
            if (now - lastNotifUpdateMs >= 25_000L) {
              lastNotifUpdateMs = now
              val remMin = ((stayAwakeUntilMs - now) / 60_000L + 1).coerceAtLeast(1)
              val msg = "Awake (${remMin}m left) — speak anytime, no wake word needed"
              updateNotification(msg)
              JarvisEventBus.emitState("listening_awake", msg)
            }
          }
          continue
        }

        // Path C: Standby Always-Awake — Dual KWS (Zipformer2 + Multi-Phrase Streaming STT Wake)
        val slice = if (read == wakeFloatBuf.size) wakeFloatBuf else wakeFloatBuf.copyOf(read)
        var detectedKeyword: String? = wakeEngine?.acceptAudio(slice)
        var wakeContextPcm: ShortArray? = if (detectedKeyword != null) snapshotChunks(kwsContextRing) else null
        var inlineCommand: String? = null
        var inlinePcm: ShortArray? = null
        var midWakeSeedPcm: ShortArray? = null

        val sttWakeAllowed = currentCfg.languageMode != "ta" || !ramProfile.lowRamDevice
        if (detectedKeyword == null && sttWakeAllowed) {
          if (metrics.isVoicedSpeech) {
            burstLastVoiceMs = now
            if (!burstSpeechStarted) {
              burstSpeechStarted = true
              burstMidChecked = false
              wakeBurstSamples.clear()
              while (preRoll.isNotEmpty()) {
                val prev = preRoll.removeFirst()
                for (s in prev) wakeBurstSamples.add(s)
              }
            }
          }

          if (burstSpeechStarted) {
            if (wakeBurstSamples.size < SAMPLE_RATE * 5) {
              for (i in 0 until read) wakeBurstSamples.add(rawChunkCopy[i])
            }

            // Mid-utterance check at ~1.65s so long requests like "Hey Jarvis can you tell me..." don't overflow or stall!
            if (!burstMidChecked && wakeBurstSamples.size >= (SAMPLE_RATE * 165) / 100) {
              burstMidChecked = true
              val prefixPcm = wakeBurstSamples.toShortArray()
              val heardPrefix = offlineStt?.transcribePcm(prefixPcm, farFieldMode = currentCfg.farFieldCapture)
              val prefixMatch = heardPrefix?.let { JarvisWakeWordEngine.matchWakeTranscript(it) }
              if (prefixMatch != null) {
                detectedKeyword = prefixMatch.keywordTag
                wakeContextPcm = prefixPcm
                // Continue capturing the live tail if user is still speaking!
                midWakeSeedPcm = if (prefixMatch.inlineCommand.isNullOrBlank()) null else prefixPcm
                if (!metrics.isVoicedSpeech && prefixMatch.inlineCommand != null) {
                  inlineCommand = prefixMatch.inlineCommand
                  inlinePcm = prefixPcm
                  midWakeSeedPcm = null
                }
                resetBurstAndPreRoll()
              }
            }

            // Normal end-of-burst STT wake check (after 320ms quiet)
            if (detectedKeyword == null && !metrics.isVoicedSpeech && now - burstLastVoiceMs >= 320L) {
              if (wakeBurstSamples.size >= SAMPLE_RATE / 3) {
                val burstPcm = wakeBurstSamples.toShortArray()
                resetBurstAndPreRoll()
                val heard = offlineStt?.transcribePcm(burstPcm, farFieldMode = currentCfg.farFieldCapture)
                val match = heard?.let { JarvisWakeWordEngine.matchWakeTranscript(it) }
                if (match != null) {
                  detectedKeyword = match.keywordTag
                  wakeContextPcm = burstPcm
                  inlineCommand = match.inlineCommand
                  if (inlineCommand != null) inlinePcm = burstPcm
                }
              } else {
                resetBurstAndPreRoll()
              }
            } else if (detectedKeyword == null && wakeBurstSamples.size >= SAMPLE_RATE * 5) {
              // Final cap check at 5s before clearing
              val burstPcm = wakeBurstSamples.toShortArray()
              resetBurstAndPreRoll()
              val heard = offlineStt?.transcribePcm(burstPcm, farFieldMode = currentCfg.farFieldCapture)
              val match = heard?.let { JarvisWakeWordEngine.matchWakeTranscript(it) }
              if (match != null) {
                detectedKeyword = match.keywordTag
                wakeContextPcm = burstPcm
                inlineCommand = match.inlineCommand
                if (inlineCommand != null) inlinePcm = burstPcm
              }
            }
          } else {
            if (preRoll.size >= 8) preRoll.removeFirst()
            preRoll.addLast(rawChunkCopy)
          }
        } else if (detectedKeyword != null) {
          resetBurstAndPreRoll()
        }

        if (detectedKeyword != null) {
          Log.i(TAG, "Wake triggered via $detectedKeyword (inline=${inlineCommand != null})")
          resetBurstAndPreRoll()
          val deadline = System.currentTimeMillis() + STAY_AWAKE_MS
          stayAwakeUntilMs = deadline
          JarvisEventBus.stayAwakeUntilMs = deadline
          wasStayAwake = true
          syncWakeLock()

          JarvisPrefs.markSessionStart(this)
          try {
            handleWakeSession(
              recorder = activeRec,
              keyword = detectedKeyword,
              conditioner = conditioner,
              preCapturedCommand = inlineCommand,
              preCapturedPcm = inlinePcm,
              seedSpeechPcm = midWakeSeedPcm,
              wakeContextPcm = wakeContextPcm,
              fromStayAwake = false
            )
          } finally {
            JarvisPrefs.clearSessionEnd(this)
          }
          if (!running) break
          currentCfg = JarvisPrefs.getConfig(this)
          val postNow = System.currentTimeMillis()
          if (!currentCfg.alwaysAwake && postNow >= stayAwakeUntilMs && !commandCaptureRequested) {
            shutdownService()
            break
          }
          drainStaleAudio(activeRec)
          quietSinceMs = postNow
          wakeEngine?.reset()
          wasStayAwake = postNow < stayAwakeUntilMs
          emitIdleStateForMode(postNow)
        }
      }
    } catch (e: Throwable) {
      Log.e(TAG, "Audio loop terminated", e)
      if (running) {
        JarvisEventBus.emitState("error", "Audio service interrupted", e.message)
      }
    } finally {
      releaseRecorderQuietly(recorder)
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

  private fun handleWakeSession(
    recorder: PcmRecorder,
    keyword: String,
    conditioner: JarvisAudioDsp.StreamingConditioner,
    preCapturedCommand: String? = null,
    preCapturedPcm: ShortArray? = null,
    seedSpeechPcm: ShortArray? = null,
    wakeContextPcm: ShortArray? = null,
    fromStayAwake: Boolean = false
  ) {
    cancelCurrentInteraction = false
    val pausedBgMusic = JarvisMusicPlayer.pauseForVoiceSession()
    try {
      if (!fromStayAwake) {
        JarvisEventBus.emitWakeWord(keyword)
      }
      val cfg = JarvisPrefs.getConfig(this)
      val tamilPref = cfg.languageMode == "ta"

      var spokenCommandText: String? = null
      var commandPcm: ShortArray? = null

      if (!preCapturedCommand.isNullOrBlank() && preCapturedPcm != null) {
        spokenCommandText = preCapturedCommand.trim()
        commandPcm = preCapturedPcm
      } else {
        JarvisEventBus.emitState("listening_command", if (fromStayAwake) "Listening..." else "Listening for your command...")
        updateNotification("Listening for command...")
        overlay?.show(
          if (fromStayAwake) "J.A.R.V.I.S // AWAKE 10M" else "J.A.R.V.I.S // LISTENING",
          "Go ahead, I'm listening...",
          Color.parseColor("#00E5FF")
        )

        val duckReq = requestTransientDuckFocus()
        val rawPcm = try {
          val shouldBeep = !fromStayAwake && seedSpeechPcm == null
          if (shouldBeep) playWakeBeep()
          recordCommandWithVad(
            recorder = recorder,
            conditioner = conditioner,
            cfg = cfg,
            initialPcm = seedSpeechPcm,
            alreadyStarted = seedSpeechPcm != null,
            skipBeepFrames = if (shouldBeep) 2 else 0
          )
        } finally {
          abandonDuckFocus(duckReq)
        }
        if (cancelCurrentInteraction) {
          overlay?.hide()
          return
        }
        commandPcm = rawPcm
      }

      val capturedPcm = commandPcm ?: ShortArray(0)
      if (capturedPcm.isEmpty() && spokenCommandText.isNullOrBlank()) {
        if (fromStayAwake) {
          overlay?.hide()
          return
        }
        val emptyReply = if (tamilPref) {
          "சொல்லுங்க பாஸ், நான் கேட்டுட்டு இருக்கேன்."
        } else {
          "Ready whenever you are, boss — I'll stay awake for 10 minutes."
        }
        val assistantLog = JarvisPrefs.appendLog(this, "assistant", emptyReply, source = "voice")
        JarvisEventBus.emitLog(assistantLog)
        if (cfg.speakResponses) speakReplyWithDucking(emptyReply)
        overlay?.hide()
        return
      }

      // Refresh 10-minute timer on active voice interaction
      val refreshedDeadline = System.currentTimeMillis() + STAY_AWAKE_MS
      stayAwakeUntilMs = refreshedDeadline
      JarvisEventBus.stayAwakeUntilMs = refreshedDeadline

      // Voice Biometrics verification (combine wake context when short command follows wake word)
      val bioPcm = if (capturedPcm.size < SAMPLE_RATE && wakeContextPcm != null && wakeContextPcm.isNotEmpty()) {
        ShortArray(wakeContextPcm.size + capturedPcm.size).also { merged ->
          System.arraycopy(wakeContextPcm, 0, merged, 0, wakeContextPcm.size)
          System.arraycopy(capturedPcm, 0, merged, wakeContextPcm.size, capturedPcm.size)
        }
      } else {
        capturedPcm
      }
      val verification = JarvisVoiceBiometrics.verifySpeaker(this, bioPcm)
      if (!verification.authorized) {
        if (fromStayAwake && verification.reason == "speech_too_short") {
          overlay?.hide()
          return
        }
        overlay?.show("J.A.R.V.I.S // VOICE DENIED", "Unrecognized voice — command blocked", Color.parseColor("#FF5252"))
        val blockedReply = if (tamilPref) {
          "அனுமதி மறுக்கப்பட்டது. உங்கள் குரல் அங்கீகரிக்கப்படவில்லை."
        } else {
          "Hold on — I don't recognize that voice, so I'm keeping things locked."
        }
        val log = JarvisPrefs.appendLog(this, "assistant", blockedReply, source = "voice", actions = listOf("voice_biometrics:blocked"))
        JarvisEventBus.emitLog(log)
        if (cfg.speakResponses) speakReplyWithDucking(blockedReply)
        overlay?.hide()
        return
      }

      JarvisEventBus.emitState(
        "thinking",
        verification.speakerName?.let { "Verified ($it) — Thinking..." } ?: "Thinking..."
      )
      updateNotification("Processing...")
      overlay?.show(
        verification.speakerName?.let { "J.A.R.V.I.S // $it" } ?: "J.A.R.V.I.S // THINKING",
        spokenCommandText ?: "Understanding...",
        Color.parseColor("#FFB300")
      )

      val conditionedSttPcm = if (capturedPcm.isNotEmpty()) {
        JarvisAudioDsp.preparePcmForStt(
          capturedPcm,
          leadSilenceMs = 180,
          trailSilenceMs = 240,
          farFieldMode = cfg.farFieldCapture,
          neuralDenoiser = if (cfg.farFieldCapture) {
            { samples ->
              JarvisNeuralAudio.denoiseUtterance(this, samples, cfg.voiceDenoiser)
            }
          } else {
            null
          }
        )
      } else {
        ShortArray(0)
      }

      // Fast-First Hybrid Resolution:
      // 1) If we already have spokenCommandText, OR fast local Moonshine decodes a clear local command -> run in <200ms!
      // 2) Otherwise prefer cloud multimodal WAV / Groq Whisper if online & configured (best accuracy for Tamil/names/open Qs)
      var localSpoken: String? = spokenCommandText?.let { rawCmd ->
        if (JarvisWakeWordEngine.isWakeFillerOnly(rawCmd)) {
          "__wake_only__"
        } else {
          JarvisWakeWordEngine.stripLeadingWakePhrase(rawCmd).ifBlank { rawCmd }
        }
      }
      if (localSpoken == null && conditionedSttPcm.isNotEmpty() && cfg.languageMode != "ta") {
        val decoded = offlineStt?.transcribePcm(conditionedSttPcm, prepareAudio = false)
        if (!decoded.isNullOrBlank()) {
          val stripped = JarvisWakeWordEngine.stripLeadingWakePhrase(decoded)
          localSpoken = if ((stripped.isBlank() && JarvisWakeWordEngine.matchWakeTranscript(decoded) != null) ||
            JarvisWakeWordEngine.isWakeFillerOnly(decoded)
          ) {
            "__wake_only__"
          } else {
            stripped.ifBlank { decoded }
          }
        }
      }

      // Guard against tiny filler/noise artifacts triggering unwanted LLM turns during 10m Stay-Awake
      if (fromStayAwake && localSpoken != null && localSpoken != "__wake_only__") {
        val tok = localSpoken.trim().lowercase()
        val isFiller = tok.length <= 2 && tok !in setOf("hi", "yo", "ok")
        val isNoiseWord = tok in setOf("uh", "um", "umm", "hmm", "hm", "ah", "er", "oh", "eh", "huh")
        if (isFiller || isNoiseWord) {
          localSpoken = null
          // Let fallback re-check only if cloud WAV might catch real non-English speech
          if (cfg.aiProvider == "offline" || (cfg.geminiApiKey.isBlank() && cfg.groqApiKey.isBlank())) {
            overlay?.hide()
            return
          }
        }
      }

      val lowRam = JarvisOfflineLlmBridge.getDeviceRamProfile(this).lowRamDevice
      var shouldExitStayAwake = false

      val brainResult: BrainResult = when {
        localSpoken == "__wake_only__" ||
          (!localSpoken.isNullOrBlank() && JarvisWakeWordEngine.isWakeFillerOnly(localSpoken)) -> {
          val ack = if (tamilPref) "சொல்லுங்க பாஸ், 10 நிமிஷம் கேட்டுட்டு இருக்கேன்." else "Awake and listening for 10 minutes, boss."
          BrainResult("Hey Jarvis", ack, emptyList())
        }
        !localSpoken.isNullOrBlank() && isSleepCommand(localSpoken) -> {
          shouldExitStayAwake = true
          BrainResult(
            localSpoken,
            if (tamilPref) "சரி பாஸ், நான் ஓய்வெடுக்கிறேன். தேவையானால் கூப்பிடுங்க." else "Standing by, boss. Say Hey Jarvis whenever you need me.",
            listOf("stay_awake:sleep")
          )
        }
        // Instant zero-latency local command match (flashlight, music, volume, brightness, open app, math, timers, etc.)
        !localSpoken.isNullOrBlank() -> {
          val fastOffline = JarvisBrain.tryOfflineCommand(this, localSpoken)
          if (fastOffline != null) {
            fastOffline
          } else {
            val wordCount = localSpoken.trim().split(Regex("\\s+")).size
            val useTextFastPath = (cfg.aiProvider == "groq" && (cfg.languageMode == "en" || wordCount >= 2)) ||
              (cfg.languageMode == "en" && wordCount >= 3)
            val cloudVoice = if (cfg.aiProvider != "offline" && !useTextFastPath &&
              conditionedSttPcm.isNotEmpty() && spokenCommandText == null
            ) {
              JarvisBrain.processVoiceWav(this, JarvisBrain.pcmToWav(conditionedSttPcm, SAMPLE_RATE))
            } else null

            when {
              cloudVoice != null -> {
                val cleanedTranscript = cloudVoice.transcript?.let {
                  JarvisWakeWordEngine.stripLeadingWakePhrase(it).ifBlank { it }
                } ?: localSpoken
                if (isSleepCommand(cleanedTranscript)) {
                  shouldExitStayAwake = true
                  BrainResult(
                    cleanedTranscript,
                    if (tamilPref) "சரி பாஸ், நான் ஓய்வெடுக்கிறேன்." else "Standing by, boss.",
                    listOf("stay_awake:sleep")
                  )
                } else {
                  cloudVoice.copy(transcript = cleanedTranscript)
                }
              }
              else -> {
                if (lowRam) {
                  offlineStt?.release()
                  JarvisVoiceBiometrics.release()
                }
                overlay?.show("J.A.R.V.I.S // RUNNING", localSpoken, Color.parseColor("#FFB300"))
                JarvisBrain.processText(this, localSpoken, source = "voice")
              }
            }
          }
        }
        else -> {
          // Local STT was blank or mode == "ta": check cloud WAV first, then Dolphin STT fallback
          val wav = if (conditionedSttPcm.isNotEmpty()) JarvisBrain.pcmToWav(conditionedSttPcm, SAMPLE_RATE) else ByteArray(0)
          val cloudVoice = if (cfg.aiProvider != "offline" && wav.isNotEmpty()) {
            JarvisBrain.processVoiceWav(this, wav)
          } else null

          if (cloudVoice != null) {
            val tr = cloudVoice.transcript?.let { JarvisWakeWordEngine.stripLeadingWakePhrase(it).ifBlank { it } }
            if (!tr.isNullOrBlank() && isSleepCommand(tr)) {
              shouldExitStayAwake = true
              BrainResult(
                tr,
                if (tamilPref) "சரி பாஸ், நான் ஓய்வெடுக்கிறேன்." else "Standing by, boss.",
                listOf("stay_awake:sleep")
              )
            } else {
              cloudVoice.copy(transcript = tr)
            }
          } else {
            val finalStt = if (conditionedSttPcm.isNotEmpty()) {
              offlineStt?.transcribePcm(conditionedSttPcm, prepareAudio = false)
            } else null

            if (lowRam) {
              offlineStt?.release()
              JarvisVoiceBiometrics.release()
            }

            val stripped = finalStt?.let { JarvisWakeWordEngine.stripLeadingWakePhrase(it).ifBlank { it } }
            when {
              !stripped.isNullOrBlank() && isSleepCommand(stripped) -> {
                shouldExitStayAwake = true
                BrainResult(
                  stripped,
                  if (tamilPref) "சரி பாஸ், நான் ஓய்வெடுக்கிறேன்." else "Standing by, boss.",
                  listOf("stay_awake:sleep")
                )
              }
              stripped.isNullOrBlank() || (stripped.trim().length <= 2 && stripped.trim().lowercase() !in setOf("hi", "yo", "ok")) -> {
                if (fromStayAwake) {
                  // Stay silently awake on unintelligible room noise bursts
                  overlay?.hide()
                  return
                }
                val hasCloudKey = cfg.geminiApiKey.isNotBlank() || cfg.groqApiKey.isNotBlank()
                BrainResult(
                  null,
                  if (hasCloudKey) {
                    JarvisBrain.networkIssueReply(cfg).reply
                  } else if (tamilPref) {
                    "மன்னிக்கவும் பாஸ், குரல் தெளிவா கேட்கலை — மறுபடியும் சொல்லுங்க?"
                  } else {
                    "Didn't catch that cleanly — go ahead again, I'm still listening."
                  },
                  emptyList()
                )
              }
              else -> {
                overlay?.show("J.A.R.V.I.S // RUNNING", stripped, Color.parseColor("#FFB300"))
                JarvisBrain.processText(this, stripped, source = "voice")
              }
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
        speakReplyWithDucking(brainResult.reply)
      }

      overlay?.hide()

      if (shouldExitStayAwake) {
        stayAwakeUntilMs = 0L
        JarvisEventBus.stayAwakeUntilMs = 0L
      } else {
        // Keep full 10-minute active listening window refreshed after every successful command!
        val nextDeadline = System.currentTimeMillis() + STAY_AWAKE_MS
        stayAwakeUntilMs = nextDeadline
        JarvisEventBus.stayAwakeUntilMs = nextDeadline
      }
    } finally {
      JarvisMusicPlayer.resumeAfterVoiceSession(this, pausedBgMusic)
    }
  }

  private fun speakReplyWithDucking(reply: String) {
    val speakDuck = requestTransientDuckFocus()
    try {
      speaker?.speakAndWait(reply)
    } finally {
      abandonDuckFocus(speakDuck)
    }
  }

  private fun recordCommandWithVad(
    recorder: PcmRecorder,
    conditioner: JarvisAudioDsp.StreamingConditioner,
    cfg: JarvisConfig = JarvisPrefs.getConfig(this),
    initialPcm: ShortArray? = null,
    alreadyStarted: Boolean = false,
    skipBeepFrames: Int = 0
  ): ShortArray {
    val chunk = ShortArray(FRAME_SIZE)
    val floatTmp = FloatArray(FRAME_SIZE)
    val conditionedOut = ShortArray(FRAME_SIZE)
    val preRollMaxChunks = 7 // ~560ms pre-roll preserves soft word onsets
    val preRoll = ArrayDeque<ShortArray>(preRollMaxChunks + 1)
    val collected = ArrayList<Short>(SAMPLE_RATE * 8)

    if (initialPcm != null && initialPcm.isNotEmpty()) {
      for (s in initialPcm) collected.add(s)
    }

    val startMs = System.currentTimeMillis()
    var speechStarted = alreadyStarted
    var consecutiveSpeechFrames = if (alreadyStarted) 2 else 0
    var activeSpeechSamples = if (alreadyStarted) SAMPLE_RATE / 6 else 0
    var lastVoiceMs = startMs
    var ignoredFrames = 0

    val maxWaitNoSpeechMs = 5200L
    val maxRecordMs = 13000L

    while (running && !cancelCurrentInteraction) {
      val read = recorder.read(chunk, 0, chunk.size)
      if (read < 0) break
      if (read == 0) {
        Thread.sleep(15)
        continue
      }

      if (ignoredFrames < skipBeepFrames) {
        ignoredFrames++
        continue
      }

      val now = System.currentTimeMillis()
      val metrics = conditioner.processFrame(chunk, read, floatTmp, conditionedOut, farFieldMode = cfg.farFieldCapture)
      JarvisEventBus.emitAudioLevel((metrics.conditionedRms * metrics.activeGain * 4.0f).coerceIn(0f, 1f))

      val rawCopy = chunk.copyOf(read)
      if (metrics.isVoicedSpeech) {
        consecutiveSpeechFrames++
        val strongOnset = metrics.conditionedRms >= (metrics.noiseFloorRms * 2.2f + 0.005f)
        if (speechStarted || consecutiveSpeechFrames >= 2 || strongOnset) {
          if (!speechStarted) {
            speechStarted = true
            while (preRoll.isNotEmpty()) {
              val prev = preRoll.removeFirst()
              for (s in prev) collected.add(s)
            }
          }
          lastVoiceMs = now
        }
      } else {
        consecutiveSpeechFrames = 0
      }

      if (speechStarted) {
        for (i in 0 until read) {
          collected.add(rawCopy[i])
        }
        activeSpeechSamples += read
      } else {
        if (preRoll.size >= preRollMaxChunks) preRoll.removeFirst()
        preRoll.addLast(rawCopy)
      }

      if (!speechStarted && now - startMs >= maxWaitNoSpeechMs) {
        return ShortArray(0)
      }
      val effectiveSilenceStopMs = if (activeSpeechSamples >= (SAMPLE_RATE * 3) / 4) 880L else 1200L
      if (speechStarted && now - lastVoiceMs >= effectiveSilenceStopMs) {
        break
      }
      if (now - startMs >= maxRecordMs) {
        break
      }
    }

    val minSamples = if (alreadyStarted) SAMPLE_RATE / 4 else SAMPLE_RATE / 3
    return if (speechStarted && collected.size >= minSamples) collected.toShortArray() else ShortArray(0)
  }

  private fun playWakeBeep() {
    if (JarvisOboeAudio.isRunning) {
      try {
        JarvisOboeAudio.playWakeBeep()
      } catch (error: Exception) {
        Log.e(TAG, "Oboe wake tone playback failed", error)
        JarvisEventBus.emitState("error", "Wake tone playback failed", error.message)
      }
      return
    }
    try {
      val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 35)
      tg.startTone(ToneGenerator.TONE_PROP_ACK, 55)
      Handler(Looper.getMainLooper()).postDelayed({
        try { tg.release() } catch (_: Throwable) {}
      }, 140)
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

    val sleepIntent = Intent(this, JarvisForegroundService::class.java).apply { action = ACTION_SLEEP }
    val sleepPi = PendingIntent.getService(
      this,
      4,
      sleepIntent,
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

    val nBuilder = builder
      .setContentTitle("J.A.R.V.I.S Active")
      .setContentText(statusText)
      .setSmallIcon(android.R.drawable.ic_btn_speak_now)
      .setOngoing(true)
      .setContentIntent(openPi)
      .addAction(Notification.Action.Builder(null, "Listen 10m", wakePi).build())

    if (stayAwakeUntilMs > System.currentTimeMillis()) {
      nBuilder.addAction(Notification.Action.Builder(null, "Sleep", sleepPi).build())
    }
    return nBuilder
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
    stayAwakeUntilMs = 0L
    JarvisEventBus.stayAwakeUntilMs = 0L
    JarvisEventBus.isServiceRunning = false
    JarvisEventBus.emitState("off", "Standby")
    overlay?.hide()
    speaker?.stop()
    JarvisMusicPlayer.stopAndRelease()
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
    if (level == TRIM_MEMORY_RUNNING_LOW || level == TRIM_MEMORY_RUNNING_CRITICAL || level >= TRIM_MEMORY_MODERATE) {
      offlineStt?.release()
      JarvisVoiceBiometrics.release()
    }
  }

  override fun onDestroy() {
    super.onDestroy()
    running = false
    stayAwakeUntilMs = 0L
    JarvisEventBus.stayAwakeUntilMs = 0L
    JarvisEventBus.isServiceRunning = false
    overlay?.hide()
    wakeEngine?.release()
    offlineStt?.release()
    JarvisVoiceBiometrics.release()
    speaker?.release()
    JarvisMusicPlayer.stopAndRelease()
    if (wakeLock?.isHeld == true) {
      try { wakeLock?.release() } catch (_: Throwable) {}
    }
  }

  override fun onBind(intent: Intent?): IBinder? = null
}
