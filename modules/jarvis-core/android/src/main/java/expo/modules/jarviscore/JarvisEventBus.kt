package expo.modules.jarviscore

import java.util.concurrent.CopyOnWriteArrayList

object JarvisEventBus {
  @Volatile
  var currentState: String = "off"
    private set

  @Volatile
  var lastStatusText: String = "Standby"
    private set

  @Volatile
  var lastError: String? = null
    private set

  @Volatile
  var stayAwakeUntilMs: Long = 0L

  @Volatile
  var isServiceRunning: Boolean = false

  @Volatile
  var activeMicLabel: String = ""

  private val listeners = CopyOnWriteArrayList<(String, Map<String, Any?>) -> Unit>()

  fun addListener(listener: (String, Map<String, Any?>) -> Unit) {
    listeners.add(listener)
  }

  fun removeListener(listener: (String, Map<String, Any?>) -> Unit) {
    listeners.remove(listener)
  }

  fun hasListeners(): Boolean = listeners.isNotEmpty()

  fun emitState(state: String, statusText: String = "", error: String? = null) {
    currentState = state
    if (statusText.isNotEmpty()) lastStatusText = statusText
    lastError = error
    val payload = mapOf(
      "state" to state,
      "statusText" to lastStatusText,
      "error" to error,
      "serviceRunning" to isServiceRunning,
      "stayAwakeUntilMs" to stayAwakeUntilMs.toDouble()
    )
    emit("onStateChange", payload)
  }

  fun emitWakeWord(keyword: String) {
    emit("onWakeWord", mapOf("keyword" to keyword, "timestamp" to System.currentTimeMillis()))
  }

  fun emitAudioLevel(level: Float) {
    emit("onAudioLevel", mapOf("level" to level.toDouble()))
  }

  fun emitLog(entry: Map<String, Any?>) {
    emit("onLogEntry", entry)
  }

  fun emit(eventName: String, payload: Map<String, Any?>) {
    for (listener in listeners) {
      try {
        listener(eventName, payload)
      } catch (_: Throwable) {
      }
    }
  }
}
