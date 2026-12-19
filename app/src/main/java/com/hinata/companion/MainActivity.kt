package com.hinata.companion

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.role.RoleManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Rect
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.telecom.TelecomManager
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

class MainActivity : Activity() {

    companion object {
        const val DEFAULT_URL = "http://localhost:4040/hinata.html"
        const val PREFS = "hinata"
        const val KEY_URL = "url"
        const val REQ_FILE = 1001
        const val REQ_PERM = 1002
        const val REQ_WAKE_MIC = 1003
        const val REQ_SCREEN_CAPTURE = 1004
        const val REQ_CALL_PERMISSIONS = 1005
        const val REQ_ACTION_PERMISSIONS = 1006
    }

    private lateinit var web: WebView
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var pendingPerm: PermissionRequest? = null

    private var speechRecognizer: SpeechRecognizer? = null
    private var wakeWordEnabled = true
    private val mainHandler = Handler(Looper.getMainLooper())
    private var restartWakeWordRunnable: Runnable? = null
    private var isListeningForWakeWord = false
    private var projectionManager: MediaProjectionManager? = null
    private var screenPreview: ImageView? = null
    private var screenPreviewContainer: FrameLayout? = null
    @Volatile private var latestAccessibilityScreenshot: String = ""
    private var screenShareButton: Button? = null
    private var controlButton: Button? = null
    private var micButton: Button? = null
    private var callButton: Button? = null
    private var screenCaptureRequestPending = false
    @Volatile private var loadedPageOrigin: String? = null
    private val bridgeSessionToken = UUID.randomUUID().toString()

