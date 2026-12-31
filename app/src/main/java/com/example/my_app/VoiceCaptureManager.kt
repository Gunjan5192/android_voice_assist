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
import android.util.Log
import java.util.concurrent.atomic.AtomicInteger

/**
 * Clean, snappy single-shot SpeechRecognizer wrapper (restored to pre-stitching behavior for max accuracy):
 * - Strictly enforces Looper.getMainLooper() for create, startListening, cancel, and destroy.
 * - Uses en-IN cloud recognition (`EXTRA_PREFER_OFFLINE = false`) + top 5 hypotheses.
 * - Logs every RecognitionListener callback + human-readable error code name to Logcat ("VoiceCapture").
 * - Recreates SpeechRecognizer on ERROR_CLIENT, ERROR_RECOGNIZER_BUSY, or every 3 completed sessions.
 * - Requests AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE on start and abandons it in onResults / onError.
 * - Enforces >=250ms quiet gap after TTS stops before opening the mic.
 * - Debounces duplicate onResults per session so one utterance never fires twice.
 */
class VoiceCaptureManager(
    context: Context,
    private val completeSilenceMs: Long = DEFAULT_COMPLETE_SILENCE_MS,
    private val possiblyCompleteSilenceMs: Long = DEFAULT_POSSIBLY_COMPLETE_SILENCE_MS,
    private val minimumLengthMs: Long = DEFAULT_MINIMUM_LENGTH_MS,
    private val callback: Callback
) {

    interface Callback {
        fun onReadyForSpeech()
        fun onPartialResult(partialText: String)
        fun onEndOfSpeech()
        fun onFinalResult(text: String, hypotheses: List<String> = listOf(text))
        fun onError(errorCode: Int, message: String, recovering: Boolean)
        fun onRmsChanged(rmsdB: Float) {}
        fun onBackgroundMicBlocked(errorCode: Int) {}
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
    private val lastDispatchedGen = AtomicInteger(-1)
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

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { change ->
        Log.d(TAG, "onAudioFocusChange=$change")
        if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            if (isListening) cancel()
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block()
        else mainHandler.post(block)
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

    private fun ensureRecognizerOnMain(): SpeechRecognizer {
        check(Looper.myLooper() == Looper.getMainLooper()) { "SpeechRecognizer must run on main thread" }
        if (needsRecreateNext || completedSessionsSinceRecreate >= 3) {
            Log.d(TAG, "Recreating SpeechRecognizer (needsRecreate=$needsRecreateNext, count=$completedSessionsSinceRecreate)")
            destroyRecognizerOnlyOnMain()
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

    private fun destroyRecognizerOnlyOnMain() {
        val old = speechRecognizer
        speechRecognizer = null
        if (old != null) {
            runCatching { old.cancel() }
            runCatching { old.destroy() }
        }
    }

    fun startListening(autoRetryNoMatchCount: Int = 0, delayMs: Long = 0L) {
        if (isDestroyed) return
        val gen = sessionGen.incrementAndGet()
        clearPendingRunnable()
        val launchBlock = {
            if (!isDestroyed && sessionGen.get() == gen) {
                if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
                    Log.e(TAG, "SpeechRecognizer.isRecognitionAvailable == false")
                    callback.onError(SpeechRecognizer.ERROR_CLIENT, "Speech unavailable.", recovering = false)
                } else {
                    pausedForTts = false
                    maxNoMatchRetries = autoRetryNoMatchCount
                    noMatchRetryCount = 0
                    busyRetryCount = 0
                    startListeningInternalOnMain(gen)
                }
            }
        }
        if (delayMs > 0L) {
            postDelayedScoped(delayMs, gen, launchBlock)
        } else {
            runOnMain(launchBlock)
        }
    }

    private fun startListeningInternalOnMain(gen: Int) {
        if (isDestroyed || pausedForTts || sessionGen.get() != gen) return
        acquireAudioFocusAndBluetooth()
        val recognizer = ensureRecognizerOnMain()
        runCatching { recognizer.cancel() }

        val lang = "en-IN"
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, lang)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, completeSilenceMs)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, possiblyCompleteSilenceMs)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, minimumLengthMs)
        }

        Log.d(TAG, "startListening(gen=$gen, lang=$lang, completeMs=$completeSilenceMs)")
        try {
            recognizer.startListening(intent)
        } catch (e: Exception) {
            Log.w(TAG, "startListening threw ${e.javaClass.simpleName}: ${e.message}; recreating")
            needsRecreateNext = true
            runCatching { ensureRecognizerOnMain().startListening(intent) }.onFailure { err ->
                Log.e(TAG, "Retry startListening failed: ${err.message}")
                releaseAudioFocusAndBluetooth()
                isListening = false
                needsRecreateNext = true
                callback.onError(SpeechRecognizer.ERROR_CLIENT, "Could not start mic.", recovering = false)
                callback.onBackgroundMicBlocked(SpeechRecognizer.ERROR_CLIENT)
            }
        }
    }

    fun pauseForTts() {
        pausedForTts = true
        sessionGen.incrementAndGet()
        clearPendingRunnable()
        runOnMain {
            isListening = false
            runCatching { speechRecognizer?.cancel() }
            releaseAudioFocusAndBluetooth()
        }
    }

    /** Always waits 250ms after TTS finishes/stops so the mic never captures speaker echo. */
    fun resumeAfterTts(shouldListenNow: Boolean) {
        pausedForTts = false
        if (shouldListenNow && !isDestroyed) {
            startListening(autoRetryNoMatchCount = 1, delayMs = TTS_MIC_GAP_MS)
        }
    }

    fun cancel() {
        sessionGen.incrementAndGet()
        clearPendingRunnable()
        runOnMain {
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
        runOnMain {
            destroyRecognizerOnlyOnMain()
            isListening = false
            releaseAudioFocusAndBluetooth()
        }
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
            Log.d(TAG, "requestAudioFocus granted=$hasAudioFocus")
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
            Log.d(TAG, "abandonAudioFocus")
        }
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            Log.d(TAG, "onReadyForSpeech")
            if (pausedForTts || isDestroyed) {
                cancel()
                return
            }
            isListening = true
            busyRetryCount = 0
            callback.onReadyForSpeech()
        }

        override fun onBeginningOfSpeech() {
            Log.d(TAG, "onBeginningOfSpeech")
        }

        override fun onRmsChanged(rmsdB: Float) {
            if (!pausedForTts && isListening) callback.onRmsChanged(rmsdB)
        }

        override fun onBufferReceived(buffer: ByteArray?) {}

        override fun onEndOfSpeech() {
            Log.d(TAG, "onEndOfSpeech")
            isListening = false
            if (!pausedForTts && !isDestroyed) callback.onEndOfSpeech()
        }

        override fun onError(error: Int) {
            val errorName = errorCodeName(error)
            Log.w(TAG, "onError: $errorName ($error) pausedForTts=$pausedForTts destroyed=$isDestroyed")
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
                    if (busyRetryCount < 1) {
                        busyRetryCount++
                        needsRecreateNext = true
                        callback.onError(error, "Resetting mic...", recovering = true)
                        postDelayedScoped(250L, gen) { startListeningInternalOnMain(gen) }
                        return
                    }
                    releaseAudioFocusAndBluetooth()
                    callback.onError(error, "Mic busy ($errorName).", recovering = false)
                    callback.onBackgroundMicBlocked(error)
                }
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS,
                SpeechRecognizer.ERROR_AUDIO -> {
                    releaseAudioFocusAndBluetooth()
                    callback.onError(error, friendlyErrorMessage(error), recovering = false)
                    callback.onBackgroundMicBlocked(error)
                }
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                    if (noMatchRetryCount < maxNoMatchRetries) {
                        noMatchRetryCount++
                        callback.onError(error, "Listening...", recovering = true)
                        postDelayedScoped(180L, gen) { startListeningInternalOnMain(gen) }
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
            val all = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.distinct()
                ?.take(5)
                .orEmpty()
            Log.d(TAG, "onResults: $all")
            if (pausedForTts || isDestroyed) return
            val currentGen = sessionGen.get()
            if (lastDispatchedGen.getAndSet(currentGen) == currentGen) {
                Log.w(TAG, "Ignoring duplicate onResults for gen=$currentGen")
                return
            }
            val primary = all.firstOrNull().orEmpty()
            if (primary.isEmpty()) {
                callback.onError(SpeechRecognizer.ERROR_NO_MATCH, "Didn't catch that.", recovering = false)
                return
            }
            callback.onFinalResult(primary, all)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val partial = partialResults
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                ?.trim()
                .orEmpty()
            if (partial.isNotEmpty()) {
                Log.d(TAG, "onPartialResults: $partial")
                if (!pausedForTts && !isDestroyed) callback.onPartialResult(partial)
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
        else -> "Speech error (${errorCodeName(error)})."
    }

    companion object {
        const val TAG = "VoiceCapture"
        const val TTS_MIC_GAP_MS = 250L
        const val DEFAULT_COMPLETE_SILENCE_MS = 1200L
        const val DEFAULT_POSSIBLY_COMPLETE_SILENCE_MS = 900L
        const val DEFAULT_MINIMUM_LENGTH_MS = 600L

        fun errorCodeName(error: Int): String = when (error) {
            SpeechRecognizer.ERROR_AUDIO -> "ERROR_AUDIO"
            SpeechRecognizer.ERROR_CLIENT -> "ERROR_CLIENT"
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "ERROR_INSUFFICIENT_PERMISSIONS"
            SpeechRecognizer.ERROR_NETWORK -> "ERROR_NETWORK"
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "ERROR_NETWORK_TIMEOUT"
            SpeechRecognizer.ERROR_NO_MATCH -> "ERROR_NO_MATCH"
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "ERROR_RECOGNIZER_BUSY"
            SpeechRecognizer.ERROR_SERVER -> "ERROR_SERVER"
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "ERROR_SPEECH_TIMEOUT"
            else -> "ERROR_UNKNOWN_$error"
        }
    }
}
