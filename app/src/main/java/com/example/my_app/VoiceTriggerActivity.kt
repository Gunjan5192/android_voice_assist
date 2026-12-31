package com.example.my_app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.util.Log

/**
 * Transparent, zero-animation foreground Activity fallback for Android 14/15 OEMs that block
 * background SpeechRecognizer capture from a floating overlay service.
 * Captures a single utterance and finishes immediately.
 */
class VoiceTriggerActivity : Activity() {

    private var voiceManager: VoiceCaptureManager? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        disableTransitions()
        if (!PermissionManager.hasRecordAudio(this)) {
            Log.w(VoiceCaptureManager.TAG, "VoiceTriggerActivity: RECORD_AUDIO missing")
            AssistantRuntimeBus.setBubbleState(BubbleState.ERROR)
            finishNoAnim()
            return
        }

        AssistantRuntimeBus.setBubbleState(BubbleState.LISTENING)
        voiceManager = VoiceCaptureManager(
            context = this,
            completeSilenceMs = 1200L,
            possiblyCompleteSilenceMs = 900L,
            callback = object : VoiceCaptureManager.Callback {
                override fun onReadyForSpeech() {
                    AssistantRuntimeBus.setBubbleState(BubbleState.LISTENING)
                }

                override fun onPartialResult(partialText: String) {
                    AssistantRuntimeBus.setTranscript(partialText)
                }

                override fun onEndOfSpeech() {
                    AssistantRuntimeBus.setBubbleState(BubbleState.THINKING)
                }

                override fun onFinalResult(text: String, hypotheses: List<String>) {
                    AssistantRuntimeBus.setTranscript(text)
                    AssistantRuntimeBus.emitVoiceTriggerResult(text, hypotheses)
                    finishNoAnim()
                }

                override fun onError(errorCode: Int, message: String, recovering: Boolean) {
                    if (!recovering) {
                        AssistantRuntimeBus.setBubbleState(BubbleState.IDLE)
                        finishNoAnim()
                    }
                }
            }
        )
        voiceManager?.startListening(autoRetryNoMatchCount = 1, delayMs = 120L)
    }

    private fun disableTransitions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    private fun finishNoAnim() {
        finish()
        disableTransitions()
    }

    override fun onDestroy() {
        voiceManager?.destroy()
        voiceManager = null
        super.onDestroy()
    }

    companion object {
        fun launch(context: Context) {
            val intent = Intent(context, VoiceTriggerActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            }
            runCatching { context.startActivity(intent) }
                .onFailure { Log.e(VoiceCaptureManager.TAG, "Failed to launch VoiceTriggerActivity: ${it.message}") }
        }
    }
}
