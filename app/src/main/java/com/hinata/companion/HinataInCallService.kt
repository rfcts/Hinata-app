package com.hinata.companion

import android.content.Context
import android.media.AudioManager
import android.telecom.Call
import android.telecom.InCallService
import android.telecom.VideoProfile

class HinataInCallService : InCallService() {

    companion object {
        const val PREFS = "hinata"
        const val KEY_AUTO_ANSWER = "auto_answer_calls"

        fun isEnabled(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_AUTO_ANSWER, false)

        fun setEnabled(context: Context, enabled: Boolean) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_AUTO_ANSWER, enabled)
                .apply()
        }
    }

    override fun onCallAdded(call: Call) {
        super.onCallAdded(call)
        if (!isEnabled(this) || call.state != Call.STATE_RINGING) return

        val audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        call.registerCallback(object : Call.Callback() {
            override fun onStateChanged(updatedCall: Call, state: Int) {
                if (state == Call.STATE_ACTIVE) {
                    audioManager.isSpeakerphoneOn = true
                    HinataFishTts.speakGreeting(applicationContext)
                    updatedCall.unregisterCallback(this)
                }
            }
        })
        call.answer(VideoProfile.STATE_AUDIO_ONLY)
    }

    override fun onCallRemoved(call: Call) {
        super.onCallRemoved(call)
        val audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        audioManager.isSpeakerphoneOn = false
        HinataFishTts.stop()
    }
}
