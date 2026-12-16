package com.hinata.companion

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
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
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.telecom.TelecomManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.app.role.RoleManager
import android.util.DisplayMetrics
import android.view.WindowManager
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.widget.Button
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
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import java.util.Locale
import java.security.MessageDigest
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
    @Volatile private var latestScreenFrame: String? = null
    private var screenShareButton: Button? = null
    private var controlButton: Button? = null
    private var micButton: Button? = null
    private var screenCaptureRequestPending = false
    private var callButton: Button? = null
    @Volatile private var loadedPageOrigin: String? = null
    private val bridgeSessionToken = UUID.randomUUID().toString()

    private val screenFrameReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ScreenCaptureService.ACTION_SCREEN_FRAME) {
                val frame = intent.getStringExtra(ScreenCaptureService.EXTRA_FRAME) ?: return
                latestScreenFrame = frame
                val bytes = Base64.decode(frame, Base64.DEFAULT)
                val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                if (bitmap != null) {
                    screenPreview?.setImageBitmap(bitmap)
                    updateLiveControlButtons()
                    web.evaluateJavascript(
                        "window.dispatchEvent(new CustomEvent('hinata-screen-frame')); window.dispatchEvent(new CustomEvent('hinata-screen-share-status',{detail:{active:true}}));",
                        null
                    )
                }
            } else if (intent?.action == ScreenCaptureService.ACTION_SCREEN_STOPPED) {
                hideScreenPreview()
                web.evaluateJavascript(
                    "window.dispatchEvent(new CustomEvent('hinata-screen-share-status',{detail:{active:false}}));",
                    null
                )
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

    @Suppress("DEPRECATION")
    private fun isValidPoint(x: Int, y: Int): Boolean {
        val metrics = DisplayMetrics()
        windowManager.defaultDisplay.getRealMetrics(metrics)
        return x in 0 until metrics.widthPixels && y in 0 until metrics.heightPixels
    }

    inner class Bridge {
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

        @JavascriptInterface
        fun setWakeWordEnabled(enabled: Boolean) {
            runOnUiThread {
                wakeWordEnabled = enabled
                if (enabled) startWakeWordListening() else stopWakeWordListening()
            }
        }

        @JavascriptInterface
        fun isWakeWordEnabled(): Boolean = wakeWordEnabled

        @JavascriptInterface
        fun startWakeWord() {
            runOnUiThread {
                wakeWordEnabled = true
                startWakeWordListening()
            }
        }

        @JavascriptInterface
        fun stopWakeWord() {
            runOnUiThread {
                wakeWordEnabled = false
                stopWakeWordListening()
            }
        }

        @JavascriptInterface
        fun configureFishTts(token: String, apiKey: String, voiceId: String, endpoint: String, greeting: String) {
            if (!isControlBridgeAllowed(token)) return
            HinataFishTts.configure(this@MainActivity, apiKey, voiceId, endpoint)
            HinataFishTts.setGreeting(this@MainActivity, greeting)
        }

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
        fun requestDefaultDialer(token: String) {
            if (!isControlBridgeAllowed(token)) return
            runOnUiThread { openDefaultDialerSettings() }
        }

        @JavascriptInterface
        fun requestCallPermissions(token: String) {
            if (!isControlBridgeAllowed(token)) return
            runOnUiThread { requestCallPermissions() }
        }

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
            if (isControlBridgeAllowed(token)) latestScreenFrame ?: "" else ""

        @JavascriptInterface
        fun isScreenShareActive(token: String): Boolean =
            isControlBridgeAllowed(token) && latestScreenFrame != null

        @JavascriptInterface
        fun getVisibleUi(token: String): String {
            if (!isControlBridgeAllowed(token) || !HinataAccessibilityService.isArmed(this@MainActivity)) return "[]"
            return HinataAccessibilityService.readVisibleUi()
        }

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
        fun requestSwipe(token: String, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): String {
            if (!isControlBridgeAllowed(token) || !isAutomationReady() ||
                !isValidPoint(x1, y1) || !isValidPoint(x2, y2)
            ) return ""
            val actionId = UUID.randomUUID().toString()
            val duration = durationMs.coerceIn(100, 2000).toLong()
            runOnUiThread { HinataAccessibilityService.requestSwipe(actionId, x1, y1, x2, y2, duration) }
            return actionId
        }

        @JavascriptInterface
        fun requestTypeText(token: String, text: String): String {
            if (!isControlBridgeAllowed(token) || !isAutomationReady() || text.isBlank() || text.length > 500) return ""
            val actionId = UUID.randomUUID().toString()
            runOnUiThread { HinataAccessibilityService.requestTypeText(actionId, text) }
            return actionId
        }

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
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        HinataAccessibilityService.setArmed(this, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WebView.setWebContentsDebuggingEnabled(true)
        projectionManager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager

        val filter = IntentFilter().apply {
            addAction(ScreenCaptureService.ACTION_SCREEN_FRAME)
            addAction(ScreenCaptureService.ACTION_SCREEN_STOPPED)
        }
        if (android.os.Build.VERSION.SDK_INT >= 33) {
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
                        "window.HinataNativeSession='$bridgeSessionToken';",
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
                } catch (e: Exception) {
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

        if (!has(Manifest.permission.RECORD_AUDIO)) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_WAKE_MIC)
        } else {
            startWakeWordListening()
        }
    }

    private fun requestCallPermissions() {
        val needed = arrayOf(
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_CALL_LOG,
            Manifest.permission.ANSWER_PHONE_CALLS
        ).filterNot(::has).toTypedArray()
        if (needed.isNotEmpty()) {
            requestPermissions(needed, REQ_CALL_PERMISSIONS)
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
        if (android.os.Build.VERSION.SDK_INT >= 29) {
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
            startActivity(Intent(TelecomManager.ACTION_CHANGE_DEFAULT_DIALER)
                .putExtra(TelecomManager.EXTRA_CHANGE_DEFAULT_DIALER_PACKAGE_NAME, packageName))
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
        }
    }

    private fun requestScreenCapture() {
        if (latestScreenFrame != null || screenCaptureRequestPending) return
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
                if (latestScreenFrame == null) requestScreenCapture() else stopScreenCapture()
            }
        }
        controlButton = Button(this).apply {
            setTextColor(Color.WHITE)
            setOnClickListener {
                if (!HinataAccessibilityService.isConnected()) {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("Enable Hinata AI control")
                        .setMessage(
                            "Android Accessibility permission lets Hinata read visible screen labels " +
                                "and control apps. Turn on “Hinata AI control” in Android settings."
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
            it.text = if (latestScreenFrame == null) "SCREEN" else "STOP SCREEN"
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

    private fun showScreenShareButton(root: FrameLayout) {
        val density = resources.displayMetrics.density
        val button = Button(this)
        button.text = "SHARE SCREEN"
        button.textSize = 12f
        button.setTextColor(Color.WHITE)
        button.setBackgroundColor(Color.argb(230, 147, 51, 234))
        button.setOnClickListener { requestScreenCapture() }
        val params = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.START
        )
        params.setMargins((12 * density).toInt(), (12 * density).toInt(), (12 * density).toInt(), (12 * density).toInt())
        root.addView(button, params)
        screenShareButton = button
    }

    private fun showControlButton(root: FrameLayout) {
        val density = resources.displayMetrics.density
        val button = Button(this)
        button.textSize = 12f
        button.setTextColor(Color.WHITE)
        button.setBackgroundColor(Color.argb(230, 37, 99, 235))
        button.setOnClickListener {
            if (!HinataAccessibilityService.isConnected()) {
                AlertDialog.Builder(this)
                    .setTitle("Enable Hinata AI control")
                    .setMessage(
                        "Android Accessibility permission lets Hinata read visible screen labels " +
                            "and control other apps. Turn on “Hinata AI control” in the settings that open. " +
                            "You can stop control from the red H STOP badge."
                    )
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Open settings") { _, _ ->
                        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    }
                    .show()
            } else {
                val enable = !HinataAccessibilityService.isArmed(this)
                HinataAccessibilityService.setArmed(this, enable)
                updateControlButton()
            }
        }
        val params = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.END
        )
        params.setMargins((12 * density).toInt(), (12 * density).toInt(), (12 * density).toInt(), (12 * density).toInt())
        root.addView(button, params)
        controlButton = button
        updateControlButton()
    }

    private fun updateControlButton() {
        val button = controlButton ?: return
        button.text = when {
            !HinataAccessibilityService.isConnected() -> "ENABLE AI CONTROL"
            HinataAccessibilityService.isArmed(this) -> "STOP AI CONTROL"
            else -> "START AI CONTROL"
        }
        button.setBackgroundColor(
            if (HinataAccessibilityService.isArmed(this)) Color.argb(230, 185, 28, 28)
            else Color.argb(230, 37, 99, 235)
        )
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
        (findViewById<FrameLayout>(android.R.id.content)).addView(container, params)

        screenPreview = preview
        screenPreviewContainer = container
    }

    private fun hideScreenPreview() {
        screenPreviewContainer?.let {
            (it.parent as? FrameLayout)?.removeView(it)
        }
        screenPreviewContainer = null
        screenPreview = null
        latestScreenFrame = null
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
                speechRecognizer?.destroy()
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
        val escaped = phrase.replace("\\", "\\\\")
            .replace("'", "\\'")
            .replace("\n", " ")
        mainHandler.post {
            web.evaluateJavascript("""
                window.dispatchEvent(new CustomEvent('hinata-wake-word', {
                    detail: { phrase: '$escaped' }
                }));
            """.trimIndent(), null)
        }
        scheduleWakeWordRestart(1200)
    }

    private fun dispatchCallUtterance(text: String) {
        val escaped = text.replace("\\", "\\\\")
            .replace("'", "\\'")
            .replace("\n", " ")
        mainHandler.post {
            web.evaluateJavascript("""
                window.dispatchEvent(new CustomEvent('hinata-call-utterance', {
                    detail: { text: '$escaped' }
                }));
            """.trimIndent(), null)
        }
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
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            if (granted) startWakeWordListening()
        }
        if (requestCode == REQ_CALL_PERMISSIONS) {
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
                if (android.os.Build.VERSION.SDK_INT >= 26) {
                    startForegroundService(serviceIntent)
                } else {
                    startService(serviceIntent)
                }
                showScreenPreview()
                updateLiveControlButtons()
            } else {
                web.evaluateJavascript(
                    "window.dispatchEvent(new CustomEvent('hinata-screen-share-status',{detail:{active:false}}));",
                    null
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (wakeWordEnabled) startWakeWordListening()
        updateControlButton()
        updateLiveControlButtons()
        mainHandler.postDelayed({ updateControlButton() }, 1000)
    }

    override fun onPause() {
        // Keep wake-word listening active while the activity is in the background.
        // Closing/destroying the activity is handled by onDestroy().
        super.onPause()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }

    override fun onDestroy() {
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
