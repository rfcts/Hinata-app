package com.hinata.companion

import android.Manifest
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.AlarmClock
import android.provider.Settings
import android.telephony.SmsManager
import android.util.DisplayMetrics
import android.view.KeyEvent
import android.view.WindowManager
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object HinataPhoneActions {

    private fun has(context: Context, permission: String): Boolean =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun startActivitySafe(context: Context, intent: Intent): Boolean {
        return try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun getScreenMetrics(context: Context): IntArray {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= 30) {
            val bounds = wm.currentWindowMetrics.bounds
            intArrayOf(bounds.width(), bounds.height(), context.resources.displayMetrics.densityDpi)
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            intArrayOf(metrics.widthPixels, metrics.heightPixels, metrics.densityDpi)
        }
    }

    fun getScreenInfoJson(context: Context): String {
        val m = getScreenMetrics(context)
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        @Suppress("DEPRECATION")
        val rotation = wm.defaultDisplay?.rotation ?: 0
        return JSONObject()
            .put("width", m[0])
            .put("height", m[1])
            .put("densityDpi", m[2])
            .put("density", context.resources.displayMetrics.density.toDouble())
            .put("rotation", rotation * 90)
            .toString()
    }

    fun listInstalledApps(context: Context): String {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = if (Build.VERSION.SDK_INT >= 33) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
        }
        val seen = HashSet<String>()
        val items = ArrayList<Pair<String, String>>()
        for (info in resolved) {
            val pkg = info.activityInfo?.packageName ?: continue
            if (!seen.add(pkg)) continue
            val label = try {
                info.loadLabel(pm).toString().trim()
            } catch (_: Exception) {
                pkg
            }
            items.add(label to pkg)
        }
        items.sortBy { it.first.lowercase(Locale.ROOT) }
        val array = JSONArray()
        for ((label, pkg) in items) {
            array.put(JSONObject().put("name", label).put("packageName", pkg))
        }
        return array.toString()
    }

    fun openApp(context: Context, nameOrPackage: String): Boolean {
        val query = nameOrPackage.trim()
        if (query.isEmpty()) return false
        val pm = context.packageManager

        // Direct package match first.
        pm.getLaunchIntentForPackage(query)?.let { launchIntent ->
            return startActivitySafe(context, launchIntent)
        }

        // Otherwise match by app label (exact first, then partial).
        val qLower = query.lowercase(Locale.ROOT)
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = if (Build.VERSION.SDK_INT >= 33) {
            pm.queryIntentActivities(mainIntent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(mainIntent, 0)
        }

        var partialPkg: String? = null
        for (info in resolved) {
            val pkg = info.activityInfo?.packageName ?: continue
            val label = try {
                info.loadLabel(pm).toString().trim().lowercase(Locale.ROOT)
            } catch (_: Exception) {
                ""
            }
            if (label == qLower) {
                pm.getLaunchIntentForPackage(pkg)?.let { return startActivitySafe(context, it) }
            }
            if (partialPkg == null && (label.contains(qLower) || pkg.lowercase(Locale.ROOT).contains(qLower))) {
                partialPkg = pkg
            }
        }
        if (partialPkg != null) {
            pm.getLaunchIntentForPackage(partialPkg)?.let { return startActivitySafe(context, it) }
        }
        return false
    }

    fun openUrl(context: Context, rawUrl: String): Boolean {
        val url = rawUrl.trim()
        if (url.isEmpty()) return false
        val uri = try {
            Uri.parse(url)
        } catch (_: Exception) {
            return false
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
        val allowed = setOf("http", "https", "geo", "mailto", "market", "tel", "smsto", "content")
        if (scheme !in allowed) return false
        return startActivitySafe(context, Intent(Intent.ACTION_VIEW, uri))
    }

    fun openSettings(context: Context, section: String): Boolean {
        val action = when (section.trim().lowercase(Locale.ROOT)) {
            "wifi", "wi-fi" -> Settings.ACTION_WIFI_SETTINGS
            "bluetooth", "bt" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "display", "screen" -> Settings.ACTION_DISPLAY_SETTINGS
            "sound", "volume", "audio" -> Settings.ACTION_SOUND_SETTINGS
            "battery" -> Settings.ACTION_BATTERY_SAVER_SETTINGS
            "location", "gps" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
            "apps", "applications" -> Settings.ACTION_APPLICATION_SETTINGS
            "accessibility" -> Settings.ACTION_ACCESSIBILITY_SETTINGS
            "notifications", "notification_listener" -> Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS
            "date", "time" -> Settings.ACTION_DATE_SETTINGS
            "airplane", "flight" -> Settings.ACTION_AIRPLANE_MODE_SETTINGS
            "storage" -> Settings.ACTION_INTERNAL_STORAGE_SETTINGS
            "security" -> Settings.ACTION_SECURITY_SETTINGS
            "default_apps" -> Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS
            "dnd", "do_not_disturb" -> Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS
            "write_settings" -> {
                val intent = Intent(
                    Settings.ACTION_MANAGE_WRITE_SETTINGS,
                    Uri.parse("package:${context.packageName}")
                )
                return startActivitySafe(context, intent)
            }
            "data", "mobile_data" -> Settings.ACTION_DATA_ROAMING_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
        return startActivitySafe(context, Intent(action))
    }

    fun dialOrCall(context: Context, number: String, directCall: Boolean): String {
        val clean = number.replace(Regex("[^0-9+*#]"), "")
        if (clean.isEmpty()) return "invalid_number"
        val uri = Uri.parse("tel:${Uri.encode(clean)}")
        if (directCall && has(context, Manifest.permission.CALL_PHONE)) {
            if (startActivitySafe(context, Intent(Intent.ACTION_CALL, uri))) return "calling"
        }
        return if (startActivitySafe(context, Intent(Intent.ACTION_DIAL, uri))) "dialer_opened" else "failed"
    }

    fun composeOrSendSms(context: Context, number: String, body: String, sendDirectly: Boolean): String {
        val clean = number.replace(Regex("[^0-9+]"), "")
        if (clean.isEmpty()) return "invalid_number"
        if (sendDirectly && body.isNotBlank() && has(context, Manifest.permission.SEND_SMS)) {
            return try {
                val smsManager = if (Build.VERSION.SDK_INT >= 31) {
                    context.getSystemService(SmsManager::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    SmsManager.getDefault()
                }
                val parts = smsManager.divideMessage(body)
                if (parts.size > 1) {
                    smsManager.sendMultipartTextMessage(clean, null, parts, null, null)
                } else {
                    smsManager.sendTextMessage(clean, null, body, null, null)
                }
                "sent"
            } catch (_: Exception) {
                "failed"
            }
        }
        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(clean)}")).apply {
            putExtra("sms_body", body)
        }
        return if (startActivitySafe(context, intent)) "composer_opened" else "failed"
    }

    fun openWhatsAppChat(context: Context, number: String, message: String): Boolean {
        val digits = number.replace(Regex("[^0-9]"), "")
        val url = if (digits.isNotEmpty()) {
            "https://wa.me/$digits?text=${Uri.encode(message)}"
        } else {
            "https://wa.me/?text=${Uri.encode(message)}"
        }
        val targeted = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            setPackage("com.whatsapp")
        }
        if (startActivitySafe(context, targeted)) return true
        return startActivitySafe(context, Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    }

    fun shareText(context: Context, text: String, title: String): Boolean {
        if (text.isBlank()) return false
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        val chooser = Intent.createChooser(send, title.ifBlank { "Share" })
        return startActivitySafe(context, chooser)
    }

    fun setAlarm(context: Context, hour: Int, minute: Int, message: String, skipUi: Boolean): Boolean {
        if (hour !in 0..23 || minute !in 0..59) return false
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour)
            putExtra(AlarmClock.EXTRA_MINUTES, minute)
            if (message.isNotBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, message)
            putExtra(AlarmClock.EXTRA_SKIP_UI, skipUi)
        }
        return startActivitySafe(context, intent)
    }

    fun setTimer(context: Context, seconds: Int, message: String, skipUi: Boolean): Boolean {
        if (seconds <= 0) return false
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            if (message.isNotBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, message)
            putExtra(AlarmClock.EXTRA_SKIP_UI, skipUi)
        }
        return startActivitySafe(context, intent)
    }

    fun showAlarms(context: Context): Boolean =
        startActivitySafe(context, Intent(AlarmClock.ACTION_SHOW_ALARMS))

    fun showTimers(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= 26) {
            startActivitySafe(context, Intent(AlarmClock.ACTION_SHOW_TIMERS))
        } else {
            showAlarms(context)
        }
    }

    fun setTorch(context: Context, enabled: Boolean): Boolean {
        return try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val cameraId = cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return false
            cm.setTorchMode(cameraId, enabled)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun hasTorch(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            cm.cameraIdList.any { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun streamFromName(stream: String): Int = when (stream.trim().lowercase(Locale.ROOT)) {
        "ring", "ringer" -> AudioManager.STREAM_RING
        "alarm" -> AudioManager.STREAM_ALARM
        "notification", "notif" -> AudioManager.STREAM_NOTIFICATION
        "call", "voice_call" -> AudioManager.STREAM_VOICE_CALL
        else -> AudioManager.STREAM_MUSIC
    }

    fun setVolume(context: Context, stream: String, percent: Int, showUi: Boolean): Boolean {
        return try {
            val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val type = streamFromName(stream)
            val max = audio.getStreamMaxVolume(type)
            val clamped = percent.coerceIn(0, 100)
            val value = Math.round(max * clamped / 100f)
            val flags = if (showUi) AudioManager.FLAG_SHOW_UI else 0
            audio.setStreamVolume(type, value, flags)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun adjustVolume(context: Context, stream: String, direction: String, showUi: Boolean): Boolean {
        return try {
            val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val type = streamFromName(stream)
            val dir = when (direction.trim().lowercase(Locale.ROOT)) {
                "up", "raise", "+" -> AudioManager.ADJUST_RAISE
                "down", "lower", "-" -> AudioManager.ADJUST_LOWER
                "mute" -> AudioManager.ADJUST_MUTE
                "unmute" -> AudioManager.ADJUST_UNMUTE
                "toggle_mute" -> AudioManager.ADJUST_TOGGLE_MUTE
                else -> return false
            }
            val flags = if (showUi) AudioManager.FLAG_SHOW_UI else 0
            audio.adjustStreamVolume(type, dir, flags)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun getVolumesObject(context: Context): JSONObject {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        fun pct(type: Int): Int {
            val max = audio.getStreamMaxVolume(type).coerceAtLeast(1)
            return Math.round(audio.getStreamVolume(type) * 100f / max)
        }
        return JSONObject()
            .put("media", pct(AudioManager.STREAM_MUSIC))
            .put("ring", pct(AudioManager.STREAM_RING))
            .put("alarm", pct(AudioManager.STREAM_ALARM))
            .put("notification", pct(AudioManager.STREAM_NOTIFICATION))
            .put("call", pct(AudioManager.STREAM_VOICE_CALL))
    }

    fun setRingerMode(context: Context, mode: String): Boolean {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val target = when (mode.trim().lowercase(Locale.ROOT)) {
            "normal" -> AudioManager.RINGER_MODE_NORMAL
            "vibrate" -> AudioManager.RINGER_MODE_VIBRATE
            "silent" -> {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                if (!nm.isNotificationPolicyAccessGranted) {
                    openSettings(context, "dnd")
                    return false
                }
                AudioManager.RINGER_MODE_SILENT
            }
            else -> return false
        }
        return try {
            audio.ringerMode = target
            true
        } catch (_: Exception) {
            false
        }
    }

    fun setScreenBrightness(context: Context, percent: Int): Boolean {
        if (!Settings.System.canWrite(context)) {
            openSettings(context, "write_settings")
            return false
        }
        return try {
            val clamped = percent.coerceIn(0, 100)
            val value = Math.round(clamped * 255f / 100f).coerceIn(1, 255)
            Settings.System.putInt(
                context.contentResolver,
                Settings.System.SCREEN_BRIGHTNESS_MODE,
                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
            )
            Settings.System.putInt(
                context.contentResolver,
                Settings.System.SCREEN_BRIGHTNESS,
                value
            )
            true
        } catch (_: Exception) {
            false
        }
    }

    fun mediaControl(context: Context, action: String): Boolean {
        val keyCode = when (action.trim().lowercase(Locale.ROOT)) {
            "play_pause", "toggle" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous", "prev" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "stop" -> KeyEvent.KEYCODE_MEDIA_STOP
            else -> return false
        }
        return try {
            val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val now = SystemClock.uptimeMillis()
            audio.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
            audio.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
            true
        } catch (_: Exception) {
            false
        }
    }

    fun setClipboard(context: Context, text: String): Boolean {
        return try {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Hinata", text))
            true
        } catch (_: Exception) {
            false
        }
    }

    fun getClipboard(context: Context): String {
        return try {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = cm.primaryClip ?: return ""
            if (clip.itemCount == 0) "" else clip.getItemAt(0).coerceToText(context)?.toString().orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    fun vibrate(context: Context, durationMs: Long): Boolean {
        val clamped = durationMs.coerceIn(10L, 2000L)
        return try {
            val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= 31) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (vibrator == null || !vibrator.hasVibrator()) return false
            if (Build.VERSION.SDK_INT >= 26) {
                vibrator.vibrate(VibrationEffect.createOneShot(clamped, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(clamped)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    fun getDeviceStatusJson(context: Context): String {
        val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val batteryPct = if (level >= 0 && scale > 0) Math.round(level * 100f / scale) else -1
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL

        var networkType = "none"
        var connected = false
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val active = cm.activeNetwork
            val caps = active?.let { cm.getNetworkCapabilities(it) }
            if (caps != null) {
                connected = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                networkType = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> "bluetooth"
                    else -> "other"
                }
            }
        } catch (_: Exception) {
        }

        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val ringerMode = when (audio.ringerMode) {
            AudioManager.RINGER_MODE_SILENT -> "silent"
            AudioManager.RINGER_MODE_VIBRATE -> "vibrate"
            else -> "normal"
        }

        val now = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US).format(Date())
        val metrics = getScreenMetrics(context)

        return JSONObject()
            .put("time", now)
            .put("batteryPercent", batteryPct)
            .put("charging", charging)
            .put("networkConnected", connected)
            .put("networkType", networkType)
            .put("ringerMode", ringerMode)
            .put("volumes", getVolumesObject(context))
            .put("hasTorch", hasTorch(context))
            .put("screenWidth", metrics[0])
            .put("screenHeight", metrics[1])
            .put("sdkInt", Build.VERSION.SDK_INT)
            .put("model", Build.MODEL ?: "")
            .put("manufacturer", Build.MANUFACTURER ?: "")
            .put("foregroundPackage", HinataAccessibilityService.getForegroundPackage())
            .put("accessibilityConnected", HinataAccessibilityService.isConnected())
            .put("accessibilityArmed", HinataAccessibilityService.isArmed(context))
            .put("screenShareActive", ScreenCaptureService.isRunning)
            .put("notificationListenerEnabled", HinataNotificationListenerService.isEnabled(context))
            .put("notificationListenerConnected", HinataNotificationListenerService.isConnected())
            .put("callAiEnabled", HinataInCallService.isEnabled(context))
            .put("fishTtsConfigured", HinataFishTts.hasApiKey(context))
            .put("canWriteSettings", Settings.System.canWrite(context))
            .put("canCallPhone", has(context, Manifest.permission.CALL_PHONE))
            .put("canSendSms", has(context, Manifest.permission.SEND_SMS))
            .toString()
    }
}
