package expo.modules.jarviscore

import android.app.Activity
import android.os.Bundle

/**
 * Handles system Assistant button / swipe-corner invocations when Jarvis holds ROLE_ASSISTANT.
 */
class JarvisAssistActivity : Activity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val cfg = JarvisPrefs.getConfig(this)
    if (cfg.alwaysAwake || JarvisEventBus.isServiceRunning) {
      JarvisForegroundService.triggerListenNow(this)
    } else {
      val launch = packageManager.getLaunchIntentForPackage(packageName)?.apply {
        putExtra("jarvis_trigger_listen", true)
      }
      if (launch != null) startActivity(launch)
    }
    finish()
  }
}
