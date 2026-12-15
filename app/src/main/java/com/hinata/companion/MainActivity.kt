package com.hinata.companion

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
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
import android.widget.EditText

/**
 * Phase 1: a WebView shell that opens the Hinata page served by the Termux server.
 * - camera / mic permission for the page (video call, camera frames)
 * - file chooser (photo / video / file attach)
 * - alert / confirm / prompt dialogs
 * - friendly error page with a field to change the server URL
 */
class MainActivity : Activity() {

    companion object {
        const val DEFAULT_URL = "http://localhost:4040/hinata.html"
        const val PREFS = "hinata"
        const val KEY_URL = "url"
        const val REQ_FILE = 1001
        const val REQ_PERM = 1002
    }

    private lateinit var web: WebView
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var pendingPerm: PermissionRequest? = null

    private fun homeUrl(): String =
        getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_URL, DEFAULT_URL) ?: DEFAULT_URL

    private fun has(p: String): Boolean =
        checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    /** Small bridge used only by the built-in error page. */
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
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WebView.setWebContentsDebuggingEnabled(true)

        web = WebView(this)
        setContentView(web)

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
                    .setOnCancelListener { result.cancel() }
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
                    .setOnCancelListener { result.cancel() }
                    .show()
                return true
            }
        }

        web.loadUrl(homeUrl())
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
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_FILE) {
            fileCallback?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data))
            fileCallback = null
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }

    override fun onDestroy() {
        web.destroy()
        super.onDestroy()
    }
}