    private val screenFrameReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ScreenCaptureService.ACTION_SCREEN_FRAME) {
                val frame = ScreenCaptureService.latestFrame ?: return
                val bytes = try {
                    Base64.decode(frame, Base64.DEFAULT)
                } catch (_: Exception) {
                    return
                }
                val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                if (bitmap != null) {
                    screenPreview?.setImageBitmap(bitmap)
                    updateLiveControlButtons()
                    dispatchJsEvent(
                        "hinata-screen-frame",
                        JSONObject()
                            .put("width", ScreenCaptureService.latestFrameWidth)
                            .put("height", ScreenCaptureService.latestFrameHeight)
                    )
                    dispatchJsEvent("hinata-screen-share-status", JSONObject().put("active", true))
                }
            } else if (intent?.action == ScreenCaptureService.ACTION_SCREEN_STOPPED) {
                hideScreenPreview()
                dispatchJsEvent("hinata-screen-share-status", JSONObject().put("active", false))
            }
        }
    }

    private fun homeUrl(): String =
        getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_URL, DEFAULT_URL) ?: DEFAULT_URL

    private fun has(p: String): Boolean =
        checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun originOf(value: String?): String? {
        if (value.isNullOrBlank()) return null
        val uri = Uri.parse(value)
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        if (scheme != "http" && scheme != "https") return null
        val defaultPort = if (scheme == "https") 443 else 80
        val port = if (uri.port == -1) defaultPort else uri.port
        return "$scheme://$host:$port"
    }

    private fun isControlBridgeAllowed(token: String): Boolean {
        if (token.length != bridgeSessionToken.length) return false
        val tokenMatches = MessageDigest.isEqual(
            bridgeSessionToken.toByteArray(Charsets.UTF_8),
            token.toByteArray(Charsets.UTF_8)
        )
        return tokenMatches && loadedPageOrigin != null && loadedPageOrigin == originOf(homeUrl())
    }

    private fun isAutomationReady(): Boolean =
        HinataAccessibilityService.isConnected() && HinataAccessibilityService.isArmed(this)

    private fun isValidPoint(x: Int, y: Int): Boolean {
        val m = HinataPhoneActions.getScreenMetrics(this)
        return x in 0 until m[0] && y in 0 until m[1]
    }

    private fun dispatchJsEvent(name: String, detail: JSONObject = JSONObject()) {
        val js = "window.dispatchEvent(new CustomEvent(${JSONObject.quote(name)},{detail:$detail}));"
        mainHandler.post {
            if (::web.isInitialized) {
                web.evaluateJavascript(js, null)
            }
        }
    }

    inner class Bridge {
        // ---- Navigation & URL ----
        @JavascriptInterface
        fun setUrl(u: String) {
            val url = u.trim()
            if (!(url.startsWith("http://") || url.startsWith("https://"))) return
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_URL, url).apply()
            runOnUiThread { web.loadUrl(url) }
        }

        @JavascriptInterface
        fun retry() {
            runOnUiThread { web.loadUrl(homeUrl()) }
        }

        // ---- Wake Word & Mic ----
        @JavascriptInterface
        fun setWakeWordEnabled(enabled: Boolean) {
            runOnUiThread {
                wakeWordEnabled = enabled
                if (enabled) startWakeWordListening() else stopWakeWordListening()
                updateLiveControlButtons()
            }
        }

        @JavascriptInterface
        fun isWakeWordEnabled(): Boolean = wakeWordEnabled

        @JavascriptInterface
        fun isWakeWordListening(): Boolean = isListeningForWakeWord

        @JavascriptInterface
        fun startWakeWord() {
            runOnUiThread {
                wakeWordEnabled = true
                startWakeWordListening()
                updateLiveControlButtons()
            }
        }

        @JavascriptInterface
        fun stopWakeWord() {
            runOnUiThread {
                wakeWordEnabled = false
                stopWakeWordListening()
                updateLiveControlButtons()
            }
        }

        // ---- Fish TTS & Call AI ----
        @JavascriptInterface
        fun configureFishTts(token: String, apiKey: String, voiceId: String, endpoint: String, greeting: String) {
            if (!isControlBridgeAllowed(token)) return
            HinataFishTts.configure(this@MainActivity, apiKey, voiceId, endpoint)
            HinataFishTts.setGreeting(this@MainActivity, greeting)
        }

        @JavascriptInterface
        fun getFishTtsConfig(token: String): String =
            if (isControlBridgeAllowed(token)) HinataFishTts.getConfigJson(this@MainActivity) else "{}"

        @JavascriptInterface
        fun speakCallText(token: String, text: String) {
            if (!isControlBridgeAllowed(token)) return
            HinataFishTts.speak(this@MainActivity, text)
        }

        @JavascriptInterface
        fun stopCallTts(token: String) {
            if (!isControlBridgeAllowed(token)) return
            HinataFishTts.stop()
        }

        @JavascriptInterface
        fun setAutoAnswerCalls(enabled: Boolean) {
            HinataInCallService.setEnabled(this@MainActivity, enabled)
            runOnUiThread { updateLiveControlButtons() }
        }

        @JavascriptInterface
        fun isAutoAnswerCallsEnabled(): Boolean =
            HinataInCallService.isEnabled(this@MainActivity)

        @JavascriptInterface
        fun getCallState(token: String): String =
            if (isControlBridgeAllowed(token)) HinataInCallService.getCallStateJson() else "{\"state\":\"idle\",\"hasCall\":false}"

        @JavascriptInterface
        fun answerCurrentCall(token: String): Boolean =
            isControlBridgeAllowed(token) && HinataInCallService.answerCurrentCall()

        @JavascriptInterface
        fun endCurrentCall(token: String): Boolean =
            isControlBridgeAllowed(token) && HinataInCallService.endCurrentCall()

        @JavascriptInterface
        fun setCallMuted(token: String, muted: Boolean): Boolean =
            isControlBridgeAllowed(token) && HinataInCallService.setMuted(muted)

        @JavascriptInterface
        fun setCallSpeaker(token: String, enabled: Boolean): Boolean =
            isControlBridgeAllowed(token) && HinataInCallService.setSpeaker(enabled)

        @JavascriptInterface
        fun requestDefaultDialer(token: String) {
            if (!isControlBridgeAllowed(token)) return
            runOnUiThread { openDefaultDialerSettings() }
        }

        @JavascriptInterface
        fun requestCallPermissions(token: String) {
            if (!isControlBridgeAllowed(token)) return
            runOnUiThread { this@MainActivity.requestCallPermissions() }
        }

        @JavascriptInterface
        fun requestActionPermissions(token: String) {
            if (!isControlBridgeAllowed(token)) return
            runOnUiThread { this@MainActivity.requestActionPermissions() }
        }

        // ---- Screen Share & Screenshot ----
        @JavascriptInterface
        fun startScreenShare(token: String) {
            if (!isControlBridgeAllowed(token)) return
            runOnUiThread { requestScreenCapture() }
        }

        @JavascriptInterface
        fun stopScreenShare(token: String) {
            if (!isControlBridgeAllowed(token)) return
            runOnUiThread { stopScreenCapture() }
        }

        @JavascriptInterface
        fun getLatestScreenFrame(token: String): String =
            if (isControlBridgeAllowed(token)) ScreenCaptureService.latestFrame ?: "" else ""

        @JavascriptInterface
        fun isScreenShareActive(token: String): Boolean =
            isControlBridgeAllowed(token) && ScreenCaptureService.isRunning

        @JavascriptInterface
        fun requestScreenshot(token: String): Boolean {
            if (!isControlBridgeAllowed(token) || !isAutomationReady() || Build.VERSION.SDK_INT < 30) return false
            HinataAccessibilityService.captureScreenshotBase64 { base64 ->
                latestAccessibilityScreenshot = base64
                dispatchJsEvent(
                    "hinata-screenshot",
                    JSONObject().put("ready", base64.isNotEmpty())
                )
            }
            return true
        }

        @JavascriptInterface
        fun getLatestScreenshot(token: String): String =
            if (isControlBridgeAllowed(token)) latestAccessibilityScreenshot else ""

        @JavascriptInterface
        fun getScreenInfo(token: String): String =
            if (isControlBridgeAllowed(token)) HinataPhoneActions.getScreenInfoJson(this@MainActivity) else "{}"

        // ---- Accessibility UI Control ----
        @JavascriptInterface
        fun getVisibleUi(token: String): String {
            if (!isControlBridgeAllowed(token) || !HinataAccessibilityService.isArmed(this@MainActivity)) return "[]"
            return HinataAccessibilityService.readVisibleUi()
        }

        @JavascriptInterface
        fun getForegroundApp(token: String): String =
            if (isControlBridgeAllowed(token)) HinataAccessibilityService.getForegroundPackage() else ""

        @JavascriptInterface
        fun movePointer(token: String, x: Int, y: Int): Boolean {
            if (!isControlBridgeAllowed(token) || !isAutomationReady() || !isValidPoint(x, y)) return false
            runOnUiThread { HinataAccessibilityService.movePointerTo(x, y) }
            return true
        }

        @JavascriptInterface
        fun requestTap(token: String, x: Int, y: Int): String {
            if (!isControlBridgeAllowed(token) || !isAutomationReady() || !isValidPoint(x, y)) return ""
            val actionId = UUID.randomUUID().toString()
            runOnUiThread { HinataAccessibilityService.requestTap(actionId, x, y) }
            return actionId
        }

        @JavascriptInterface
        fun requestLongPress(token: String, x: Int, y: Int, durationMs: Int): String {
            if (!isControlBridgeAllowed(token) || !isAutomationReady() || !isValidPoint(x, y)) return ""
            val actionId = UUID.randomUUID().toString()
            val duration = durationMs.coerceIn(400, 2000).toLong()
            runOnUiThread { HinataAccessibilityService.requestLongPress(actionId, x, y, duration) }
            return actionId
        }

        @JavascriptInterface
        fun requestSwipe(token: String, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): String {
            if (!isControlBridgeAllowed(token) || !isAutomationReady() ||
                !isValidPoint(x1, y1) || !isValidPoint(x2, y2)
            ) return ""
            val actionId = UUID.randomUUID().toString()
            val duration = durationMs.coerceIn(80, 2000).toLong()
            runOnUiThread { HinataAccessibilityService.requestSwipe(actionId, x1, y1, x2, y2, duration) }
            return actionId
        }

        @JavascriptInterface
        fun requestPinch(token: String, cx: Int, cy: Int, startRadius: Int, endRadius: Int, durationMs: Int): String {
            if (!isControlBridgeAllowed(token) || !isAutomationReady() || !isValidPoint(cx, cy)) return ""
            val actionId = UUID.randomUUID().toString()
            val duration = durationMs.coerceIn(150, 1500).toLong()
            runOnUiThread { HinataAccessibilityService.requestPinch(actionId, cx, cy, startRadius, endRadius, duration) }
            return actionId
        }

        @JavascriptInterface
        fun requestScroll(token: String, direction: String): String {
            if (!isControlBridgeAllowed(token) || !isAutomationReady()) return ""
            val actionId = UUID.randomUUID().toString()
            runOnUiThread { HinataAccessibilityService.requestScroll(actionId, direction) }
            return actionId
        }

        @JavascriptInterface
        fun requestClickByText(token: String, query: String, exact: Boolean): String {
            if (!isControlBridgeAllowed(token) || !isAutomationReady() || query.isBlank()) return ""
            val actionId = UUID.randomUUID().toString()
            runOnUiThread { HinataAccessibilityService.requestClickByText(actionId, query, exact) }
            return actionId
        }

        @JavascriptInterface
        fun requestTypeText(token: String, text: String): String {
            if (!isControlBridgeAllowed(token) || !isAutomationReady() || text.isBlank() || text.length > 2000) return ""
            val actionId = UUID.randomUUID().toString()
            runOnUiThread { HinataAccessibilityService.requestTypeText(actionId, text) }
            return actionId
        }

        @JavascriptInterface
        fun requestTypeInto(
            token: String,
            text: String,
            fieldHint: String,
            clearFirst: Boolean,
            submit: Boolean
        ): String {
            if (!isControlBridgeAllowed(token) || !isAutomationReady() || text.length > 2000) return ""
            val actionId = UUID.randomUUID().toString()
            runOnUiThread { HinataAccessibilityService.requestTypeText(actionId, text, fieldHint, clearFirst, submit) }
            return actionId
        }

        @JavascriptInterface
        fun pressEnter(token: String): Boolean =
            isControlBridgeAllowed(token) && isAutomationReady() && HinataAccessibilityService.pressEnter()

        @JavascriptInterface
        fun clearFocusedText(token: String): Boolean =
            isControlBridgeAllowed(token) && isAutomationReady() && HinataAccessibilityService.clearFocusedText()

        @JavascriptInterface
        fun performGlobalAction(token: String, action: String): Boolean =
            isControlBridgeAllowed(token) && isAutomationReady() && HinataAccessibilityService.performGlobal(action)

        @JavascriptInterface
        fun getUiActionStatus(token: String, actionId: String): String {
            if (!isControlBridgeAllowed(token) || actionId.length != 36) return "unknown"
            return HinataAccessibilityService.actionStatus(actionId)
        }

        @JavascriptInterface
        fun cancelUiAction(token: String, actionId: String): Boolean {
            if (!isControlBridgeAllowed(token) || actionId.length != 36) return false
            return HinataAccessibilityService.cancelAction(actionId)
        }

        @JavascriptInterface
        fun isUiAutomationEnabled(token: String): Boolean =
            isControlBridgeAllowed(token) && HinataAccessibilityService.isConnected()

        @JavascriptInterface
        fun isUiAutomationArmed(token: String): Boolean =
            isControlBridgeAllowed(token) && HinataAccessibilityService.isArmed(this@MainActivity)

        @JavascriptInterface
        fun setUiAutomationArmed(token: String, armed: Boolean): Boolean {
            if (!isControlBridgeAllowed(token) || !HinataAccessibilityService.isConnected()) return false
            runOnUiThread {
                HinataAccessibilityService.setArmed(this@MainActivity, armed)
                updateLiveControlButtons()
            }
            return true
        }

        // ---- Apps, Intents, Phone Tasks ----
        @JavascriptInterface
        fun listInstalledApps(token: String): String =
            if (isControlBridgeAllowed(token)) HinataPhoneActions.listInstalledApps(this@MainActivity) else "[]"

        @JavascriptInterface
        fun openApp(token: String, nameOrPackage: String): Boolean =
            isControlBridgeAllowed(token) && HinataPhoneActions.openApp(this@MainActivity, nameOrPackage)

        @JavascriptInterface
        fun openUrl(token: String, url: String): Boolean =
            isControlBridgeAllowed(token) && HinataPhoneActions.openUrl(this@MainActivity, url)

        @JavascriptInterface
        fun openSettings(token: String, section: String): Boolean =
            isControlBridgeAllowed(token) && HinataPhoneActions.openSettings(this@MainActivity, section)

        @JavascriptInterface
        fun dialNumber(token: String, number: String): String =
            if (isControlBridgeAllowed(token)) HinataPhoneActions.dialOrCall(this@MainActivity, number, false) else "denied"

        @JavascriptInterface
        fun makeCall(token: String, number: String): String =
            if (isControlBridgeAllowed(token)) HinataPhoneActions.dialOrCall(this@MainActivity, number, true) else "denied"

        @JavascriptInterface
        fun sendSms(token: String, number: String, body: String, sendDirectly: Boolean): String =
            if (isControlBridgeAllowed(token)) {
                HinataPhoneActions.composeOrSendSms(this@MainActivity, number, body, sendDirectly)
            } else {
                "denied"
            }

        @JavascriptInterface
        fun openWhatsAppChat(token: String, number: String, message: String): Boolean =
            isControlBridgeAllowed(token) && HinataPhoneActions.openWhatsAppChat(this@MainActivity, number, message)

        @JavascriptInterface
        fun shareText(token: String, text: String, title: String): Boolean =
            isControlBridgeAllowed(token) && HinataPhoneActions.shareText(this@MainActivity, text, title)

        @JavascriptInterface
        fun setAlarm(token: String, hour: Int, minute: Int, message: String, skipUi: Boolean): Boolean =
            isControlBridgeAllowed(token) && HinataPhoneActions.setAlarm(this@MainActivity, hour, minute, message, skipUi)

        @JavascriptInterface
        fun setTimer(token: String, seconds: Int, message: String, skipUi: Boolean): Boolean =
            isControlBridgeAllowed(token) && HinataPhoneActions.setTimer(this@MainActivity, seconds, message, skipUi)

        @JavascriptInterface
        fun showAlarms(token: String): Boolean =
            isControlBridgeAllowed(token) && HinataPhoneActions.showAlarms(this@MainActivity)

        @JavascriptInterface
        fun showTimers(token: String): Boolean =
            isControlBridgeAllowed(token) && HinataPhoneActions.showTimers(this@MainActivity)

        @JavascriptInterface
        fun setTorch(token: String, enabled: Boolean): Boolean =
            isControlBridgeAllowed(token) && HinataPhoneActions.setTorch(this@MainActivity, enabled)

        @JavascriptInterface
        fun setVolume(token: String, stream: String, percent: Int, showUi: Boolean): Boolean =
            isControlBridgeAllowed(token) && HinataPhoneActions.setVolume(this@MainActivity, stream, percent, showUi)

        @JavascriptInterface
        fun adjustVolume(token: String, stream: String, direction: String, showUi: Boolean): Boolean =
            isControlBridgeAllowed(token) && HinataPhoneActions.adjustVolume(this@MainActivity, stream, direction, showUi)

        @JavascriptInterface
        fun setRingerMode(token: String, mode: String): Boolean =
            isControlBridgeAllowed(token) && HinataPhoneActions.setRingerMode(this@MainActivity, mode)

        @JavascriptInterface
        fun setBrightness(token: String, percent: Int): Boolean =
            isControlBridgeAllowed(token) && HinataPhoneActions.setScreenBrightness(this@MainActivity, percent)

        @JavascriptInterface
        fun mediaControl(token: String, action: String): Boolean =
            isControlBridgeAllowed(token) && HinataPhoneActions.mediaControl(this@MainActivity, action)

        @JavascriptInterface
        fun setClipboard(token: String, text: String): Boolean =
            isControlBridgeAllowed(token) && HinataPhoneActions.setClipboard(this@MainActivity, text)

        @JavascriptInterface
        fun getClipboard(token: String): String =
            if (isControlBridgeAllowed(token)) HinataPhoneActions.getClipboard(this@MainActivity) else ""

        @JavascriptInterface
        fun vibrate(token: String, durationMs: Int): Boolean =
            isControlBridgeAllowed(token) && HinataPhoneActions.vibrate(this@MainActivity, durationMs.toLong())

        @JavascriptInterface
        fun getDeviceStatus(token: String): String =
            if (isControlBridgeAllowed(token)) HinataPhoneActions.getDeviceStatusJson(this@MainActivity) else "{}"

        // ---- Notifications ----
        @JavascriptInterface
        fun isNotificationAccessEnabled(token: String): Boolean =
            isControlBridgeAllowed(token) && HinataNotificationListenerService.isEnabled(this@MainActivity)

        @JavascriptInterface
        fun getNotifications(token: String): String =
            if (isControlBridgeAllowed(token)) {
                HinataNotificationListenerService.getActiveNotificationsJson(this@MainActivity)
            } else {
                "[]"
            }

        @JavascriptInterface
        fun replyToNotification(token: String, key: String, replyText: String): Boolean =
            isControlBridgeAllowed(token) && HinataNotificationListenerService.replyToNotification(key, replyText)

        @JavascriptInterface
        fun dismissNotification(token: String, key: String): Boolean =
            isControlBridgeAllowed(token) && HinataNotificationListenerService.dismissNotification(key)

        @JavascriptInterface
        fun dismissAllNotifications(token: String): Boolean =
            isControlBridgeAllowed(token) && HinataNotificationListenerService.dismissAllNotifications()
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        HinataAccessibilityService.setArmed(this, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WebView.setWebContentsDebuggingEnabled(true)
        projectionManager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager

        HinataAccessibilityService.onArmedChanged = { armed ->
            updateLiveControlButtons()
            dispatchJsEvent(
                "hinata-ai-control-status",
                JSONObject()
                    .put("connected", HinataAccessibilityService.isConnected())
                    .put("armed", armed)
            )
        }
        HinataNotificationListenerService.onNotificationPostedListener = { payload ->
            dispatchJsEvent("hinata-notification", payload)
        }
        HinataInCallService.onCallStateChanged = { payload ->
            dispatchJsEvent("hinata-call-state", payload)
        }
        HinataFishTts.onEvent = { status, detail ->
            dispatchJsEvent(
                "hinata-tts-status",
                JSONObject().put("status", status).put("detail", detail)
            )
        }

        val filter = IntentFilter().apply {
            addAction(ScreenCaptureService.ACTION_SCREEN_FRAME)
            addAction(ScreenCaptureService.ACTION_SCREEN_STOPPED)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(screenFrameReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(screenFrameReceiver, filter)
        }

        web = WebView(this)
        val root = FrameLayout(this)
        root.addView(
            web,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        setContentView(root)
        showLiveControlPanel(root)

        val s = web.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = true
        s.allowFileAccess = true
        s.allowContentAccess = true
        s.mediaPlaybackRequiresUserGesture = false
        s.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        web.addJavascriptInterface(Bridge(), "HinataApp")

        web.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                loadedPageOrigin = originOf(url)
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (originOf(url) == originOf(homeUrl())) {
                    view.evaluateJavascript(
                        "window.HinataNativeSession=${JSONObject.quote(bridgeSessionToken)};",
                        null
                    )
                }
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) showError(request.url.toString())
            }
        }

        web.webChromeClient = object : WebChromeClient() {

            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread {
                    val host = request.origin.host ?: ""
                    if (host != "localhost" && host != "127.0.0.1") {
                        request.deny()
                        return@runOnUiThread
                    }
                    val need = ArrayList<String>()
                    for (r in request.resources) {
                        if (r == PermissionRequest.RESOURCE_VIDEO_CAPTURE && !has(Manifest.permission.CAMERA)) {
                            need.add(Manifest.permission.CAMERA)
                        }
                        if (r == PermissionRequest.RESOURCE_AUDIO_CAPTURE && !has(Manifest.permission.RECORD_AUDIO)) {
                            need.add(Manifest.permission.RECORD_AUDIO)
                        }
                    }
                    if (need.isEmpty()) {
                        request.grant(request.resources)
                    } else {
                        pendingPerm?.deny()
                        pendingPerm = request
                        requestPermissions(need.toTypedArray(), REQ_PERM)
                    }
                }
            }

            override fun onPermissionRequestCanceled(request: PermissionRequest) {
                if (pendingPerm == request) pendingPerm = null
            }

            override fun onShowFileChooser(
                view: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams
            ): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                return try {
                    startActivityForResult(params.createIntent(), REQ_FILE)
                    true
                } catch (_: Exception) {
                    fileCallback = null
                    false
                }
            }

            override fun onJsAlert(view: WebView, url: String, message: String, result: JsResult): Boolean {
                AlertDialog.Builder(this@MainActivity)
                    .setMessage(message)
                    .setPositiveButton("OK") { _, _ -> result.confirm() }
                    .setOnCancelListener { result.cancel() }
                    .show()
                return true
            }

            override fun onJsConfirm(view: WebView, url: String, message: String, result: JsResult): Boolean {
                AlertDialog.Builder(this@MainActivity)
                    .setMessage(message)
                    .setPositiveButton("OK") { _, _ -> result.confirm() }
                    .setNegativeButton("Cancel") { _, _ -> result.cancel() }
                    .show()
                return true
            }

            override fun onJsPrompt(
                view: WebView, url: String, message: String, defaultValue: String?, result: JsPromptResult
            ): Boolean {
                val input = EditText(this@MainActivity)
                input.setText(defaultValue ?: "")
                AlertDialog.Builder(this@MainActivity)
                    .setMessage(message)
                    .setView(input)
                    .setPositiveButton("OK") { _, _ -> result.confirm(input.text.toString()) }
                    .setNegativeButton("Cancel") { _, _ -> result.cancel() }
                    .show()
                return true
            }
        }

        web.loadUrl(homeUrl())

        val initialPerms = ArrayList<String>()
        if (!has(Manifest.permission.RECORD_AUDIO)) {
            initialPerms.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= 33 && !has(Manifest.permission.POST_NOTIFICATIONS)) {
            initialPerms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (initialPerms.isNotEmpty()) {
            requestPermissions(initialPerms.toTypedArray(), REQ_WAKE_MIC)
        } else {
            startWakeWordListening()
        }
    }

    private fun requestCallPermissions() {
        val needed = arrayOf(
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_CALL_LOG,
            Manifest.permission.ANSWER_PHONE_CALLS,
            Manifest.permission.CALL_PHONE
        ).filterNot(::has).toTypedArray()
        if (needed.isNotEmpty()) {
            requestPermissions(needed, REQ_CALL_PERMISSIONS)
        }
    }

    private fun requestActionPermissions() {
        val perms = mutableListOf(
            Manifest.permission.CALL_PHONE,
            Manifest.permission.SEND_SMS
        )
        if (Build.VERSION.SDK_INT >= 33) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val needed = perms.filterNot(::has).toTypedArray()
        if (needed.isNotEmpty()) {
            requestPermissions(needed, REQ_ACTION_PERMISSIONS)
        }
    }

    private fun showFishApiKeySetup() {
        val input = EditText(this).apply {
            hint = "Fish AI Studio API key"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        AlertDialog.Builder(this)
            .setTitle("Configure Fish voice")
            .setMessage("Enter the Fish AI Studio API key once. It is encrypted locally and never added to the repository.")
            .setView(input)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
                val apiKey = input.text.toString().trim()
                if (apiKey.isBlank()) return@setPositiveButton
                HinataFishTts.configure(
                    this,
                    apiKey,
                    HinataFishTts.DEFAULT_VOICE_ID,
                    HinataFishTts.DEFAULT_ENDPOINT
                )
                HinataFishTts.setGreeting(this, "Hello, this is Hinata.")
                requestCallPermissions()
                openDefaultDialerSettings()
                HinataInCallService.setEnabled(this, true)
                updateLiveControlButtons()
            }
            .show()
    }

    private fun openDefaultDialerSettings() {
        if (Build.VERSION.SDK_INT >= 29) {
            val roleManager = getSystemService(RoleManager::class.java)
            if (roleManager != null && roleManager.isRoleAvailable(RoleManager.ROLE_DIALER) &&
                !roleManager.isRoleHeld(RoleManager.ROLE_DIALER)
            ) {
                startActivityForResult(
                    roleManager.createRequestRoleIntent(RoleManager.ROLE_DIALER),
                    REQ_CALL_PERMISSIONS
                )
                return
            }
        }
        try {
            startActivity(
                Intent(TelecomManager.ACTION_CHANGE_DEFAULT_DIALER)
                    .putExtra(TelecomManager.EXTRA_CHANGE_DEFAULT_DIALER_PACKAGE_NAME, packageName)
            )
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
        }
    }

    private fun requestScreenCapture() {
        if (ScreenCaptureService.isRunning || screenCaptureRequestPending) return
        val intent = projectionManager?.createScreenCaptureIntent()
        if (intent != null) {
            screenCaptureRequestPending = true
            startActivityForResult(intent, REQ_SCREEN_CAPTURE)
        }
    }

    private fun stopScreenCapture() {
        val intent = Intent(this, ScreenCaptureService::class.java).apply {
            action = ScreenCaptureService.ACTION_STOP
        }
        startService(intent)
        hideScreenPreview()
    }

    private fun showLiveControlPanel(root: FrameLayout) {
        val density = resources.displayMetrics.density
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding((8 * density).toInt(), (8 * density).toInt(), (8 * density).toInt(), (8 * density).toInt())
            setBackgroundColor(Color.argb(235, 23, 23, 27))
            elevation = 16 * density
        }

        micButton = Button(this).apply {
            text = "MIC ON"
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.argb(255, 147, 51, 234))
            setOnClickListener {
                wakeWordEnabled = !wakeWordEnabled
                if (wakeWordEnabled) startWakeWordListening() else stopWakeWordListening()
                updateLiveControlButtons()
            }
        }
        screenShareButton = Button(this).apply {
            text = "SCREEN"
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.argb(255, 37, 99, 235))
            setOnClickListener {
                if (!ScreenCaptureService.isRunning) requestScreenCapture() else stopScreenCapture()
            }
        }
        controlButton = Button(this).apply {
            setTextColor(Color.WHITE)
            setOnClickListener {
                if (!HinataAccessibilityService.isConnected()) {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("Enable Hinata AI control")
                        .setMessage(
                            "Android Accessibility permission lets Hinata read visible screen elements, " +
                                "take screenshots, and control apps. Turn on “Hinata AI control” in Android settings."
                        )
                        .setNegativeButton("Cancel", null)
                        .setPositiveButton("Open settings") { _, _ ->
                            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        }
                        .show()
                } else {
                    val enable = !HinataAccessibilityService.isArmed(this@MainActivity)
                    HinataAccessibilityService.setArmed(this@MainActivity, enable)
                    updateLiveControlButtons()
                }
            }
        }
        callButton = Button(this).apply {
            setTextColor(Color.WHITE)
            setOnClickListener {
                if (!HinataFishTts.hasApiKey(this@MainActivity)) {
                    showFishApiKeySetup()
                    return@setOnClickListener
                }
                val enabled = !HinataInCallService.isEnabled(this@MainActivity)
                if (enabled) {
                    requestCallPermissions()
                    openDefaultDialerSettings()
                }
                HinataInCallService.setEnabled(this@MainActivity, enabled)
                updateLiveControlButtons()
            }
        }

        panel.addView(micButton)
        panel.addView(screenShareButton)
        panel.addView(controlButton)
        panel.addView(callButton)

        val params = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        )
        val margin = (12 * density).toInt()
        params.setMargins(margin, margin, margin, margin)
        root.addView(panel, params)
        updateLiveControlButtons()

        val visibleFrame = Rect()
        root.viewTreeObserver.addOnGlobalLayoutListener {
            root.rootView.getWindowVisibleDisplayFrame(visibleFrame)
            val keyboardHeight = root.rootView.height - visibleFrame.bottom
            panel.visibility = if (keyboardHeight > 180 * density) View.GONE else View.VISIBLE
        }
    }

    private fun updateLiveControlButtons() {
        micButton?.let {
            it.text = if (wakeWordEnabled) "MIC ON" else "MIC OFF"
            it.setBackgroundColor(
                if (wakeWordEnabled) Color.argb(255, 147, 51, 234)
                else Color.argb(255, 82, 82, 91)
            )
        }
        screenShareButton?.let {
            it.text = if (!ScreenCaptureService.isRunning) "SCREEN" else "STOP SCREEN"
        }
        controlButton?.let {
            it.text = when {
                !HinataAccessibilityService.isConnected() -> "AI CONTROL"
                HinataAccessibilityService.isArmed(this) -> "STOP AI"
                else -> "START AI"
            }
            it.setBackgroundColor(
                if (HinataAccessibilityService.isArmed(this)) Color.argb(255, 185, 28, 28)
                else Color.argb(255, 37, 99, 235)
            )
        }
        callButton?.let {
            val enabled = HinataInCallService.isEnabled(this)
            it.text = if (enabled) "CALL AI ON" else "CALL AI OFF"
            it.setBackgroundColor(
                if (enabled) Color.argb(255, 22, 163, 74)
                else Color.argb(255, 82, 82, 91)
            )
        }
    }

    private fun showScreenPreview() {
        if (screenPreviewContainer != null) return

        val container = FrameLayout(this)
        container.setBackgroundColor(Color.BLACK)
        val preview = ImageView(this)
        preview.scaleType = ImageView.ScaleType.FIT_CENTER
        container.addView(preview, FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)

        val close = Button(this)
        close.text = "STOP"
        close.textSize = 12f
        close.setTextColor(Color.WHITE)
        close.setBackgroundColor(Color.argb(220, 220, 38, 38))
        close.setOnClickListener { stopScreenCapture() }
        val closeParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END
        )
        closeParams.setMargins(8, 8, 8, 8)
        container.addView(close, closeParams)

        val density = resources.displayMetrics.density
        val params = FrameLayout.LayoutParams((220 * density).toInt(), (124 * density).toInt())
        params.gravity = Gravity.TOP or Gravity.END
        params.setMargins((12 * density).toInt(), (12 * density).toInt(), (12 * density).toInt(), (12 * density).toInt())
        findViewById<FrameLayout>(android.R.id.content).addView(container, params)

        screenPreview = preview
        screenPreviewContainer = container
    }

    private fun hideScreenPreview() {
        screenPreviewContainer?.let {
            (it.parent as? FrameLayout)?.removeView(it)
        }
        screenPreviewContainer = null
        screenPreview = null
        updateLiveControlButtons()
    }

    private fun startWakeWordListening() {
        if (!wakeWordEnabled || isListeningForWakeWord) return
        if (!has(Manifest.permission.RECORD_AUDIO)) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_WAKE_MIC)
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return

        mainHandler.post {
            if (!wakeWordEnabled || isListeningForWakeWord) return@post
            if (speechRecognizer == null) {
                speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                    setRecognitionListener(WakeWordListener())
                }
            }

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            }

            try {
                isListeningForWakeWord = true
                speechRecognizer?.startListening(intent)
            } catch (_: Exception) {
                isListeningForWakeWord = false
                scheduleWakeWordRestart()
            }
        }
    }

    private fun stopWakeWordListening() {
        restartWakeWordRunnable?.let(mainHandler::removeCallbacks)
        restartWakeWordRunnable = null
        try {
            speechRecognizer?.stopListening()
            speechRecognizer?.destroy()
        } catch (_: Exception) {
        }
        speechRecognizer = null
        isListeningForWakeWord = false
    }

    private fun scheduleWakeWordRestart(delayMs: Long = 700) {
        if (!wakeWordEnabled) return
        restartWakeWordRunnable?.let(mainHandler::removeCallbacks)
        val runnable = Runnable {
            restartWakeWordRunnable = null
            if (wakeWordEnabled) {
                try {
                    speechRecognizer?.destroy()
                } catch (_: Exception) {
                }
                speechRecognizer = null
                isListeningForWakeWord = false
                startWakeWordListening()
            }
        }
        restartWakeWordRunnable = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun containsWakePhrase(text: String): Boolean {
        val normalized = text.lowercase(Locale.ROOT)
            .replace("[-.,!?]".toRegex(), " ")
            .replace("\\s+".toRegex(), " ")
            .trim()
        return normalized.contains("hey hinata") || normalized.contains("hay hinata") || normalized.contains("hi hinata")
    }

    private fun dispatchWakeWord(phrase: String) {
        dispatchJsEvent("hinata-wake-word", JSONObject().put("phrase", phrase))
        scheduleWakeWordRestart(1200)
    }

    private fun dispatchCallUtterance(text: String) {
        dispatchJsEvent("hinata-call-utterance", JSONObject().put("text", text))
    }

    private inner class WakeWordListener : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}

        override fun onPartialResults(partialResults: Bundle) {
            val phrases = partialResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: return
            for (phrase in phrases) {
                if (containsWakePhrase(phrase)) {
                    dispatchWakeWord(phrase)
                    break
                }
            }
        }

        override fun onResults(results: Bundle) {
            isListeningForWakeWord = false
            val phrases = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: emptyList()
            if (HinataInCallService.isEnabled(this@MainActivity)) {
                phrases.firstOrNull()?.let(::dispatchCallUtterance)
            }
            val matched = phrases.firstOrNull(::containsWakePhrase)
            if (matched != null) dispatchWakeWord(matched) else scheduleWakeWordRestart()
        }

        override fun onError(error: Int) {
            isListeningForWakeWord = false
            val delay = if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) 5000L else 900L
            scheduleWakeWordRestart(delay)
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    private fun showError(failedUrl: String) {
        val cur = homeUrl().replace("\"", "&quot;")
        val html = "<html><head><meta name='viewport' content='width=device-width,initial-scale=1'></head>" +
            "<body style='font-family:sans-serif;background:#faf5ff;color:#4c1d95;padding:24px'>" +
            "<h2>Hinata server nahi mil raha</h2>" +
            "<p>Termux kholkar server chalu karo (port 4040), phir Dobara koshish dabao.</p>" +
            "<p style='font-size:12px;opacity:.7'>Khulne wala address:<br>" + failedUrl.replace("<", "&lt;") + "</p>" +
            "<button style='padding:12px 18px;border:0;border-radius:12px;background:#a855f7;color:#fff;font-size:16px' " +
            "onclick='HinataApp.retry()'>Dobara koshish</button>" +
            "<hr style='margin:24px 0;border:0;border-top:1px solid #ddd'>" +
            "<p>Address badalna ho to:</p>" +
            "<input id='u' value=\"" + cur + "\" style='width:100%;padding:10px;font-size:15px;box-sizing:border-box'>" +
            "<br><br><button style='padding:10px 16px;border:0;border-radius:12px;background:#ec4899;color:#fff;font-size:15px' " +
            "onclick='HinataApp.setUrl(document.getElementById(\"u\").value)'>Save + kholo</button>" +
            "</body></html>"
        web.loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERM) {
            val req = pendingPerm
            pendingPerm = null
            if (req != null) {
                val ok = grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }
                if (ok) req.grant(req.resources) else req.deny()
            }
        }
        if (requestCode == REQ_WAKE_MIC) {
            if (has(Manifest.permission.RECORD_AUDIO)) startWakeWordListening()
        }
        if (requestCode == REQ_CALL_PERMISSIONS || requestCode == REQ_ACTION_PERMISSIONS) {
            updateLiveControlButtons()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_FILE) {
            fileCallback?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data))
            fileCallback = null
        }
        if (requestCode == REQ_SCREEN_CAPTURE) {
            screenCaptureRequestPending = false
            if (resultCode == Activity.RESULT_OK && data != null) {
                val serviceIntent = Intent(this, ScreenCaptureService::class.java).apply {
                    action = ScreenCaptureService.ACTION_START
                    putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, resultCode)
                    putExtra(ScreenCaptureService.EXTRA_DATA, data)
                }
                if (Build.VERSION.SDK_INT >= 26) {
                    startForegroundService(serviceIntent)
                } else {
                    startService(serviceIntent)
                }
                showScreenPreview()
                updateLiveControlButtons()
            } else {
                dispatchJsEvent("hinata-screen-share-status", JSONObject().put("active", false))
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (wakeWordEnabled) startWakeWordListening()
        updateLiveControlButtons()
        mainHandler.postDelayed({ updateLiveControlButtons() }, 800)
    }

    override fun onPause() {
        // Keep wake-word listening active while the activity is in the background.
        super.onPause()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }

    override fun onDestroy() {
        HinataAccessibilityService.onArmedChanged = null
        HinataNotificationListenerService.onNotificationPostedListener = null
        HinataInCallService.onCallStateChanged = null
        HinataFishTts.onEvent = null
        stopWakeWordListening()
        HinataFishTts.stop()
        try {
            unregisterReceiver(screenFrameReceiver)
        } catch (_: Exception) {
        }
        web.destroy()
        super.onDestroy()
    }
}
