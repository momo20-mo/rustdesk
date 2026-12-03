package com.carriez.flutter_hbb

/**
 * Draws the controller's pointer operations as red ink strokes on the
 * controlled (host) Android device, inside the system bar insets.
 *
 * Strokes are fed from [MainService.rustPointerInput], which is invoked for
 * every remote pointer event regardless of whether the accessibility
 * ([InputService]) permission is granted, so the ink is shown even without
 * control permission. The overlay window is not touchable, so it never
 * interferes with normal input handling.
 */

import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import ffi.FFI
import kotlin.math.max

private const val INK_LOG_TAG = "inkService"
private const val INK_OPTION_ENABLE = "enable-ink-annotation"
// A finished stroke stays on screen for this long before it disappears.
private const val INK_STROKE_KEEP_MS = 6000L
private const val INK_POLL_INTERVAL_MS = 1000L
private const val INK_START_THROTTLE_MS = 1000L
private const val INK_IDLE_END_MS = 400L

class InkOverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private var inkView: InkView? = null
    private val handler = Handler(Looper.getMainLooper())

    // Last tracked pointer position (screen pixels), same tracking as [InputService].
    private var mouseX = 0
    private var mouseY = 0
    private val endIdleStrokeRunnable = Runnable {
        inkView?.endCurrentStroke()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        handler.post(pollRunnable)
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        handler.removeCallbacksAndMessages(null)
        removeOverlay()
        super.onDestroy()
    }

    // The overlay window is created lazily and removed as soon as the option is
    // turned off, mirroring how FloatingWindowService tracks its options.
    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!isInkEnabled()) {
                removeOverlay()
                stopSelf()
                return
            }
            addOverlay()
            handler.postDelayed(this, INK_POLL_INTERVAL_MS)
        }
    }

    private fun addOverlay() {
        if (inkView != null) {
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            Log.w(INK_LOG_TAG, "SYSTEM_ALERT_WINDOW is not granted")
            return
        }
        try {
            val view = InkView(this)
            // Keep the window inside the system bar insets: laying it over the
            // notification/navigation bar makes some devices misplace the
            // overlay (offset ink). The window stays click-through.
            val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else
                    @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
                flags,
                PixelFormat.TRANSLUCENT
            )
            params.gravity = Gravity.TOP or Gravity.START
            windowManager.addView(view, params)
            inkView = view
        } catch (e: Exception) {
            Log.e(INK_LOG_TAG, "addOverlay failed: $e")
        }
    }

    private fun removeOverlay() {
        inkView?.let {
            it.clear()
            try {
                windowManager.removeView(it)
            } catch (e: Exception) {
                Log.d(INK_LOG_TAG, "removeOverlay failed: $e")
            }
        }
        inkView = null
    }

    /**
     * Handle a remote pointer event. [kind] is 1 for mouse and 0 for touch, the
     * same protocol as [InputService]; [mask] is the button/phase mask.
     */
    private fun handlePointer(kind: Int, mask: Int, x: Int, y: Int) {
        handler.post {
            val view = inkView ?: return@post
            when (kind) {
                0 -> handleTouchInput(view, mask, x, y)
                1 -> handleMouseInput(view, mask, x, y)
            }
        }
    }

    private fun handleMouseInput(view: InkView, mask: Int, x: Int, y: Int) {
        when (mask) {
            0, LEFT_MOVE -> {
                mouseX = max(0, x) * SCREEN_INFO.scale
                mouseY = max(0, y) * SCREEN_INFO.scale
                view.trackMove(mouseX.toFloat(), mouseY.toFloat())
                handler.removeCallbacks(endIdleStrokeRunnable)
                handler.postDelayed(endIdleStrokeRunnable, INK_IDLE_END_MS)
            }
            LEFT_DOWN -> {
                handler.removeCallbacks(endIdleStrokeRunnable)
                view.beginStroke(mouseX.toFloat(), mouseY.toFloat())
            }
            LEFT_UP -> {
                handler.removeCallbacks(endIdleStrokeRunnable)
                view.endStroke(mouseX.toFloat(), mouseY.toFloat())
            }
        }
    }

    private fun handleTouchInput(view: InkView, mask: Int, x: Int, y: Int) {
        when (mask) {
            TOUCH_PAN_START -> {
                mouseX = max(0, x) * SCREEN_INFO.scale
                mouseY = max(0, y) * SCREEN_INFO.scale
                view.beginStroke(mouseX.toFloat(), mouseY.toFloat())
            }
            TOUCH_PAN_UPDATE -> {
                mouseX -= x * SCREEN_INFO.scale
                mouseY -= y * SCREEN_INFO.scale
                mouseX = max(0, mouseX)
                mouseY = max(0, mouseY)
                view.extendStroke(mouseX.toFloat(), mouseY.toFloat())
            }
            TOUCH_PAN_END -> {
                mouseX = max(0, x) * SCREEN_INFO.scale
                mouseY = max(0, y) * SCREEN_INFO.scale
                view.endStroke(mouseX.toFloat(), mouseY.toFloat())
            }
        }
    }

    companion object {
        @Volatile
        private var instance: InkOverlayService? = null
        private var lastStartAttempt = 0L

        /** Entry point called from [MainService.rustPointerInput] for every remote pointer event. */
        fun onPointerInput(context: Context, kind: Int, mask: Int, x: Int, y: Int) {
            val service = instance
            if (service != null) {
                service.handlePointer(kind, mask, x, y)
                return
            }
            // Throttle the (re)start attempts so a disabled option does not make every
            // pointer event pay for the FFI/start-service round trip.
            val now = System.currentTimeMillis()
            if (now - lastStartAttempt < INK_START_THROTTLE_MS) {
                return
            }
            lastStartAttempt = now
            if (isInkEnabled()) {
                try {
                    context.startService(Intent(context, InkOverlayService::class.java))
                } catch (e: Exception) {
                    Log.e(INK_LOG_TAG, "startService failed: $e")
                }
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, InkOverlayService::class.java))
            } catch (e: Exception) {
                Log.d(INK_LOG_TAG, "stopService failed: $e")
            }
        }

        private fun isInkEnabled(): Boolean {
            return try {
                // Same rule as option2bool() for an "enable-" prefixed option: only "N" disables it.
                FFI.getLocalOption(INK_OPTION_ENABLE) != "N"
            } catch (e: Exception) {
                false
            }
        }
    }

    /**
     * Full-screen, click-through view that accumulates red strokes. Each stroke
     * is removed [INK_STROKE_KEEP_MS] after it is finished.
     */
    private class InkView(context: Context) : View(context) {

        private val strokeWidthPx = 4f * resources.displayMetrics.density

        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.RED
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = strokeWidthPx
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.RED
            style = Paint.Style.FILL
        }

        private val strokes = ArrayList<Stroke>()
        private var current: Stroke? = null
        private val handler = Handler(Looper.getMainLooper())
        private val loc = IntArray(2)

        fun beginStroke(x: Float, y: Float) {
            // A new stroke starting before the previous one was released (a dropped
            // up event) still has to expire.
            current?.let { finish(it) }
            val stroke = Stroke().apply {
                path.moveTo(x, y)
                startX = x
                startY = y
                lastX = x
                lastY = y
                pointCount = 1
            }
            strokes.add(stroke)
            current = stroke
            invalidate()
        }

        fun trackMove(x: Float, y: Float) {
            if (current == null) beginStroke(x, y) else extendStroke(x, y)
        }

        fun endCurrentStroke() {
            current?.let { endStroke(it.lastX, it.lastY) }
        }

        fun extendStroke(x: Float, y: Float) {
            val stroke = current ?: return
            if (x == stroke.lastX && y == stroke.lastY) {
                return
            }
            stroke.path.lineTo(x, y)
            stroke.lastX = x
            stroke.lastY = y
            stroke.pointCount++
            invalidate()
        }

        fun endStroke(x: Float, y: Float) {
            val stroke = current ?: return
            extendStroke(x, y)
            current = null
            finish(stroke)
        }

        private fun finish(stroke: Stroke) {
            handler.postDelayed({
                strokes.remove(stroke)
                invalidate()
                if (strokes.isEmpty() && current == null) {
                    InkOverlayService.instance?.removeOverlay()
                }
            }, INK_STROKE_KEEP_MS)
        }

        fun clear() {
            handler.removeCallbacksAndMessages(null)
            strokes.clear()
            current = null
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            // Strokes are stored in absolute screen coordinates (the same space
            // used by the accessibility gestures). The window is laid out inside
            // the system bars, so shift the canvas by the window position to keep
            // the ink aligned; points inside the bars fall outside and are clipped.
            getLocationOnScreen(loc)
            canvas.save()
            canvas.translate(-loc[0].toFloat(), -loc[1].toFloat())
            for (stroke in strokes) {
                if (stroke.pointCount <= 1) {
                    // A tap (down + up without movement) is drawn as a dot.
                    canvas.drawCircle(stroke.startX, stroke.startY, strokeWidthPx / 2f, dotPaint)
                } else {
                    canvas.drawPath(stroke.path, strokePaint)
                }
            }
            canvas.restore()
        }

        private class Stroke {
            val path = Path()
            var startX = 0f
            var startY = 0f
            var lastX = 0f
            var lastY = 0f
            var pointCount = 0
        }
    }
}
