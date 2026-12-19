package com.hinata.companion

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

class HinataNotificationListenerService : NotificationListenerService() {

    private data class ReplyAction(
        val pendingIntent: PendingIntent,
        val remoteInputs: Array<RemoteInput>
    )

    companion object {
        @Volatile private var activeService: HinataNotificationListenerService? = null
        private val replyActions = ConcurrentHashMap<String, ReplyAction>()
        @Volatile var onNotificationPostedListener: ((JSONObject) -> Unit)? = null
        private val mainHandler = Handler(Looper.getMainLooper())

        fun isConnected(): Boolean = activeService != null

        fun isEnabled(context: Context): Boolean {
            val flat = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            ).orEmpty()
            return flat.contains(context.packageName)
        }

        fun getActiveNotificationsJson(context: Context): String {
            val service = activeService ?: return "[]"
            return try {
                val list = service.activeNotifications ?: return "[]"
                val output = JSONArray()
                for (sbn in list) {
                    if (sbn.packageName == context.packageName) continue
                    output.put(toJson(context, sbn))
                }
                output.toString()
            } catch (_: SecurityException) {
                "[]"
            }
        }

        fun dismissNotification(key: String): Boolean {
            val service = activeService ?: return false
            return try {
                service.cancelNotification(key)
                replyActions.remove(key)
                true
            } catch (_: Exception) {
                false
            }
        }

        fun dismissAllNotifications(): Boolean {
            val service = activeService ?: return false
            return try {
                service.cancelAllNotifications()
                replyActions.clear()
                true
            } catch (_: Exception) {
                false
            }
        }

        fun replyToNotification(key: String, replyText: String): Boolean {
            val service = activeService ?: return false
            if (replyText.isBlank()) return false
            val reply = replyActions[key] ?: return false
            return try {
                val intent = Intent()
                val bundle = Bundle()
                for (remoteInput in reply.remoteInputs) {
                    bundle.putCharSequence(remoteInput.resultKey, replyText)
                }
                RemoteInput.addResultsToIntent(reply.remoteInputs, intent, bundle)
                reply.pendingIntent.send(service, 0, intent)
                true
            } catch (_: Exception) {
                false
            }
        }

        private fun findReplyAction(notification: Notification): ReplyAction? {
            val actions = notification.actions ?: return null
            for (action in actions) {
                val inputs = action.remoteInputs
                val intent = action.actionIntent
                if (inputs != null && inputs.isNotEmpty() && intent != null) {
                    return ReplyAction(intent, inputs)
                }
            }
            return null
        }

        private fun appLabel(context: Context, packageName: String): String {
            return try {
                val pm = context.packageManager
                val info = pm.getApplicationInfo(packageName, 0)
                pm.getApplicationLabel(info).toString()
            } catch (_: Exception) {
                packageName
            }
        }

        private fun toJson(context: Context, sbn: StatusBarNotification): JSONObject {
            val extras = sbn.notification.extras
            val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
            val bigText = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
            val text = if (bigText.isNotBlank()) bigText else {
                extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
            }
            val subText = extras?.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString().orEmpty()
            val reply = findReplyAction(sbn.notification)
            if (reply != null) {
                replyActions[sbn.key] = reply
            }
            return JSONObject()
                .put("key", sbn.key)
                .put("packageName", sbn.packageName)
                .put("appName", appLabel(context, sbn.packageName))
                .put("title", title.take(200))
                .put("text", text.take(600))
                .put("subText", subText.take(200))
                .put("postTime", sbn.postTime)
                .put("clearable", sbn.isClearable)
                .put("ongoing", sbn.isOngoing)
                .put("canReply", reply != null)
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        activeService = this
    }

    override fun onListenerDisconnected() {
        activeService = null
        replyActions.clear()
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        super.onNotificationPosted(sbn)
        if (sbn == null || sbn.packageName == packageName) return
        val json = try {
            toJson(this, sbn)
        } catch (_: Exception) {
            return
        }
        mainHandler.post {
            onNotificationPostedListener?.invoke(json)
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        super.onNotificationRemoved(sbn)
        if (sbn != null) {
            replyActions.remove(sbn.key)
        }
    }
}
