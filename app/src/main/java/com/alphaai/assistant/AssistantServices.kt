package com.alphaai.assistant.assistant

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import com.alphaai.assistant.ChatActivity

/**
 * Declared in the manifest so Alpha AI can be picked as the device's default
 * digital assistant (RoleManager.ROLE_ASSISTANT / system default apps).
 */
class AlphaVoiceInteractionService : VoiceInteractionService()

class AlphaVoiceInteractionSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession {
        return AlphaVoiceInteractionSession(this)
    }
}

/** When the assistant is invoked (long-press home, gesture), open the chat. */
class AlphaVoiceInteractionSession(context: Context) : VoiceInteractionSession(context) {

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        val intent = Intent(context, ChatActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(ChatActivity.EXTRA_START_VOICE, true)
        startAssistantActivity(intent)
        finish()
    }
}
