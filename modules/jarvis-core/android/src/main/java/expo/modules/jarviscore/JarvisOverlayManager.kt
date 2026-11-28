package expo.modules.jarviscore

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Translucent floating Iron Man HUD banner shown on top of any app when Jarvis wakes up.
 */
class JarvisOverlayManager(
  private val context: Context,
  private val onCancelTap: () -> Unit
) {
  private val mainHandler = Handler(Looper.getMainLooper())
  private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
  private var overlayView: LinearLayout? = null
  private var titleView: TextView? = null
  private var subtitleView: TextView? = null
  private var dotView: View? = null

  private fun dp(value: Int): Int =
    TypedValue.applyDimension(
      TypedValue.COMPLEX_UNIT_DIP,
      value.toFloat(),
      context.resources.displayMetrics
    ).toInt()

  fun show(status: String, detail: String = "", accentColor: Int = Color.parseColor("#00E5FF")) {
    if (!JarvisPrefs.getConfig(context).overlayEnabled) return
    if (!Settings.canDrawOverlays(context)) return

    mainHandler.post {
      try {
        if (overlayView == null) {
          val container = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = GradientDrawable().apply {
              setColor(Color.parseColor("#E607111E"))
              cornerRadius = dp(24).toFloat()
              setStroke(dp(1), Color.parseColor("#8000E5FF"))
            }
            elevation = dp(10).toFloat()
            setOnClickListener {
              onCancelTap()
              hide()
            }
          }

          val dot = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(12), dp(12)).apply {
              marginEnd = dp(12)
            }
            background = GradientDrawable().apply {
              shape = GradientDrawable.OVAL
              setColor(accentColor)
            }
          }

          val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
          }

          val title = TextView(context).apply {
            text = status
            setTextColor(Color.parseColor("#E0F7FA"))
            textSize = 13f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
          }

          val subtitle = TextView(context).apply {
            text = detail
            setTextColor(Color.parseColor("#90CAF9"))
            textSize = 12f
            maxLines = 2
            visibility = if (detail.isNotEmpty()) View.VISIBLE else View.GONE
          }

          val closeHint = TextView(context).apply {
            text = "TAP TO STOP"
            setTextColor(Color.parseColor("#64B5F6"))
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setPadding(dp(10), 0, 0, 0)
          }

          textCol.addView(title)
          textCol.addView(subtitle)
          container.addView(dot)
          container.addView(textCol)
          container.addView(closeHint)

          val params = WindowManager.LayoutParams(
            (context.resources.displayMetrics.widthPixels * 0.90f).toInt(),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
              WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
              WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
            PixelFormat.TRANSLUCENT
          ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(44)
          }

          windowManager.addView(container, params)
          overlayView = container
          titleView = title
          subtitleView = subtitle
          dotView = dot
        } else {
          titleView?.text = status
          subtitleView?.text = detail
          subtitleView?.visibility = if (detail.isNotEmpty()) View.VISIBLE else View.GONE
          (dotView?.background as? GradientDrawable)?.setColor(accentColor)
        }
      } catch (_: Throwable) {
      }
    }
  }

  fun hide() {
    mainHandler.post {
      val view = overlayView ?: return@post
      try {
        windowManager.removeView(view)
      } catch (_: Throwable) {
      }
      overlayView = null
      titleView = null
      subtitleView = null
      dotView = null
    }
  }
}
