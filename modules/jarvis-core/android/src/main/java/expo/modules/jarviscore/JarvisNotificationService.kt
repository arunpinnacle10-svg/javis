package expo.modules.jarviscore

import android.app.Notification
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.util.concurrent.CopyOnWriteArrayList

data class CachedNotification(
  val key: String,
  val packageName: String,
  val appName: String,
  val title: String,
  val text: String,
  val timestamp: Long,
  val replyAction: Notification.Action?,
  val remoteInput: RemoteInput?
)

class JarvisNotificationService : NotificationListenerService() {
  companion object {
    @Volatile
    var instance: JarvisNotificationService? = null
      private set

    private val notifications = CopyOnWriteArrayList<CachedNotification>()
    private const val MAX_ITEMS = 25

    fun isEnabled(): Boolean = instance != null

    fun getNotificationMaps(): List<Map<String, Any?>> =
      notifications.map {
        mapOf(
          "key" to it.key,
          "packageName" to it.packageName,
          "appName" to it.appName,
          "title" to it.title,
          "text" to it.text,
          "timestamp" to it.timestamp,
          "canReply" to (it.replyAction != null && it.remoteInput != null)
        )
      }

    fun getReadableSummary(limit: Int = 5): String {
      if (notifications.isEmpty()) return "You have no recent notifications."
      return notifications.take(limit).mapIndexed { index, n ->
        "${index + 1}. ${n.appName} from ${n.title}: ${n.text}"
      }.joinToString(". ")
    }

    fun replyToLatest(query: String, message: String): Boolean {
      val q = query.trim().lowercase()
      val match = if (q.isEmpty()) {
        notifications.firstOrNull { it.replyAction != null && it.remoteInput != null }
      } else {
        notifications.firstOrNull {
          it.replyAction != null && it.remoteInput != null &&
            (it.title.lowercase().contains(q) || it.appName.lowercase().contains(q))
        }
      } ?: return false

      val ctx = instance ?: return false
      val action = match.replyAction ?: return false
      val remoteInput = match.remoteInput ?: return false
      return try {
        val intent = Intent()
        val bundle = Bundle().apply {
          putCharSequence(remoteInput.resultKey, message)
        }
        RemoteInput.addResultsToIntent(arrayOf(remoteInput), intent, bundle)
        action.actionIntent.send(ctx, 0, intent)
        true
      } catch (_: Throwable) {
        false
      }
    }

    fun clearAll(): Boolean {
      val svc = instance ?: return false
      return try {
        svc.cancelAllNotifications()
        notifications.clear()
        true
      } catch (_: Throwable) {
        false
      }
    }
  }

  override fun onListenerConnected() {
    super.onListenerConnected()
    instance = this
    refreshActive()
    JarvisEventBus.emit("onPermissionUpdate", mapOf("notifications" to true))
  }

  override fun onListenerDisconnected() {
    super.onListenerDisconnected()
    if (instance === this) instance = null
    JarvisEventBus.emit("onPermissionUpdate", mapOf("notifications" to false))
  }

  override fun onNotificationPosted(sbn: StatusBarNotification?) {
    if (sbn == null || sbn.packageName == packageName) return
    addOrUpdate(sbn)
  }

  override fun onNotificationRemoved(sbn: StatusBarNotification?) {
    if (sbn == null) return
    notifications.removeAll { it.key == sbn.key }
  }

  private fun refreshActive() {
    try {
      notifications.clear()
      activeNotifications?.forEach {
        if (it.packageName != packageName) addOrUpdate(it)
      }
    } catch (_: Throwable) {
    }
  }

  private fun addOrUpdate(sbn: StatusBarNotification) {
    val n = sbn.notification ?: return
    if ((n.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
    val extras = n.extras ?: return
    val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim() ?: ""
    val text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
      ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString()?.trim() ?: ""
    if (title.isEmpty() && text.isEmpty()) return

    val pm = applicationContext.packageManager
    val appName = try {
      val info = pm.getApplicationInfo(sbn.packageName, 0)
      pm.getApplicationLabel(info).toString()
    } catch (_: Throwable) {
      sbn.packageName
    }

    var replyAction: Notification.Action? = null
    var remoteInput: RemoteInput? = null
    n.actions?.forEach { act ->
      act.remoteInputs?.forEach { ri ->
        if (replyAction == null) {
          replyAction = act
          remoteInput = ri
        }
      }
    }

    notifications.removeAll { it.key == sbn.key }
    notifications.add(
      0,
      CachedNotification(
        key = sbn.key,
        packageName = sbn.packageName,
        appName = appName,
        title = title.ifEmpty { appName },
        text = text.take(240),
        timestamp = sbn.postTime,
        replyAction = replyAction,
        remoteInput = remoteInput
      )
    )
    while (notifications.size > MAX_ITEMS) {
      notifications.removeAt(notifications.size - 1)
    }
  }
}
