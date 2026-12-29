package com.example.my_app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * In-process reactive state bus keeping FloatingBubbleService and MainActivity in sync.
 */
object AssistantRuntimeBus {
    private val _bubbleState = MutableStateFlow(BubbleState.IDLE)
    val bubbleState: StateFlow<BubbleState> = _bubbleState.asStateFlow()

    private val _statusMessage = MutableStateFlow("Tap Speak and give a command")
    val statusMessage: StateFlow<String> = _statusMessage.asStateFlow()

    private val _transcript = MutableStateFlow("")
    val transcript: StateFlow<String> = _transcript.asStateFlow()

    private val _backendOffline = MutableStateFlow(false)
    val backendOffline: StateFlow<Boolean> = _backendOffline.asStateFlow()

    private val _bubbleRunning = MutableStateFlow(false)
    val bubbleRunning: StateFlow<Boolean> = _bubbleRunning.asStateFlow()

    fun setBubbleState(state: BubbleState) {
        _bubbleState.value = state
    }

    fun setStatus(message: String) {
        _statusMessage.value = message
    }

    fun setTranscript(text: String) {
        _transcript.value = text
    }

    fun setBackendOffline(offline: Boolean) {
        _backendOffline.value = offline
    }

    fun setBubbleRunning(running: Boolean) {
        _bubbleRunning.value = running
    }
}
