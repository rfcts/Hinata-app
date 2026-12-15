package com.hinata.companion

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.Locale

class HinataAccessibilityService : AccessibilityService() {

    data class UiTarget(val label: String, val requiresConfirmation: Boolean)

    companion object {
        const val PREFS = "hinata"
        const val KEY_AUTOMATION_ARMED = "automation_armed"

        @Volatile
        private var connectedService: HinataAccessibilityService? = null
        private val actionStates = ConcurrentHashMap<String, String>()

        fun isConnected(): Boolean = connectedService != null

        fun actionStatus(actionId: String): String = actionStates[actionId] ?: "unknown"

        fun cancelAction(actionId: String): Boolean {
            if (!validActionId(actionId) || actionStates[actionId] != "pending") return false
            val service = connectedService ?: return false
            Handler(Looper.getMainLooper()).post {
                if (actionStates[actionId] != "pending") return@post
                if (service.confirmationActionId == actionId) {
                    service.hideActionConfirmation("cancelled")
                } else {
                    setActionStatus(actionId, "cancelled")
                }
            }
            return true
        }

        fun setArmed(context: Context, armed: Boolean) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_AUTOMATION_ARMED, armed)
                .apply()
            connectedService?.setAutomationArmed(armed)
        }

        fun isArmed(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_AUTOMATION_ARMED, false)

        fun readVisibleUi(): String = connectedService?.visibleUiJson() ?: "[]"

        fun movePointerTo(x: Int, y: Int): Boolean = connectedService?.movePointer(x, y) ?: false

        fun requestTap(actionId: String, x: Int, y: Int): Boolean =
            connectedService?.requestTap(actionId, x, y) ?: false

        fun requestSwipe(actionId: String, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean =
            connectedService?.requestSwipe(actionId, x1, y1, x2, y2, durationMs) ?: false

        fun requestTypeText(actionId: String, text: String): Boolean =
            connectedService?.requestTypeText(actionId, text) ?: false

        private fun validActionId(actionId: String): Boolean =
            actionId.length == 36 && actionId.matches(Regex("[a-fA-F0-9-]+"))

        private fun setActionStatus(actionId: String, status: String) {
            if (!validActionId(actionId)) return
            actionStates[actionId] = status
            if (actionStates.size > 64) {
                val oldKeys = actionStates.keys.take(actionStates.size - 64)
                oldKeys.forEach(actionStates::remove)
            }
        }
    }

    private lateinit var windowManager: WindowManager
    private var cursorView: CursorView? = null
    private var cursorParams: WindowManager.LayoutParams? = null
    private var stopBadge: TextView? = null
    private var stopBadgeParams: WindowManager.LayoutParams? = null
    private var confirmationOverlay: View? = null
    private var confirmationActionId: String? = null
    private var armed = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        connectedService = this
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        setAutomationArmed(isArmed(this))
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() {
        setAutomationArmed(false)
    }

    fun setAutomationArmed(enabled: Boolean) {
        armed = enabled
        if (enabled) showOverlays() else hideOverlays()
    }

    fun visibleUiJson(): String {
        if (!armed) return "[]"
        val root = rootInActiveWindow ?: return "[]"
        val nodes = JSONArray()
        appendVisibleNodes(root, nodes, 0)
        return nodes.toString()
    }

    private fun appendVisibleNodes(node: AccessibilityNodeInfo, output: JSONArray, depth: Int) {
        if (depth > 12 || output.length() >= 150 || !node.isVisibleToUser) return

        val sensitive = node.isPassword || node.isEditable
        val text = if (sensitive) "" else node.text?.toString()?.trim().orEmpty()
        val description = if (node.isPassword) "" else node.contentDescription?.toString()?.trim().orEmpty()
        if (text.isNotEmpty() || description.isNotEmpty() || node.isClickable || node.isEditable) {
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            output.put(
                JSONObject()
                    .put("text", text.take(500))
                    .put("description", description.take(500))
                    .put("packageName", node.packageName?.toString().orEmpty())
                    .put("className", node.className?.toString().orEmpty())
                    .put("clickable", node.isClickable)
                    .put("editable", node.isEditable)
                    .put("sensitive", sensitive)
                    .put("bounds", JSONArray().put(bounds.left).put(bounds.top).put(bounds.right).put(bounds.bottom))
            )
        }

        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            appendVisibleNodes(child, output, depth + 1)
        }
    }

    private fun findTargetAt(x: Int, y: Int): UiTarget? {
        if (!armed) return null
        val root = rootInActiveWindow ?: return null
        val node = findSmallestNodeAt(root, x, y, 0) ?: return null
        var target = node
        var ancestor = node.parent
        while (ancestor != null && !target.isClickable && !target.isEditable) {
            target = ancestor
            ancestor = ancestor.parent
        }

        val label = when {
            target.isPassword -> "password field"
            target.isEditable -> "text input field"
            else -> listOfNotNull(
                target.text?.toString()?.trim()?.takeIf(String::isNotEmpty),
                target.contentDescription?.toString()?.trim()?.takeIf(String::isNotEmpty)
            ).distinct().joinToString(" ").ifBlank { "unlabeled screen element" }
        }

        return UiTarget(label.take(120), target.isEditable || target.isPassword || isRiskyLabel(label))
    }

    private fun findSmallestNodeAt(
        node: AccessibilityNodeInfo,
        x: Int,
        y: Int,
        depth: Int
    ): AccessibilityNodeInfo? {
        if (depth > 18) return null
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        if (!bounds.contains(x, y)) return null

        var best: AccessibilityNodeInfo? = node
        var bestArea = bounds.width().toLong() * bounds.height().toLong()
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            val candidate = findSmallestNodeAt(child, x, y, depth + 1) ?: continue
            val childBounds = Rect()
            candidate.getBoundsInScreen(childBounds)
            val area = childBounds.width().toLong() * childBounds.height().toLong()
            if (area <= bestArea) {
                best = candidate
                bestArea = area
            }
        }
        return best
    }

    private fun isRiskyLabel(label: String): Boolean {
        val normalized = label.lowercase(Locale.ROOT)
        val riskyTerms = listOf(
            "pay", "payment", "upi", "bank", "transfer", "send", "delete", "remove",
            "buy", "purchase", "order", "submit", "confirm", "post", "publish", "share",
            "call", "subscribe", "install", "uninstall", "log out", "logout", "password",
            "otp", "withdraw", "book", "message", "save", "continue", "next", "okay",
            "approve", "accept", "allow", "checkout", "create account", "sign up",
            "login", "log in", "bhej", "hatao", "mitao", "kharid", "bhugtan"
        )
        return riskyTerms.any(normalized::contains)
    }

    private fun movePointer(x: Int, y: Int): Boolean {
        if (!armed) return false
        showOverlays()
        val params = cursorParams ?: return false
        val size = resources.displayMetrics.density * 14
        params.x = (x - size / 2).toInt().coerceAtLeast(0)
        params.y = (y - size / 2).toInt().coerceAtLeast(0)
        return try {
            windowManager.updateViewLayout(cursorView, params)
            true
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    private fun performTap(actionId: String, x: Int, y: Int): Boolean {
        if (!armed) {
            setActionStatus(actionId, "failed")
            return false
        }
        movePointer(x, y)
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val accepted = dispatchGesture(
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 80))
                .build(),
            object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    setActionStatus(actionId, "completed")
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    setActionStatus(actionId, "failed")
                }
            },
            null
        )
        setActionStatus(actionId, if (accepted) "running" else "failed")
        return accepted
    }

    private fun performSwipe(actionId: String, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean {
        if (!armed) {
            setActionStatus(actionId, "failed")
            return false
        }
        movePointer(x1, y1)
        val path = Path().apply {
            moveTo(x1.toFloat(), y1.toFloat())
            lineTo(x2.toFloat(), y2.toFloat())
        }
        val accepted = dispatchGesture(
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
                .build(),
            object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    setActionStatus(actionId, "completed")
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    setActionStatus(actionId, "failed")
                }
            },
            null
        )
        setActionStatus(actionId, if (accepted) "running" else "failed")
        return accepted
    }

    private fun performTypeText(text: String): Boolean {
        if (!armed || text.length > 500) return false
        val root = rootInActiveWindow ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        if (!focused.isEditable) return false
        return focused.performAction(
            AccessibilityNodeInfo.ACTION_SET_TEXT,
            Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        )
    }

    private fun requestTap(actionId: String, x: Int, y: Int): Boolean {
        if (!armed || !validActionId(actionId)) return false
        setActionStatus(actionId, "pending")
        val target = findTargetAt(x, y)
        if (target == null || target.requiresConfirmation) {
            val label = target?.label ?: "an unlabeled screen element"
            return showActionConfirmation(actionId, "Tap $label?") { performTap(actionId, x, y) }
        }
        return performTap(actionId, x, y)
    }

    private fun requestSwipe(actionId: String, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean {
        if (!armed || !validActionId(actionId)) return false
        setActionStatus(actionId, "pending")
        val target = findTargetAt(x1, y1)
        if (target == null || target.requiresConfirmation) {
            val label = target?.label ?: "an unlabeled screen area"
            return showActionConfirmation(actionId, "Swipe from $label?") {
                performSwipe(actionId, x1, y1, x2, y2, durationMs)
            }
        }
        return performSwipe(actionId, x1, y1, x2, y2, durationMs)
    }

    private fun requestTypeText(actionId: String, text: String): Boolean {
        if (!armed || !validActionId(actionId) || text.isBlank() || text.length > 500) return false
        setActionStatus(actionId, "pending")
        return showActionConfirmation(actionId, "Enter this text in the focused field?\n\n$text") {
            setActionStatus(actionId, if (performTypeText(text)) "completed" else "failed")
        }
    }

    private fun showActionConfirmation(actionId: String, message: String, onApprove: () -> Unit): Boolean {
        if (confirmationOverlay != null || !armed) {
            setActionStatus(actionId, "failed")
            return false
        }

        val density = resources.displayMetrics.density
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * density).toInt(), (16 * density).toInt(), (20 * density).toInt(), (16 * density).toInt())
            setBackgroundColor(Color.WHITE)
            elevation = 12 * density
        }
        val label = TextView(this).apply {
            text = "Hinata wants permission\n\n$message"
            textSize = 16f
            setTextColor(Color.BLACK)
        }
        panel.addView(label)

        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        val cancel = Button(this).apply {
            text = "Cancel"
            setOnClickListener { hideActionConfirmation("denied") }
        }
        val approve = Button(this).apply {
            text = "Allow once"
            setOnClickListener {
                hideActionConfirmation()
                if (armed) onApprove()
            }
        }
        buttons.addView(cancel)
        buttons.addView(approve)
        panel.addView(buttons)

        val frame = FrameLayout(this).apply {
            setPadding((16 * density).toInt(), (16 * density).toInt(), (16 * density).toInt(), (16 * density).toInt())
            setBackgroundColor(Color.argb(150, 0, 0, 0))
            addView(
                panel,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER
                )
            )
        }
        val params = WindowManager.LayoutParams(
            (resources.displayMetrics.widthPixels * 0.92f).toInt(),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = (resources.displayMetrics.heightPixels * 0.32f).toInt()
        }
        try {
            windowManager.addView(frame, params)
            confirmationOverlay = frame
            confirmationActionId = actionId
            return true
        } catch (_: SecurityException) {
            setActionStatus(actionId, "failed")
            Toast.makeText(this, "Could not show action approval. No action was performed.", Toast.LENGTH_LONG).show()
            return false
        }
    }

    private fun hideActionConfirmation(status: String? = null) {
        confirmationActionId?.let { actionId ->
            if (status != null) setActionStatus(actionId, status)
        }
        confirmationOverlay?.let {
            try {
                windowManager.removeView(it)
            } catch (_: IllegalArgumentException) {
                Unit
            }
        }
        confirmationOverlay = null
        confirmationActionId = null
    }

    private fun showOverlays() {
        if (cursorView == null) {
            val size = (14 * resources.displayMetrics.density).toInt()
            val view = CursorView()
            val params = WindowManager.LayoutParams(
                size,
                size,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
            }
            try {
                windowManager.addView(view, params)
                cursorView = view
                cursorParams = params
            } catch (_: SecurityException) {
                return
            }
        }

        if (stopBadge == null) {
            val badge = TextView(this).apply {
                text = "H  STOP"
                textSize = 12f
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.rgb(185, 28, 28))
                gravity = Gravity.CENTER
                setPadding(12, 8, 12, 8)
                setOnClickListener {
                    setArmed(this@HinataAccessibilityService, false)
                }
            }
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                y = (48 * resources.displayMetrics.density).toInt()
            }
            try {
                windowManager.addView(badge, params)
                stopBadge = badge
                stopBadgeParams = params
            } catch (_: SecurityException) {
                Unit
            }
        }
    }

    private fun hideOverlays() {
        hideActionConfirmation("denied")
        cursorView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: IllegalArgumentException) {
                Unit
            }
        }
        cursorView = null
        cursorParams = null
        stopBadge?.let {
            try {
                windowManager.removeView(it)
            } catch (_: IllegalArgumentException) {
                Unit
            }
        }
        stopBadge = null
        stopBadgeParams = null
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        getSharedPreferences(PREFS, MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTOMATION_ARMED, false)
            .apply()
        connectedService = null
        armed = false
        hideOverlays()
        return super.onUnbind(intent)
    }

    private inner class CursorView : android.view.View(this@HinataAccessibilityService) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(236, 72, 153)
            style = Paint.Style.FILL
        }
        private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 2f
        }

        override fun onDraw(canvas: Canvas) {
            val radius = width.coerceAtMost(height) / 2f
            canvas.drawCircle(width / 2f, height / 2f, radius - 1f, paint)
            canvas.drawCircle(width / 2f, height / 2f, radius - 1f, outline)
        }
    }
}
