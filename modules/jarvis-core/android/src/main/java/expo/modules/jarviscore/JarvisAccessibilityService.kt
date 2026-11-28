package expo.modules.jarviscore

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class JarvisAccessibilityService : AccessibilityService() {
  companion object {
    @Volatile
    var instance: JarvisAccessibilityService? = null
      private set

    fun isEnabled(): Boolean = instance != null
  }

  override fun onServiceConnected() {
    super.onServiceConnected()
    instance = this
    JarvisEventBus.emit("onPermissionUpdate", mapOf("accessibility" to true))
  }

  override fun onAccessibilityEvent(event: AccessibilityEvent?) {
    // Active screen snapshots are read on-demand when Jarvis handles commands.
  }

  override fun onInterrupt() {
    // Required override
  }

  override fun onDestroy() {
    super.onDestroy()
    if (instance === this) {
      instance = null
    }
    JarvisEventBus.emit("onPermissionUpdate", mapOf("accessibility" to false))
  }

  fun getScreenSnapshot(maxNodes: Int = 75): Map<String, Any?> {
    val root = rootInActiveWindow
    if (root == null) {
      return mapOf(
        "available" to false,
        "packageName" to "",
        "summary" to "No active window visible (screen may be locked or empty)."
      )
    }

    val pkg = root.packageName?.toString() ?: ""
    val lines = mutableListOf<String>()
    val rect = Rect()

    fun walk(node: AccessibilityNodeInfo?, depth: Int) {
      if (node == null || lines.size >= maxNodes || depth > 18) return
      val text = node.text?.toString()?.trim()?.replace("\n", " ") ?: ""
      val desc = node.contentDescription?.toString()?.trim()?.replace("\n", " ") ?: ""
      val label = when {
        text.isNotEmpty() && desc.isNotEmpty() && text != desc -> "$text ($desc)"
        text.isNotEmpty() -> text
        desc.isNotEmpty() -> desc
        else -> ""
      }

      if (label.isNotEmpty() || node.isEditable || node.isClickable) {
        node.getBoundsInScreen(rect)
        val cx = rect.centerX()
        val cy = rect.centerY()
        if (rect.width() > 0 && rect.height() > 0 && (label.isNotEmpty() || node.isEditable)) {
          val flags = buildList {
            if (node.isClickable) add("clickable")
            if (node.isEditable) add("editable")
            if (node.isFocused) add("focused")
            if (node.isChecked) add("checked")
          }.joinToString(",")
          val flagStr = if (flags.isNotEmpty()) " [$flags]" else ""
          val cleanLabel = label.ifEmpty { "InputField" }.take(80)
          lines.add("- \"$cleanLabel\"$flagStr @($cx,$cy)")
        }
      }

      for (i in 0 until node.childCount) {
        walk(node.getChild(i), depth + 1)
      }
    }

    walk(root, 0)
    val summary = if (lines.isEmpty()) {
      "App: $pkg (no readable UI text nodes)"
    } else {
      "App: $pkg\n" + lines.joinToString("\n")
    }

    return mapOf(
      "available" to true,
      "packageName" to pkg,
      "nodeCount" to lines.size,
      "summary" to summary
    )
  }

  fun clickByText(query: String): Boolean {
    val root = rootInActiveWindow ?: return false
    val q = query.trim().lowercase()
    if (q.isEmpty()) return false

    val candidates = mutableListOf<AccessibilityNodeInfo>()

    fun search(node: AccessibilityNodeInfo?, depth: Int) {
      if (node == null || depth > 20) return
      val t = node.text?.toString()?.lowercase() ?: ""
      val d = node.contentDescription?.toString()?.lowercase() ?: ""
      if (t.contains(q) || d.contains(q)) {
        candidates.add(node)
      }
      for (i in 0 until node.childCount) {
        search(node.getChild(i), depth + 1)
      }
    }

    search(root, 0)
    if (candidates.isEmpty()) return false

    // Prefer exact match, then clickable match, otherwise gesture-tap bounds center
    val best = candidates.firstOrNull {
      val t = it.text?.toString()?.trim()?.lowercase() ?: ""
      val d = it.contentDescription?.toString()?.trim()?.lowercase() ?: ""
      t == q || d == q
    } ?: candidates.first()

    var cur: AccessibilityNodeInfo? = best
    repeat(5) {
      if (cur != null && cur!!.isClickable) {
        if (cur!!.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
          return true
        }
      }
      cur = cur?.parent
    }

    val rect = Rect()
    best.getBoundsInScreen(rect)
    if (rect.width() > 0 && rect.height() > 0) {
      return tapCoordinates(rect.centerX().toFloat(), rect.centerY().toFloat())
    }
    return false
  }

  fun typeText(text: String, targetQuery: String? = null): Boolean {
    val root = rootInActiveWindow ?: return false
    var target: AccessibilityNodeInfo? = null
    val q = targetQuery?.trim()?.lowercase()

    fun findEditable(node: AccessibilityNodeInfo?, depth: Int) {
      if (node == null || depth > 20 || target != null) return
      if (node.isEditable) {
        if (q.isNullOrEmpty()) {
          if (node.isFocused) target = node
        } else {
          val t = node.text?.toString()?.lowercase() ?: ""
          val d = node.contentDescription?.toString()?.lowercase() ?: ""
          val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            node.hintText?.toString()?.lowercase() ?: ""
          } else ""
          if (t.contains(q) || d.contains(q) || hint.contains(q)) {
            target = node
            return
          }
        }
      }
      for (i in 0 until node.childCount) {
        findEditable(node.getChild(i), depth + 1)
      }
    }

    findEditable(root, 0)
    if (target == null) {
      // Fallback to first editable field on screen
      fun findAnyEditable(node: AccessibilityNodeInfo?, depth: Int) {
        if (node == null || depth > 20 || target != null) return
        if (node.isEditable) {
          target = node
          return
        }
        for (i in 0 until node.childCount) {
          findAnyEditable(node.getChild(i), depth + 1)
        }
      }
      findAnyEditable(root, 0)
    }

    val editable = target ?: return false
    editable.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
    val args = Bundle().apply {
      putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
    }
    return editable.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
  }

  fun tapCoordinates(x: Float, y: Float): Boolean {
    val path = Path().apply { moveTo(x, y) }
    val stroke = GestureDescription.StrokeDescription(path, 0, 80)
    val gesture = GestureDescription.Builder().addStroke(stroke).build()
    return dispatchGesture(gesture, null, null)
  }

  fun scroll(direction: String): Boolean {
    val metrics = resources.displayMetrics
    val w = metrics.widthPixels.toFloat()
    val h = metrics.heightPixels.toFloat()
    val path = Path()
    when (direction.lowercase()) {
      "down" -> {
        path.moveTo(w * 0.5f, h * 0.72f)
        path.lineTo(w * 0.5f, h * 0.28f)
      }
      "up" -> {
        path.moveTo(w * 0.5f, h * 0.28f)
        path.lineTo(w * 0.5f, h * 0.72f)
      }
      "left" -> {
        path.moveTo(w * 0.80f, h * 0.5f)
        path.lineTo(w * 0.20f, h * 0.5f)
      }
      "right" -> {
        path.moveTo(w * 0.20f, h * 0.5f)
        path.lineTo(w * 0.80f, h * 0.5f)
      }
      else -> return false
    }
    val stroke = GestureDescription.StrokeDescription(path, 0, 260)
    val gesture = GestureDescription.Builder().addStroke(stroke).build()
    return dispatchGesture(gesture, null, null)
  }

  fun performSystemAction(action: String): Boolean {
    return when (action.lowercase()) {
      "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
      "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
      "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
      "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
      "quick_settings" -> performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
      "power_dialog" -> performGlobalAction(GLOBAL_ACTION_POWER_DIALOG)
      "lock_screen" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
      } else false
      "screenshot" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
      } else false
      else -> false
    }
  }
}
