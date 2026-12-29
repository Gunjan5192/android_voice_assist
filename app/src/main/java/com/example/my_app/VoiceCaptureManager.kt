package com.example.my_app

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Resilient, leak-free SpeechRecognizer wrapper engineered for repeated floating-bubble use:
 * - Prevents Android's 2–3 session SpeechRecognizer wedge bug by recreating the recognizer cleanly
 *   after errors or every 3 completed sessions.
 * - Uses a session generation counter + explicit retry runnable so stale callbacks from a previous
 *   command can never abort or hijack a new listening session.
 * - Keeps en-IN + EXTRA_PREFER_OFFLINE=false + EXTRA_MAX_RESULTS=5 for Indian names/Hinglish accuracy.
 * - Manages transient audio focus & Bluetooth headset mic cleanly without leaking SCO state.
 */
class VoiceCaptureManager(
    context: Context,
    private val completeSilenceMs: Long = 1250L,
    private val possiblyCompleteSilenceMs: Long = 950L,
    private val callback: Callback
) {

    interface Callback {
        fun onReadyForSpeech()
        fun onPartialResult(partialText: String)
        fun onEndOfSpeech()
        fun onFinalResult(text: String, hypotheses: List<String> = listOf(text))
        fun onError(errorCode: Int, message: String, recovering: Boolean)
        fun onRmsChanged(rmsdB: Float) {}
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private var speechRecognizer: SpeechRecognizer? = null
    private var focusRequest: AudioFocusRequest? = null
    private var hasAudioFocus = false
    private var bluetoothScoStarted = false
    private var commDeviceActive = false

    private val sessionGen = AtomicInteger(0)
    private var pendingRunnable: Runnable? = null
    private var completedSessionsSinceRecreate = 0
    private var needsRecreateNext = false

    @Volatile
    var isListening: Boolean = false
        private set

    @Volatile
    private var pausedForTts: Boolean = false

    private var busyRetryCount = 0
    private var noMatchRetryCount = 0
    private var maxNoMatchRetries = 0
    private var isDestroyed = false

    private val preferredLanguageTag: String
        get() {
            val deviceLang = Locale.getDefault().toLanguageTag()
            return if (deviceLang.isBlank() || deviceLang.equals("und", ignoreCase = true)) "en-IN" else "en-IN"
        }

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            if (isListening) cancel()
        }
    }

    private fun clearPendingRunnable() {
        pendingRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingRunnable = null
    }

    private fun postDelayedScoped(delayMs: Long, gen: Int, block: () -> Unit) {
        clearPendingRunnable()
        val r = Runnable {
            pendingRunnable = null
            if (!isDestroyed && !pausedForTts && sessionGen.get() == gen) {
                block()
            }
        }
        pendingRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun ensureRecognizer(): SpeechRecognizer {
        if (needsRecreateNext || completedSessionsSinceRecreate >= 3) {
            destroyRecognizerOnly()
            needsRecreateNext = false
            completedSessionsSinceRecreate = 0
        }
        val existing = speechRecognizer
        if (existing != null) return existing
        val created = SpeechRecognizer.createSpeechRecognizer(appContext)
        created.setRecognitionListener(listener)
        speechRecognizer = created
        return created
    }

    private fun destroyRecognizerOnly() {
        val old = speechRecognizer
        speechRecognizer = null
        if (old != null) {
            runCatching { old.cancel() }
            runCatching { old.destroy() }
        }
    }

    fun startListening(autoRetryNoMatchCount: Int = 0) {
        if (isDestroyed) return
        val gen = sessionGen.incrementAndGet()
        clearPendingRunnable()
        mainHandler.post {
            if (isDestroyed || sessionGen.get() != gen) return@post
            if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
                callback.onError(SpeechRecognizer.ERROR_CLIENT, "Speech unavailable.", recovering = false)
                return@post
            }
            pausedForTts = false
            maxNoMatchRetries = autoRetryNoMatchCount
            noMatchRetryCount = 0
            busyRetryCount = 0
            startListeningInternal(gen)
        }
    }

    private fun startListeningInternal(gen: Int) {
        if (isDestroyed || pausedForTts || sessionGen.get() != gen) return
        acquireAudioFocusAndBluetooth()
        val recognizer = ensureRecognizer()
        runCatching { recognizer.cancel() }

        val lang = preferredLanguageTag
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, lang)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, completeSilenceMs)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, possiblyCompleteSilenceMs)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 600L)
        }

        try {
            recognizer.startListening(intent)
        } catch (_: Exception) {
            needsRecreateNext = true
            runCatching { ensureRecognizer().startListening(intent) }.onFailure {
                releaseAudioFocusAndBluetooth()
                isListening = false
                needsRecreateNext = true
                callback.onError(SpeechRecognizer.ERROR_CLIENT, "Could not start mic.", recovering = false)
            }
        }
    }

    fun pauseForTts() {
        pausedForTts = true
        sessionGen.incrementAndGet()
        clearPendingRunnable()
        mainHandler.post {
            isListening = false
            runCatching { speechRecognizer?.cancel() }
            releaseAudioFocusAndBluetooth()
        }
    }

    fun resumeAfterTts(shouldListenNow: Boolean) {
        pausedForTts = false
        if (shouldListenNow && !isDestroyed) {
            val gen = sessionGen.incrementAndGet()
            postDelayedScoped(160L, gen) {
                startListening(autoRetryNoMatchCount = 1)
            }
        }
    }

    fun cancel() {
        sessionGen.incrementAndGet()
        clearPendingRunnable()
        mainHandler.post {
            isListening = false
            runCatching { speechRecognizer?.cancel() }
            releaseAudioFocusAndBluetooth()
        }
    }

    fun destroy() {
        isDestroyed = true
        pausedForTts = true
        sessionGen.incrementAndGet()
        clearPendingRunnable()
        destroyRecognizerOnly()
        isListening = false
        releaseAudioFocusAndBluetooth()
    }

    private fun acquireAudioFocusAndBluetooth() {
        if (!hasAudioFocus) {
            val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                    .setAudioAttributes(attrs)
                    .setAcceptsDelayedFocusGain(false)
                    .setOnAudioFocusChangeListener(focusChangeListener)
                    .build()
                focusRequest = req
                audioManager.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                audioManager.requestAudioFocus(
                    focusChangeListener,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE
                )
            }
            hasAudioFocus = (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        }

        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val btDevice = audioManager.availableCommunicationDevices.firstOrNull { device ->
                    device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        device.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                }
                if (btDevice != null) {
                    commDeviceActive = audioManager.setCommunicationDevice(btDevice)
                }
            } else {
                @Suppress("DEPRECATION")
                if (audioManager.isBluetoothScoAvailableOffCall && !audioManager.isBluetoothScoOn) {
                    @Suppress("DEPRECATION")
                    audioManager.startBluetoothSco()
                    @Suppress("DEPRECATION")
                    audioManager.isBluetoothScoOn = true
                    bluetoothScoStarted = true
                }
            }
        }
    }

    private fun releaseAudioFocusAndBluetooth() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && commDeviceActive) {
                audioManager.clearCommunicationDevice()
                commDeviceActive = false
            }
            if (bluetoothScoStarted) {
                @Suppress("DEPRECATION")
                audioManager.isBluetoothScoOn = false
                @Suppress("DEPRECATION")
                audioManager.stopBluetoothSco()
                bluetoothScoStarted = false
            }
        }
        if (hasAudioFocus) {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
                    focusRequest = null
                } else {
                    @Suppress("DEPRECATION")
                    audioManager.abandonAudioFocus(focusChangeListener)
                }
            }
            hasAudioFocus = false
        }
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            if (pausedForTts || isDestroyed) {
                cancel()
                return
            }
            isListening = true
            busyRetryCount = 0
            callback.onReadyForSpeech()
        }

        override fun onBeginningOfSpeech() {}

        override fun onRmsChanged(rmsdB: Float) {
            if (!pausedForTts && isListening) callback.onRmsChanged(rmsdB)
        }

        override fun onBufferReceived(buffer: ByteArray?) {}

        override fun onEndOfSpeech() {
            isListening = false
            if (!pausedForTts && !isDestroyed) callback.onEndOfSpeech()
        }

        override fun onError(error: Int) {
            isListening = false
            val gen = sessionGen.get()
            if (pausedForTts || isDestroyed) {
                releaseAudioFocusAndBluetooth()
                return
            }
            needsRecreateNext = (error != SpeechRecognizer.ERROR_NO_MATCH && error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
            when (error) {
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
                SpeechRecognizer.ERROR_CLIENT -> {
                    if (busyRetryCount < 2) {
                        busyRetryCount++
                        needsRecreateNext = true
                        callback.onError(error, "Resetting mic...", recovering = true)
                        postDelayedScoped(220L * busyRetryCount, gen) {
                            startListeningInternal(gen)
                        }
                        return
                    }
                    releaseAudioFocusAndBluetooth()
                    callback.onError(error, "Mic busy.", recovering = false)
                }
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                    if (noMatchRetryCount < maxNoMatchRetries) {
                        noMatchRetryCount++
                        callback.onError(error, "Listening...", recovering = true)
                        postDelayedScoped(180L, gen) {
                            startListeningInternal(gen)
                        }
                        return
                    }
                    releaseAudioFocusAndBluetooth()
                    callback.onError(error, "Didn't catch that.", recovering = false)
                }
                else -> {
                    releaseAudioFocusAndBluetooth()
                    callback.onError(error, friendlyErrorMessage(error), recovering = false)
                }
            }
        }

        override fun onResults(results: Bundle?) {
            isListening = false
            completedSessionsSinceRecreate++
            releaseAudioFocusAndBluetooth()
            if (pausedForTts || isDestroyed) return
            val all = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.distinct()
                ?.take(5)
                .orEmpty()
            val primary = all.firstOrNull().orEmpty()
            if (primary.isEmpty()) {
                callback.onError(SpeechRecognizer.ERROR_NO_MATCH, "Didn't catch that.", recovering = false)
                return
            }
            callback.onFinalResult(primary, all)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            if (pausedForTts || isDestroyed) return
            val partial = partialResults
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                ?.trim()
                .orEmpty()
            if (partial.isNotEmpty()) {
                callback.onPartialResult(partial)
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    private fun friendlyErrorMessage(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_AUDIO -> "Audio error."
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Mic permission required."
        SpeechRecognizer.ERROR_NETWORK,
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Speech network error."
        SpeechRecognizer.ERROR_SERVER -> "Speech server error."
        SpeechRecognizer.ERROR_CLIENT -> "Mic reset."
        else -> "Speech error ($error)."
    }
}
