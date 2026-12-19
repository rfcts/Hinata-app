package com.hinata.companion

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.Display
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
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

class HinataAccessibilityService : AccessibilityService() {

    data class UiTarget(val label: String, val requiresConfirmation: Boolean)

    companion object {
        const val PREFS = "hinata"
        const val KEY_AUTOMATION_ARMED = "automation_armed"

        private const val MAX_UI_NODES = 250
        private const val MAX_UI_DEPTH = 16
        private const val MAX_SCREENSHOT_DIM = 960

        @Volatile private var connectedService: HinataAccessibilityService? = null
        @Volatile var onArmedChanged: ((Boolean) -> Unit)? = null
        private val actionStates = ConcurrentHashMap<String, String>()
        private val mainHandler = Handler(Looper.getMainLooper())

        fun isConnected(): Boolean = connectedService != null

        fun actionStatus(actionId: String): String = actionStates[actionId] ?: "unknown"

        fun cancelAction(actionId: String): Boolean {
            if (!validActionId(actionId) || actionStates[actionId] != "pending") return false
            val service = connectedService ?: return false
            mainHandler.post {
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
            mainHandler.post { onArmedChanged?.invoke(armed) }
        }

        fun isArmed(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_AUTOMATION_ARMED, false)

        fun getForegroundPackage(): String =
            connectedService?.currentForegroundPackage().orEmpty()

        fun readVisibleUi(): String = connectedService?.visibleUiJson() ?: "[]"

        fun movePointerTo(x: Int, y: Int): Boolean = connectedService?.movePointer(x, y) ?: false

        fun requestTap(actionId: String, x: Int, y: Int): Boolean =
            connectedService?.requestTap(actionId, x, y) ?: false

        fun requestLongPress(actionId: String, x: Int, y: Int, durationMs: Long): Boolean =
            connectedService?.requestLongPress(actionId, x, y, durationMs) ?: false

        fun requestSwipe(actionId: String, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean =
            connectedService?.requestSwipe(actionId, x1, y1, x2, y2, durationMs) ?: false

        fun requestPinch(
            actionId: String,
            cx: Int,
            cy: Int,
            startRadius: Int,
            endRadius: Int,
            durationMs: Long
        ): Boolean =
            connectedService?.requestPinch(actionId, cx, cy, startRadius, endRadius, durationMs) ?: false

        fun requestScroll(actionId: String, direction: String): Boolean =
            connectedService?.requestScroll(actionId, direction) ?: false

        fun requestClickByText(actionId: String, query: String, exact: Boolean): Boolean =
            connectedService?.requestClickByText(actionId, query, exact) ?: false

        fun requestTypeText(
            actionId: String,
            text: String,
            fieldHint: String = "",
            clearFirst: Boolean = true,
            submit: Boolean = false
        ): Boolean =
            connectedService?.requestTypeText(actionId, text, fieldHint, clearFirst, submit) ?: false

        fun pressEnter(): Boolean = connectedService?.performImeEnter() ?: false

        fun clearFocusedText(): Boolean = connectedService?.performClearFocusedText() ?: false

        fun performGlobal(action: String): Boolean = connectedService?.performGlobalActionByName(action) ?: false

        fun captureScreenshotBase64(callback: (String) -> Unit) {
            val service = connectedService
            if (service == null) {
                callback("")
                return
            }
            service.takeScreenshotToBase64(callback)
        }

        private fun validActionId(actionId: String): Boolean =
            actionId.length == 36 && actionId.matches(Regex("[a-fA-F0-9-]+"))

        private fun setActionStatus(actionId: String, status: String) {
            if (!validActionId(actionId)) return
            actionStates[actionId] = status
            if (actionStates.size > 100) {
                val oldKeys = actionStates.keys.take(actionStates.size - 100)
                oldKeys.forEach(actionStates::remove)
            }
        }
    }

    private lateinit var windowManager: WindowManager
    private var cursorView: CursorView? = null
    private var cursorParams: WindowManager.LayoutParams? = null
    private var stopBadge: TextView? = null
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
        setArmed(this, false)
    }

    fun setAutomationArmed(enabled: Boolean) {
        armed = enabled
        mainHandler.post {
            if (enabled) showOverlays() else hideOverlays()
        }
    }

    private fun currentForegroundPackage(): String {
        return try {
            rootInActiveWindow?.packageName?.toString().orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    fun visibleUiJson(): String {
        if (!armed) return "[]"
        val root = rootInActiveWindow ?: return "[]"
        val nodes = JSONArray()
        appendVisibleNodes(root, nodes, 0)
        return nodes.toString()
    }

    private fun appendVisibleNodes(node: AccessibilityNodeInfo, output: JSONArray, depth: Int) {
        if (depth > MAX_UI_DEPTH || output.length() >= MAX_UI_NODES) return
        if (!node.isVisibleToUser) return

        val sensitive = node.isPassword
        val text = if (sensitive) "" else node.text?.toString()?.trim().orEmpty()
        val description = if (sensitive) "" else node.contentDescription?.toString()?.trim().orEmpty()
        val hint = if (!sensitive && Build.VERSION.SDK_INT >= 26) {
            node.hintText?.toString()?.trim().orEmpty()
        } else {
            ""
        }
        val viewId = node.viewIdResourceName.orEmpty()

        val interesting = text.isNotEmpty() ||
            description.isNotEmpty() ||
            hint.isNotEmpty() ||
            node.isClickable ||
            node.isLongClickable ||
            node.isEditable ||
            node.isScrollable ||
            node.isCheckable

        if (interesting) {
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            if (bounds.width() > 0 && bounds.height() > 0) {
                output.put(
                    JSONObject()
                        .put("index", output.length())
                        .put("text", text.take(500))
                        .put("description", description.take(500))
                        .put("hint", hint.take(200))
                        .put("viewId", viewId.take(200))
                        .put("packageName", node.packageName?.toString().orEmpty())
                        .put("className", node.className?.toString().orEmpty())
                        .put("clickable", node.isClickable)
                        .put("longClickable", node.isLongClickable)
                        .put("scrollable", node.isScrollable)
                        .put("editable", node.isEditable)
                        .put("checkable", node.isCheckable)
                        .put("checked", node.isChecked)
                        .put("selected", node.isSelected)
                        .put("enabled", node.isEnabled)
                        .put("focused", node.isFocused)
                        .put("sensitive", sensitive)
                        .put("bounds", JSONArray().put(bounds.left).put(bounds.top).put(bounds.right).put(bounds.bottom))
                        .put("center", JSONArray().put(bounds.centerX()).put(bounds.centerY()))
                )
            }
        }

        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            appendVisibleNodes(child, output, depth + 1)
        }
    }

    private fun nodeLabel(node: AccessibilityNodeInfo): String {
        return when {
            node.isPassword -> "password field"
            else -> listOfNotNull(
                node.text?.toString()?.trim()?.takeIf(String::isNotEmpty),
                node.contentDescription?.toString()?.trim()?.takeIf(String::isNotEmpty)
            ).distinct().joinToString(" ")
        }
    }

    private fun findTargetAt(x: Int, y: Int): UiTarget? {
        if (!armed) return null
        val root = rootInActiveWindow ?: return null
        val node = findSmallestNodeAt(root, x, y, 0) ?: return null
        var target = node
        var ancestor = node.parent
        while (ancestor != null && !target.isClickable && !target.isEditable && !target.isLongClickable) {
            target = ancestor
            ancestor = ancestor.parent
        }
        val label = nodeLabel(target).ifBlank { "screen element" }
        return UiTarget(label.take(120), isCriticalActionLabel(label))
    }

    private fun findSmallestNodeAt(
        node: AccessibilityNodeInfo,
        x: Int,
        y: Int,
        depth: Int
    ): AccessibilityNodeInfo? {
        if (depth > 20 || !node.isVisibleToUser) return null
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

    // Minimized confirmation policy: only confirm payments, deletes, and uninstalls.
    private fun isCriticalActionLabel(label: String): Boolean {
        val normalized = label.lowercase(Locale.ROOT)
        if (normalized.isBlank()) return false
        val criticalTerms = listOf(
            "pay now", "make payment", "payment", "upi", "send money", "bank transfer",
            "transfer money", "checkout", "place order", "buy now", "purchase", "withdraw",
            "bhugtan", "kharid", "pay ₹", "pay rs", "pay $",
            "delete", "permanently remove", "remove account", "erase", "clear data",
            "clear storage", "factory reset", "reset phone", "move to trash", "empty trash",
            "hatao", "mitao",
            "uninstall", "disable app"
        )
        if (criticalTerms.any(normalized::contains)) return true
        return Regex("""\b(pay|buy|order|transfer|remove)\b""").containsMatchIn(normalized)
    }

    private fun movePointer(x: Int, y: Int): Boolean {
        if (!armed) return false
        showOverlays()
        val params = cursorParams ?: return false
        val view = cursorView ?: return false
        val size = resources.displayMetrics.density * 14
        params.x = (x - size / 2).toInt().coerceAtLeast(0)
        params.y = (y - size / 2).toInt().coerceAtLeast(0)
        return try {
            windowManager.updateViewLayout(view, params)
            true
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    private fun dispatchCallback(actionId: String): GestureResultCallback =
        object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                setActionStatus(actionId, "completed")
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                setActionStatus(actionId, "failed")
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
            dispatchCallback(actionId),
            null
        )
        setActionStatus(actionId, if (accepted) "running" else "failed")
        return accepted
    }

    private fun performLongPress(actionId: String, x: Int, y: Int, durationMs: Long): Boolean {
        if (!armed) {
            setActionStatus(actionId, "failed")
            return false
        }
        movePointer(x, y)
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val duration = durationMs.coerceIn(400L, 2000L)
        val accepted = dispatchGesture(
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, duration))
                .build(),
            dispatchCallback(actionId),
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
                .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs.coerceIn(80L, 2000L)))
                .build(),
            dispatchCallback(actionId),
            null
        )
        setActionStatus(actionId, if (accepted) "running" else "failed")
        return accepted
    }

    private fun requestPinch(
        actionId: String,
        cx: Int,
        cy: Int,
        startRadius: Int,
        endRadius: Int,
        durationMs: Long
    ): Boolean {
        if (!armed || !validActionId(actionId)) return false
        setActionStatus(actionId, "pending")
        val sr = startRadius.coerceIn(20, 600).toFloat()
        val er = endRadius.coerceIn(20, 600).toFloat()
        val duration = durationMs.coerceIn(150L, 1500L)

        val leftPath = Path().apply {
            moveTo(cx - sr, cy.toFloat())
            lineTo(cx - er, cy.toFloat())
        }
        val rightPath = Path().apply {
            moveTo(cx + sr, cy.toFloat())
            lineTo(cx + er, cy.toFloat())
        }
        val accepted = dispatchGesture(
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(leftPath, 0, duration))
                .addStroke(GestureDescription.StrokeDescription(rightPath, 0, duration))
                .build(),
            dispatchCallback(actionId),
            null
        )
        setActionStatus(actionId, if (accepted) "running" else "failed")
        return accepted
    }

    private fun requestTap(actionId: String, x: Int, y: Int): Boolean {
        if (!armed || !validActionId(actionId)) return false
        setActionStatus(actionId, "pending")
        val target = findTargetAt(x, y)
        if (target != null && target.requiresConfirmation) {
            return showActionConfirmation(actionId, "Tap \"${target.label}\"?") {
                performTap(actionId, x, y)
            }
        }
        return performTap(actionId, x, y)
    }

    private fun requestLongPress(actionId: String, x: Int, y: Int, durationMs: Long): Boolean {
        if (!armed || !validActionId(actionId)) return false
        setActionStatus(actionId, "pending")
        val target = findTargetAt(x, y)
        if (target != null && target.requiresConfirmation) {
            return showActionConfirmation(actionId, "Long-press \"${target.label}\"?") {
                performLongPress(actionId, x, y, durationMs)
            }
        }
        return performLongPress(actionId, x, y, durationMs)
    }

    private fun requestSwipe(actionId: String, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean {
        if (!armed || !validActionId(actionId)) return false
        setActionStatus(actionId, "pending")
        return performSwipe(actionId, x1, y1, x2, y2, durationMs)
    }

    private fun findLargestScrollable(node: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
        if (depth > MAX_UI_DEPTH || !node.isVisibleToUser) return null
        var best: AccessibilityNodeInfo? = null
        var bestArea = 0L
        if (node.isScrollable) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            best = node
            bestArea = rect.width().toLong() * rect.height().toLong()
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val candidate = findLargestScrollable(child, depth + 1) ?: continue
            val rect = Rect()
            candidate.getBoundsInScreen(rect)
            val area = rect.width().toLong() * rect.height().toLong()
            if (area > bestArea) {
                best = candidate
                bestArea = area
            }
        }
        return best
    }

    private fun requestScroll(actionId: String, direction: String): Boolean {
        if (!armed || !validActionId(actionId)) return false
        setActionStatus(actionId, "pending")
        val dir = direction.trim().lowercase(Locale.ROOT)
        val root = rootInActiveWindow

        if (root != null && (dir == "down" || dir == "up")) {
            val scrollable = findLargestScrollable(root, 0)
            if (scrollable != null) {
                val action = if (dir == "down") {
                    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                } else {
                    AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                }
                if (scrollable.performAction(action)) {
                    setActionStatus(actionId, "completed")
                    return true
                }
            }
        }

        val metrics = HinataPhoneActions.getScreenMetrics(this)
        val w = metrics[0]
        val h = metrics[1]
        val cx = w / 2
        val cy = h / 2
        return when (dir) {
            "down" -> performSwipe(actionId, cx, (h * 0.72f).toInt(), cx, (h * 0.25f).toInt(), 350L)
            "up" -> performSwipe(actionId, cx, (h * 0.28f).toInt(), cx, (h * 0.75f).toInt(), 350L)
            "left" -> performSwipe(actionId, (w * 0.80f).toInt(), cy, (w * 0.20f).toInt(), cy, 350L)
            "right" -> performSwipe(actionId, (w * 0.20f).toInt(), cy, (w * 0.80f).toInt(), cy, 350L)
            else -> {
                setActionStatus(actionId, "failed")
                false
            }
        }
    }

    private fun findMatchingNode(
        node: AccessibilityNodeInfo,
        queryLower: String,
        exact: Boolean,
        depth: Int
    ): AccessibilityNodeInfo? {
        if (depth > MAX_UI_DEPTH || !node.isVisibleToUser) return null
        if (!node.isPassword) {
            val text = node.text?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val desc = node.contentDescription?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val viewId = node.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
            val matches = if (exact) {
                text == queryLower || desc == queryLower
            } else {
                (text.isNotEmpty() && text.contains(queryLower)) ||
                    (desc.isNotEmpty() && desc.contains(queryLower)) ||
                    (viewId.isNotEmpty() && viewId.contains(queryLower))
            }
            if (matches) return node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            findMatchingNode(child, queryLower, exact, depth + 1)?.let { return it }
        }
        return null
    }

    private fun requestClickByText(actionId: String, query: String, exact: Boolean): Boolean {
        if (!armed || !validActionId(actionId) || query.isBlank()) return false
        setActionStatus(actionId, "pending")
        val root = rootInActiveWindow ?: run {
            setActionStatus(actionId, "failed")
            return false
        }
        val match = findMatchingNode(root, query.trim().lowercase(Locale.ROOT), exact, 0) ?: run {
            setActionStatus(actionId, "failed")
            return false
        }

        var clickable: AccessibilityNodeInfo? = match
        while (clickable != null && !clickable.isClickable) {
            clickable = clickable.parent
        }
        val clickableNode = clickable
        val label = nodeLabel(clickableNode ?: match).ifBlank { query }.take(120)
        val targetNode = clickableNode ?: match
        val bounds = Rect()
        targetNode.getBoundsInScreen(bounds)

        val executeClick: () -> Unit = {
            if (clickableNode != null && clickableNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                setActionStatus(actionId, "completed")
            } else if (bounds.centerX() > 0 && bounds.centerY() > 0) {
                performTap(actionId, bounds.centerX(), bounds.centerY())
            } else {
                setActionStatus(actionId, "failed")
            }
        }

        if (isCriticalActionLabel(label)) {
            return showActionConfirmation(actionId, "Tap \"$label\"?", executeClick)
        }
        executeClick()
        return actionStatus(actionId) != "failed"
    }

    private fun findEditableNode(
        node: AccessibilityNodeInfo,
        hintLower: String,
        depth: Int
    ): AccessibilityNodeInfo? {
        if (depth > MAX_UI_DEPTH || !node.isVisibleToUser) return null
        if (node.isEditable) {
            if (hintLower.isEmpty()) return node
            val hint = if (Build.VERSION.SDK_INT >= 26) node.hintText?.toString()?.lowercase(Locale.ROOT).orEmpty() else ""
            val desc = node.contentDescription?.toString()?.lowercase(Locale.ROOT).orEmpty()
            val text = if (node.isPassword) "" else node.text?.toString()?.lowercase(Locale.ROOT).orEmpty()
            val viewId = node.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
            if (hint.contains(hintLower) || desc.contains(hintLower) ||
                text.contains(hintLower) || viewId.contains(hintLower)
            ) {
                return node
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            findEditableNode(child, hintLower, depth + 1)?.let { return it }
        }
        return null
    }

    private fun performTypeText(text: String, fieldHint: String, clearFirst: Boolean, submit: Boolean): Boolean {
        if (!armed || text.length > 2000) return false
        val root = rootInActiveWindow ?: return false
        val hintLower = fieldHint.trim().lowercase(Locale.ROOT)
        val target = if (hintLower.isNotEmpty()) {
            findEditableNode(root, hintLower, 0)
        } else {
            root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }
                ?: findEditableNode(root, "", 0)
        } ?: return false

        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        target.performAction(AccessibilityNodeInfo.ACTION_CLICK)

        val finalText = if (clearFirst || target.isPassword) {
            text
        } else {
            val existing = target.text?.toString().orEmpty()
            existing + text
        }
        val ok = target.performAction(
            AccessibilityNodeInfo.ACTION_SET_TEXT,
            Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, finalText)
            }
        )
        if (ok && submit && Build.VERSION.SDK_INT >= 30) {
            mainHandler.postDelayed({
                target.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            }, 150)
        }
        return ok
    }

    private fun requestTypeText(
        actionId: String,
        text: String,
        fieldHint: String,
        clearFirst: Boolean,
        submit: Boolean
    ): Boolean {
        if (!armed || !validActionId(actionId) || text.length > 2000) return false
        setActionStatus(actionId, "pending")
        val ok = performTypeText(text, fieldHint, clearFirst, submit)
        setActionStatus(actionId, if (ok) "completed" else "failed")
        return ok
    }

    private fun performImeEnter(): Boolean {
        if (!armed || Build.VERSION.SDK_INT < 30) return false
        val root = rootInActiveWindow ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        return focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
    }

    private fun performClearFocusedText(): Boolean {
        if (!armed) return false
        val root = rootInActiveWindow ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        if (!focused.isEditable) return false
        return focused.performAction(
            AccessibilityNodeInfo.ACTION_SET_TEXT,
            Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "") }
        )
    }

    private fun performGlobalActionByName(action: String): Boolean {
        if (!armed) return false
        val globalId = when (action.trim().lowercase(Locale.ROOT)) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents", "recent_apps" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            "power_dialog", "power" -> GLOBAL_ACTION_POWER_DIALOG
            "split_screen" -> GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN
            "lock_screen", "lock" -> {
                if (Build.VERSION.SDK_INT >= 28) GLOBAL_ACTION_LOCK_SCREEN else return false
            }
            "screenshot" -> {
                if (Build.VERSION.SDK_INT >= 28) GLOBAL_ACTION_TAKE_SCREENSHOT else return false
            }
            "dismiss_notification_shade", "close_notifications" -> {
                if (Build.VERSION.SDK_INT >= 31) GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE else return false
            }
            else -> return false
        }
        return performGlobalAction(globalId)
    }

    private fun takeScreenshotToBase64(callback: (String) -> Unit) {
        if (!armed || Build.VERSION.SDK_INT < 30) {
            callback("")
            return
        }
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val buffer = screenshot.hardwareBuffer
                        try {
                            val hwBitmap = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                            if (hwBitmap == null) {
                                callback("")
                                return
                            }
                            val swBitmap = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                            hwBitmap.recycle()
                            if (swBitmap == null) {
                                callback("")
                                return
                            }
                            val scale = (MAX_SCREENSHOT_DIM.toFloat() / maxOf(swBitmap.width, swBitmap.height))
                                .coerceAtMost(1f)
                            val finalBitmap = if (scale < 1f) {
                                val scaled = Bitmap.createScaledBitmap(
                                    swBitmap,
                                    (swBitmap.width * scale).toInt().coerceAtLeast(1),
                                    (swBitmap.height * scale).toInt().coerceAtLeast(1),
                                    true
                                )
                                swBitmap.recycle()
                                scaled
                            } else {
                                swBitmap
                            }
                            val output = ByteArrayOutputStream()
                            finalBitmap.compress(Bitmap.CompressFormat.JPEG, 60, output)
                            finalBitmap.recycle()
                            callback(Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP))
                        } catch (_: Exception) {
                            callback("")
                        } finally {
                            buffer.close()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        callback("")
                    }
                }
            )
        } catch (_: Exception) {
            callback("")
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
            text = "Confirm critical action\n\n$message"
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
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        getSharedPreferences(PREFS, MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTOMATION_ARMED, false)
            .apply()
        connectedService = null
        armed = false
        hideOverlays()
        mainHandler.post { onArmedChanged?.invoke(false) }
        return super.onUnbind(intent)
    }

    private inner class CursorView : View(this@HinataAccessibilityService) {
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
