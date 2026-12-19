package com.hinata.companion

import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.telecom.Call
import android.telecom.InCallService
import android.telecom.VideoProfile
import org.json.JSONObject

class HinataInCallService : InCallService() {

    companion object {
        const val PREFS = "hinata"
        const val KEY_AUTO_ANSWER = "auto_answer_calls"

        @Volatile private var activeService: HinataInCallService? = null
        @Volatile private var currentCall: Call? = null
        @Volatile private var currentState: String = "idle"
        @Volatile private var currentNumber: String = ""
        @Volatile private var currentCallerName: String = ""
        @Volatile var onCallStateChanged: ((JSONObject) -> Unit)? = null
        private val mainHandler = Handler(Looper.getMainLooper())

        fun isEnabled(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_AUTO_ANSWER, false)

        fun setEnabled(context: Context, enabled: Boolean) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_AUTO_ANSWER, enabled)
                .apply()
        }

        fun getCallStateJson(): String = buildStateObject().toString()

        fun answerCurrentCall(): Boolean {
            val call = currentCall ?: return false
            return try {
                call.answer(VideoProfile.STATE_AUDIO_ONLY)
                true
            } catch (_: Exception) {
                false
            }
        }

        fun endCurrentCall(): Boolean {
            val call = currentCall ?: return false
            return try {
                val state = callStateOf(call)
                if (state == Call.STATE_RINGING) {
                    call.reject(false, null)
                } else {
                    call.disconnect()
                }
                true
            } catch (_: Exception) {
                false
            }
        }

        fun setMuted(muted: Boolean): Boolean {
            val service = activeService ?: return false
            return try {
                service.setMuted(muted)
                true
            } catch (_: Exception) {
                false
            }
        }

        fun setSpeaker(enabled: Boolean): Boolean {
            val service = activeService ?: return false
            return try {
                val audioManager = service.getSystemService(AUDIO_SERVICE) as AudioManager
                @Suppress("DEPRECATION")
                audioManager.isSpeakerphoneOn = enabled
                true
            } catch (_: Exception) {
                false
            }
        }

        @Suppress("DEPRECATION")
        private fun callStateOf(call: Call): Int =
            if (Build.VERSION.SDK_INT >= 31) call.details.state else call.state

        private fun stateName(state: Int): String = when (state) {
            Call.STATE_NEW -> "new"
            Call.STATE_DIALING -> "dialing"
            Call.STATE_RINGING -> "ringing"
            Call.STATE_HOLDING -> "holding"
            Call.STATE_ACTIVE -> "active"
            Call.STATE_DISCONNECTED -> "disconnected"
            Call.STATE_CONNECTING -> "connecting"
            Call.STATE_DISCONNECTING -> "disconnecting"
            else -> "idle"
        }

        private fun buildStateObject(): JSONObject = JSONObject()
            .put("state", currentState)
            .put("number", currentNumber)
            .put("callerName", currentCallerName)
            .put("hasCall", currentCall != null)

        private fun emitState(state: String, number: String, callerName: String) {
            currentState = state
            currentNumber = number
            currentCallerName = callerName
            val payload = buildStateObject()
            mainHandler.post {
                onCallStateChanged?.invoke(payload)
            }
        }
    }

    private val callCallback = object : Call.Callback() {
        override fun onStateChanged(updatedCall: Call, state: Int) {
            val number = updatedCall.details?.handle?.schemeSpecificPart.orEmpty()
            val name = updatedCall.details?.callerDisplayName.orEmpty()
            emitState(stateName(state), number, name)

            if (state == Call.STATE_ACTIVE && isEnabled(this@HinataInCallService)) {
                setSpeaker(true)
                HinataFishTts.speakGreeting(applicationContext)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        activeService = this
    }

    override fun onDestroy() {
        if (activeService === this) activeService = null
        super.onDestroy()
    }

    override fun onCallAdded(call: Call) {
        super.onCallAdded(call)
        currentCall = call
        val number = call.details?.handle?.schemeSpecificPart.orEmpty()
        val name = call.details?.callerDisplayName.orEmpty()
        val state = callStateOf(call)
        call.registerCallback(callCallback)
        emitState(stateName(state), number, name)

        if (isEnabled(this) && state == Call.STATE_RINGING) {
            try {
                call.answer(VideoProfile.STATE_AUDIO_ONLY)
            } catch (_: Exception) {
            }
        }
    }

    override fun onCallRemoved(call: Call) {
        super.onCallRemoved(call)
        try {
            call.unregisterCallback(callCallback)
        } catch (_: Exception) {
        }
        if (currentCall === call) {
            currentCall = null
            emitState("idle", "", "")
        }
        try {
            val audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = false
        } catch (_: Exception) {
        }
        HinataFishTts.stop()
    }
}
