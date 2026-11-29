package expo.modules.jarviscore

import android.content.Context
import org.json.JSONObject

data class ActionOutcome(
  val name: String,
  val success: Boolean,
  val message: String,
  val observation: String? = null
)

object JarvisActionExecutor {
  fun execute(context: Context, action: JSONObject): ActionOutcome {
    val type = action.optString("type").trim().lowercase()
    return when (type) {
      "open_app" -> {
        val target = action.optString("app").ifEmpty { action.optString("target") }
        val (ok, msg) = JarvisDeviceActions.openApp(context, target)
        ActionOutcome("open_app($target)", ok, msg)
      }

      "click_text" -> {
        val svc = JarvisAccessibilityService.instance
          ?: return ActionOutcome("click_text", false, "Accessibility service is not enabled.")
        val target = action.optString("text").ifEmpty { action.optString("target") }
        val ok = svc.clickByText(target)
        val msg = if (ok) "Tapped \"$target\"." else "Could not find \"$target\" on screen."
        ActionOutcome("click_text($target)", ok, msg)
      }

      "type_text" -> {
        val svc = JarvisAccessibilityService.instance
          ?: return ActionOutcome("type_text", false, "Accessibility service is not enabled.")
        val text = action.optString("text")
        val target = action.optString("target").ifBlank { null }
        val ok = svc.typeText(text, target)
        val msg = if (ok) "Typed text." else "No editable input field found on screen."
        ActionOutcome("type_text", ok, msg)
      }

      "tap_xy" -> {
        val svc = JarvisAccessibilityService.instance
          ?: return ActionOutcome("tap_xy", false, "Accessibility service is not enabled.")
        val x = action.optDouble("x", -1.0).toFloat()
        val y = action.optDouble("y", -1.0).toFloat()
        if (x < 0f || y < 0f) return ActionOutcome("tap_xy", false, "Invalid coordinates.")
        val ok = svc.tapCoordinates(x, y)
        ActionOutcome("tap_xy(${x.toInt()},${y.toInt()})", ok, if (ok) "Tapped screen." else "Tap failed.")
      }

      "scroll" -> {
        val svc = JarvisAccessibilityService.instance
          ?: return ActionOutcome("scroll", false, "Accessibility service is not enabled.")
        val dir = action.optString("direction", "down")
        val ok = svc.scroll(dir)
        ActionOutcome("scroll($dir)", ok, if (ok) "Scrolled $dir." else "Scroll failed.")
      }

      "system_action" -> {
        val svc = JarvisAccessibilityService.instance
          ?: return ActionOutcome("system_action", false, "Accessibility service is not enabled.")
        val cmd = action.optString("action").ifEmpty { action.optString("target") }
        val ok = svc.performSystemAction(cmd)
        ActionOutcome("system_action($cmd)", ok, if (ok) "Executed $cmd." else "Action $cmd unsupported.")
      }

      "flashlight" -> {
        val stateStr = action.optString("state", "toggle").lowercase()
        when (stateStr) {
          "sos" -> {
            val (ok, msg) = JarvisDeviceActions.blinkFlashlight(context, sos = true)
            ActionOutcome("flashlight(sos)", ok, msg)
          }
          "blink", "strobe" -> {
            val (ok, msg) = JarvisDeviceActions.blinkFlashlight(context, sos = false)
            ActionOutcome("flashlight(blink)", ok, msg)
          }
          else -> {
            val state: Boolean? = when (stateStr) {
              "on", "true" -> true
              "off", "false" -> false
              else -> null
            }
            val (ok, msg) = JarvisDeviceActions.toggleFlashlight(context, state)
            ActionOutcome("flashlight($stateStr)", ok, msg)
          }
        }
      }

      "volume" -> {
        val op = action.optString("action", "status")
        val pct = if (action.has("percent")) action.optInt("percent", 50) else null
        val (ok, msg) = JarvisDeviceActions.controlVolume(context, op, pct)
        ActionOutcome("volume($op)", ok, msg)
      }

      "call" -> {
        val target = action.optString("target").ifEmpty { action.optString("number") }
        val direct = action.optBoolean("direct", true)
        val (ok, msg) = JarvisDeviceActions.callTarget(context, target, direct)
        ActionOutcome("call($target)", ok, msg)
      }

      "send_message" -> {
        val recipient = action.optString("recipient").ifEmpty { action.optString("target") }
        val text = action.optString("text")
        val app = action.optString("app", "sms")
        val (ok, msg) = JarvisDeviceActions.sendMessageApp(context, recipient, text, app)
        ActionOutcome("send_message($app)", ok, msg)
      }

      "set_alarm" -> {
        val h = action.optInt("hour", 7)
        val m = action.optInt("minute", 0)
        val label = action.optString("label", "Jarvis Alarm")
        val (ok, msg) = JarvisDeviceActions.setAlarm(context, h, m, label)
        ActionOutcome("set_alarm($h:$m)", ok, msg)
      }

      "set_timer" -> {
        val secs = action.optInt("seconds", 60)
        val label = action.optString("label", "Jarvis Timer")
        val (ok, msg) = JarvisDeviceActions.setTimer(context, secs, label)
        ActionOutcome("set_timer(${secs}s)", ok, msg)
      }

      "open_settings" -> {
        val panel = action.optString("panel", "general")
        val (ok, msg) = JarvisDeviceActions.openSettingsPanel(context, panel)
        ActionOutcome("open_settings($panel)", ok, msg)
      }

      "web_search" -> {
        val query = action.optString("query")
        val (ok, msg) = JarvisDeviceActions.webSearch(context, query)
        ActionOutcome("web_search", ok, msg)
      }

      "web_fact" -> {
        val query = action.optString("query")
        val answer = JarvisDeviceActions.fetchWebSummary(query)
        if (answer != null) {
          ActionOutcome("web_fact", true, answer, observation = answer)
        } else {
          ActionOutcome("web_fact", false, "Could not fetch an instant web answer for $query.")
        }
      }

      "play_youtube" -> {
        val query = action.optString("query")
        val (ok, msg) = JarvisDeviceActions.playYouTube(context, query)
        ActionOutcome("play_youtube", ok, msg)
      }

      "media" -> {
        val op = action.optString("action", "play")
        val query = action.optString("query").ifBlank { action.optString("song") }
        val platform = action.optString("platform")
        val (ok, msg) = JarvisDeviceActions.controlMedia(context, op, query, platform)
        ActionOutcome("media($op)", ok, msg)
      }

      "brightness" -> {
        val op = action.optString("action", "set")
        val pct = if (action.has("percent")) action.optInt("percent", 50) else null
        val (ok, msg) = JarvisDeviceActions.controlBrightness(context, op, pct)
        ActionOutcome("brightness($op)", ok, msg)
      }

      "dnd" -> {
        val enabled = action.optBoolean("enabled", true)
        val (ok, msg) = JarvisDeviceActions.controlDoNotDisturb(context, enabled)
        ActionOutcome("dnd($enabled)", ok, msg)
      }

      "open_url" -> {
        val url = action.optString("url")
        val (ok, msg) = JarvisDeviceActions.openUrl(context, url)
        ActionOutcome("open_url", ok, msg)
      }

      "speed_test" -> {
        val res = JarvisDiagnostics.runSpeedTest(context)
        val summary = res["summary"]?.toString() ?: "Speed test completed."
        ActionOutcome("speed_test", res["connected"] == true, summary, observation = summary)
      }

      "diagnose_phone" -> {
        val res = JarvisDiagnostics.runFullDiagnostics(context)
        val summary = res["summary"]?.toString() ?: "Diagnostics complete."
        ActionOutcome("diagnose_phone", true, summary, observation = summary)
      }

      "auto_fix" -> {
        val res = JarvisDiagnostics.autoResolveIssues(context)
        val summary = res["summary"]?.toString() ?: "Auto-repair complete."
        ActionOutcome("auto_fix", true, summary, observation = summary)
      }

      "read_screen" -> {
        val svc = JarvisAccessibilityService.instance
          ?: return ActionOutcome("read_screen", false, "Accessibility service is not enabled.")
        val snap = svc.getScreenSnapshot()
        val summary = snap["summary"]?.toString() ?: "Screen unavailable."
        ActionOutcome("read_screen", true, "Screen read.", observation = summary)
      }

      "read_news" -> {
        val cat = action.optString("category").ifBlank { JarvisPrefs.getConfig(context).newsCategory }
        val limit = action.optInt("limit", 5).coerceIn(1, 8)
        val articles = JarvisDeviceActions.fetchNews(cat, limit)
        if (articles.isEmpty()) {
          ActionOutcome("read_news($cat)", false, "Could not load news headlines right now because internet is unavailable.")
        } else {
          val obs = articles.mapIndexed { idx, a ->
            "${idx + 1}. ${a.title} — ${a.summary}"
          }.joinToString("\n")
          ActionOutcome("read_news($cat)", true, "Loaded ${articles.size} headlines.", observation = obs)
        }
      }

      "read_notifications" -> {
        if (!JarvisNotificationService.isEnabled()) {
          ActionOutcome("read_notifications", false, "Notification listener permission is not enabled.")
        } else {
          val obs = JarvisNotificationService.getReadableSummary(5)
          ActionOutcome("read_notifications", true, obs, observation = obs)
        }
      }

      "reply_notification" -> {
        val target = action.optString("target")
        val text = action.optString("text")
        val ok = JarvisNotificationService.replyToLatest(target, text)
        val msg = if (ok) "Reply sent." else "Could not find a replyable notification matching \"$target\"."
        ActionOutcome("reply_notification", ok, msg)
      }

      "device_status" -> {
        val st = JarvisDeviceActions.getDeviceStatus(context)
        val msg = "Battery is at ${st["batteryPercent"]}%${if (st["isCharging"] == true) " and charging" else ""}, " +
          "network is ${st["network"]}, and it's ${st["dateTime"]}."
        ActionOutcome("device_status", true, msg, observation = msg)
      }

      else -> ActionOutcome("unknown($type)", false, "Unsupported action type: $type")
    }
  }
}
