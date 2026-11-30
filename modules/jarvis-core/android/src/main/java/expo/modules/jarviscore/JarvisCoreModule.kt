package expo.modules.jarviscore

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import expo.modules.interfaces.permissions.Permissions
import expo.modules.kotlin.Promise
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition

class JarvisCoreModule : Module() {
  private var speaker: JarvisSpeechSpeaker? = null

  private val busListener: (String, Map<String, Any?>) -> Unit = { eventName, payload ->
    try {
      sendEvent(eventName, payload)
    } catch (_: Throwable) {
    }
  }

  private val ctx: Context
    get() = appContext.reactContext ?: throw IllegalStateException("React context unavailable")

  override fun definition() = ModuleDefinition {
    Name("JarvisCore")

    Events(
      "onStateChange",
      "onWakeWord",
      "onAudioLevel",
      "onLogEntry",
      "onPermissionUpdate",
      "onOfflineLlmRequest",
      "onOfflineModelProgress",
      "onVoiceBiometricsEvent"
    )

    OnCreate {
      JarvisEventBus.addListener(busListener)
      val context = appContext.reactContext ?: return@OnCreate
      speaker = JarvisSpeechSpeaker(context)
      val cfg = JarvisPrefs.getConfig(context)
      val micOk = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.RECORD_AUDIO
      ) == PackageManager.PERMISSION_GRANTED
      if (cfg.alwaysAwake && micOk && !JarvisEventBus.isServiceRunning) {
        if (JarvisPrefs.consumeCrashRecoveryBlock(context)) {
          JarvisEventBus.emitState(
            "error",
            "Always-Awake paused after a previous crash",
            "Toggle Always Awake again to retry"
          )
        } else {
          JarvisForegroundService.start(context)
        }
      }
    }

    OnDestroy {
      JarvisEventBus.removeListener(busListener)
      speaker?.release()
      speaker = null
    }

