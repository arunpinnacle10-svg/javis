package expo.modules.jarviscore

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class JarvisBootReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent?) {
    val action = intent?.action ?: return
    if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
      val cfg = JarvisPrefs.getConfig(context)
      if (cfg.alwaysAwake && cfg.autoStartOnBoot && !JarvisPrefs.shouldBlockAutoStart(context)) {
        JarvisForegroundService.start(context)
      }
    }
  }
}