    AsyncFunction("getStatus") {
      val context = ctx
      val micOk = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.RECORD_AUDIO
      ) == PackageManager.PERMISSION_GRANTED
      val notifPostOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.checkSelfPermission(
          context,
          Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
      } else true
      val contactsOk = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.READ_CONTACTS
      ) == PackageManager.PERMISSION_GRANTED
      val callOk = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.CALL_PHONE
      ) == PackageManager.PERMISSION_GRANTED
      val audioPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        Manifest.permission.READ_MEDIA_AUDIO
      } else {
        Manifest.permission.READ_EXTERNAL_STORAGE
      }
      val mediaAudioOk = ContextCompat.checkSelfPermission(context, audioPerm) == PackageManager.PERMISSION_GRANTED
      val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

      val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
      val batteryUnrestricted = pm.isIgnoringBatteryOptimizations(context.packageName)

      val assistantRole = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val rm = context.getSystemService(Context.ROLE_SERVICE) as RoleManager
        rm.isRoleHeld(RoleManager.ROLE_ASSISTANT)
      } else false

      val device = JarvisDeviceActions.getDeviceStatus(context)
        .plus("hasTamilTts" to (speaker?.hasTamilVoice() ?: false))
        .plus("activeMicLabel" to JarvisEventBus.activeMicLabel)
        .plus("neuralEnhanceReady" to (JarvisNeuralAudio.hasBundledDenoiser(context) || JarvisNeuralAudio.hasBundledVad(context)))
        .plus("rnnoiseReady" to JarvisRnnoise.isAvailable)
        .plus("oboeAec3Ready" to JarvisOboeAudio.isAvailable)
      val bluetoothOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        ContextCompat.checkSelfPermission(
          context,
          Manifest.permission.BLUETOOTH_CONNECT
        ) == PackageManager.PERMISSION_GRANTED
      } else true

      mapOf(
        "serviceRunning" to JarvisEventBus.isServiceRunning,
        "state" to JarvisEventBus.currentState,
        "statusText" to JarvisEventBus.lastStatusText,
        "error" to JarvisEventBus.lastError,
        "stayAwakeUntilMs" to JarvisEventBus.stayAwakeUntilMs.toDouble(),
        "device" to device,
        "permissions" to mapOf(
          "microphone" to micOk,
          "bluetoothConnect" to bluetoothOk,
          "notificationsPost" to notifPostOk,
          "accessibility" to JarvisAccessibilityService.isEnabled(),
          "notificationListener" to JarvisNotificationService.isEnabled(),
          "overlay" to Settings.canDrawOverlays(context),
          "batteryUnrestricted" to batteryUnrestricted,
          "defaultAssistant" to assistantRole,
          "contacts" to contactsOk,
          "callPhone" to callOk,
          "mediaAudio" to mediaAudioOk,
          "writeSettings" to Settings.System.canWrite(context),
          "dndPolicy" to nm.isNotificationPolicyAccessGranted
        )
      )
    }

    AsyncFunction("requestRuntimePermissions") { promise: Promise ->
      val perms = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        add(Manifest.permission.CALL_PHONE)
        add(Manifest.permission.READ_CONTACTS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
          add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
          add(Manifest.permission.POST_NOTIFICATIONS)
          add(Manifest.permission.READ_MEDIA_AUDIO)
        } else {
          add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
      }.toTypedArray()

      Permissions.askForPermissionsWithPermissionsManager(
        appContext.permissions,
        promise,
        *perms
      )
    }

    AsyncFunction("startAlwaysAwake") {
      val context = ctx
      val micOk = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.RECORD_AUDIO
      ) == PackageManager.PERMISSION_GRANTED
      if (!micOk) {
        return@AsyncFunction mapOf("started" to false, "reason" to "Microphone permission not granted.")
      }
      JarvisPrefs.resetCrashGuards(context)
      val started = JarvisForegroundService.start(context)
      if (!started) {
        return@AsyncFunction mapOf(
          "started" to false,
          "reason" to "Android blocked starting background microphone service."
        )
      }
      JarvisPrefs.setAlwaysAwake(context, true)
      mapOf("started" to true)
    }

    AsyncFunction("stopAlwaysAwake") {
      val context = ctx
      JarvisPrefs.resetCrashGuards(context)
      JarvisPrefs.setAlwaysAwake(context, false)
      JarvisForegroundService.stop(context)
      mapOf("stopped" to true)
    }

    AsyncFunction("triggerListenNow") {
      val context = ctx
      val micOk = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.RECORD_AUDIO
      ) == PackageManager.PERMISSION_GRANTED
      if (!micOk) {
        return@AsyncFunction mapOf("ok" to false, "reason" to "Microphone permission required.")
      }
      JarvisPrefs.resetCrashGuards(context)
      val ok = JarvisForegroundService.triggerListenNow(context)
      if (!ok) {
        return@AsyncFunction mapOf("ok" to false, "reason" to "Android blocked starting voice service.")
      }
      mapOf("ok" to true)
    }

    AsyncFunction("cancelActive") {
      val context = ctx
      if (JarvisEventBus.isServiceRunning) {
        val intent = Intent(context, JarvisForegroundService::class.java).apply {
          action = JarvisForegroundService.ACTION_CANCEL_ACTIVE
        }
        context.startService(intent)
      }
      speaker?.stop()
      true
    }

    // Manually extend stay-awake window (e.g., tap the orb)
    AsyncFunction("extendListening") {
      JarvisForegroundService.extendStayAwake(ctx)
      mapOf("ok" to true)
    }

    // Drop out of 10-minute stay-awake early back to wake-word standby (or off)
    AsyncFunction("sleepAwake") {
      JarvisForegroundService.sleepStayAwake(ctx)
      mapOf("ok" to true)
    }

    AsyncFunction("getConfig") {
      JarvisPrefs.toMap(JarvisPrefs.getConfig(ctx))
    }

    AsyncFunction("updateConfig") { patch: Map<String, Any?> ->
      val updated = JarvisPrefs.updateFromMap(ctx, patch)
      JarvisForegroundService.reloadConfig(ctx)
      JarvisPrefs.toMap(updated)
    }

    AsyncFunction("sendCommand") { text: String, speakReply: Boolean ->
      val context = ctx
      val userLog = JarvisPrefs.appendLog(context, "user", text.trim(), source = "text")
      JarvisEventBus.emitLog(userLog)

      val result = JarvisBrain.processText(context, text, source = "text")
      val aiLog = JarvisPrefs.appendLog(
        context,
        "assistant",
        result.reply,
        source = "text",
        actions = result.executedActions
      )
      JarvisEventBus.emitLog(aiLog)

      if (speakReply && JarvisPrefs.getConfig(context).speakResponses) {
        speaker?.speakAsync(result.reply)
      }

      mapOf(
        "reply" to result.reply,
        "actions" to result.executedActions
      )
    }

    AsyncFunction("executeOfflineActionJson") { actionJson: String ->
      val context = ctx
      val obj = org.json.JSONObject(actionJson)
      val out = JarvisActionExecutor.execute(context, obj)
      mapOf(
        "name" to out.name,
        "success" to out.success,
        "message" to out.message,
        "observation" to out.observation
      )
    }

    AsyncFunction("speakText") { text: String ->
      speaker?.speakAsync(text)
      true
    }

    AsyncFunction("stopSpeaking") {
      speaker?.stop()
      true
    }

    AsyncFunction("getAvailableVoices") {
      speaker?.getAvailableVoices() ?: emptyList<Map<String, Any?>>()
    }

    AsyncFunction("getLogs") {
      JarvisPrefs.getLogs(ctx)
    }

    AsyncFunction("clearLogs") {
      JarvisPrefs.clearLogs(ctx)
      true
    }

    AsyncFunction("fetchNews") { category: String, limit: Int ->
      JarvisDeviceActions.fetchNews(category, limit).map {
        mapOf(
          "title" to it.title,
          "source" to it.source,
          "summary" to it.summary,
          "url" to it.url,
          "publishedAt" to it.publishedAt
        )
      }
    }

    AsyncFunction("getNotifications") {
      JarvisNotificationService.getNotificationMaps()
    }

    AsyncFunction("getInstalledApps") {
      JarvisDeviceActions.listInstalledAppNames(ctx)
    }

    AsyncFunction("getScreenSnapshot") {
      JarvisAccessibilityService.instance?.getScreenSnapshot() ?: mapOf(
        "available" to false,
        "packageName" to "",
        "summary" to "Accessibility service is not enabled."
      )
    }

    AsyncFunction("runSpeedTest") {
      JarvisDiagnostics.runSpeedTest(ctx)
    }

    AsyncFunction("runFullDiagnostics") {
      JarvisDiagnostics.runFullDiagnostics(ctx)
    }

    AsyncFunction("autoResolveIssues") {
      JarvisDiagnostics.autoResolveIssues(ctx)
    }

    AsyncFunction("getOfflineModelStatus") {
      JarvisOfflineLlmBridge.getOfflineModelStatusMap(ctx)
    }

    AsyncFunction("prepareOfflineModel") {
      val path = JarvisOfflineLlmBridge.ensureModelExtracted(ctx)
      mapOf(
        "ready" to (path != null),
        "modelPath" to (path ?: "")
      )
    }

    AsyncFunction("downloadSmartModel") {
      JarvisOfflineLlmBridge.downloadSmartModel(ctx)
    }

    AsyncFunction("cancelSmartModelDownload") {
      JarvisOfflineLlmBridge.cancelSmartModelDownload()
      true
    }

    AsyncFunction("deleteSmartModel") {
      JarvisOfflineLlmBridge.deleteSmartModel(ctx)
    }

    AsyncFunction("getSpeakerProfiles") {
      JarvisVoiceBiometrics.getBiometricsStatus(ctx)
    }

    AsyncFunction("enrollSpeakerVoice") { speakerName: String ->
      val context = ctx
      val micOk = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.RECORD_AUDIO
      ) == PackageManager.PERMISSION_GRANTED
      if (!micOk) {
        return@AsyncFunction mapOf("success" to false, "message" to "Microphone permission is required to record your voice.")
      }
      JarvisForegroundService.enrollFromActiveOrStandalone(context, speakerName)
    }

    AsyncFunction("removeSpeakerProfile") { speakerName: String ->
      JarvisVoiceBiometrics.removeSpeaker(ctx, speakerName)
    }

    AsyncFunction("clearSpeakerProfiles") {
      JarvisVoiceBiometrics.clearAllSpeakers(ctx)
    }

    Function("resolveOfflineLlmRequest") { requestId: String, responseText: String ->
      JarvisOfflineLlmBridge.resolveRequest(requestId, responseText)
      true
    }

    AsyncFunction("openPermissionScreen") { kind: String ->
      val context = ctx
      when (kind.lowercase()) {
        "accessibility" -> JarvisDeviceActions.openSettingsPanel(context, "accessibility")
        "notifications" -> JarvisDeviceActions.openSettingsPanel(context, "notifications")
        "overlay" -> JarvisDeviceActions.openSettingsPanel(context, "overlay")
        "battery" -> {
          @SuppressLint("BatteryLife")
          val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
          }
          try {
            context.startActivity(intent)
          } catch (_: Throwable) {
            JarvisDeviceActions.openSettingsPanel(context, "battery")
          }
        }
        "assistant" -> {
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val rm = context.getSystemService(Context.ROLE_SERVICE) as RoleManager
            val activity = appContext.currentActivity
            if (!rm.isRoleHeld(RoleManager.ROLE_ASSISTANT) && activity != null) {
              val roleIntent = rm.createRequestRoleIntent(RoleManager.ROLE_ASSISTANT)
              activity.startActivityForResult(roleIntent, 4412)
              return@AsyncFunction true
            }
          }
          JarvisDeviceActions.openSettingsPanel(context, "assistant")
        }
        else -> JarvisDeviceActions.openSettingsPanel(context, kind)
      }
      true
    }
  }
}
