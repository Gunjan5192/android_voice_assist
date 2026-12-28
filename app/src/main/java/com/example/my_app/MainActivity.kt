package com.example.my_app

import android.Manifest
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.card.MaterialCardView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    // Use "http://10.0.2.2:8000" if testing on the Android Emulator.
    // Use "http://127.0.0.1:8000" if testing on a USB phone with `adb reverse tcp:8000 tcp:8000`.
    private val backendBaseUrl = "http://127.0.0.1:8000"
    private val commandUrl get() = "$backendBaseUrl/command"
    private val confirmUrl get() = "$backendBaseUrl/confirm"

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingStore = PendingActionStore()
    private val sessionId = UUID.randomUUID().toString()
    private var slotDraft: SlotDraft? = null
    private var openFollowUpAfterUtteranceId: String? = null
    private var isListening = false
    private var ttsReady = false

    private lateinit var speechRecognizer: SpeechRecognizer
    private lateinit var tts: TextToSpeech
    private lateinit var executor: ActionExecutor
    private lateinit var auditLogger: AuditLogger

    private lateinit var tvState: TextView
    private lateinit var tvTranscript: TextView
    private lateinit var tvStatus: TextView
    private lateinit var cardConfirm: MaterialCardView
    private lateinit var tvConfirmSummary: TextView
    private lateinit var tvConfirmTimer: TextView
    private lateinit var tvAccessibilityStatus: TextView
    private lateinit var tvAuditLog: TextView

    private val countdownRunnable = object : Runnable {
        override fun run() {
            val active = pendingStore.peekActive()
            if (active == null) {
                if (cardConfirm.visibility == View.VISIBLE) {
                    hideConfirmationCard()
                    setState("Idle")
                    statusText("Confirmation expired. Please say the command again.")
                    auditLogger.log(null, "unknown", RiskLevel.CONFIRM_REQUIRED, "expired")
                    refreshAuditLog()
                }
                return
            }
            val secs = pendingStore.remainingSeconds()
            tvConfirmTimer.text = "Expires in ${secs}s"
            mainHandler.postDelayed(this, 1000L)
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results[Manifest.permission.RECORD_AUDIO] == true) {
            startListening()
        } else {
            setState("Idle")
            statusText("Microphone permission is required to speak commands.")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvState = findViewById(R.id.tvState)
        tvTranscript = findViewById(R.id.tvTranscript)
        tvStatus = findViewById(R.id.tvStatus)
        cardConfirm = findViewById(R.id.cardConfirm)
        tvConfirmSummary = findViewById(R.id.tvConfirmSummary)
        tvConfirmTimer = findViewById(R.id.tvConfirmTimer)
        tvAccessibilityStatus = findViewById(R.id.tvAccessibilityStatus)
        tvAuditLog = findViewById(R.id.tvAuditLog)

        executor = ActionExecutor(this)
        auditLogger = AuditLogger(this)
        setupTts()
        setupSpeechRecognizer()

        findViewById<Button>(R.id.btnSpeak).setOnClickListener {
            permissionLauncher.launch(
                arrayOf(
                    Manifest.permission.RECORD_AUDIO,
                    Manifest.permission.CALL_PHONE,
                    Manifest.permission.READ_CONTACTS
                )
            )
        }

        findViewById<Button>(R.id.btnStop).setOnClickListener {
            triggerKillSwitch("Stopped and cancelled.")
        }

        findViewById<Button>(R.id.btnConfirmSend).setOnClickListener {
            val pending = pendingStore.peekActive() ?: return@setOnClickListener
            approvePendingAction(pending.actionId)
        }

        findViewById<Button>(R.id.btnConfirmCancel).setOnClickListener {
            val pending = pendingStore.peekActive()
            cancelPendingAction(pending?.actionId, "Okay, cancelled.")
        }

        findViewById<Button>(R.id.btnEnableAccessibility).setOnClickListener {
            runCatching {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }

        refreshAccessibilityStatus()
        refreshAuditLog()
    }

    override fun onResume() {
        super.onResume()
        refreshAccessibilityStatus()
        refreshAuditLog()
    }

    private fun setupTts() {
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts.language = Locale.US
                ttsReady = true
            }
        }
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onError(utteranceId: String?) {
                if (utteranceId == openFollowUpAfterUtteranceId) {
                    openFollowUpAfterUtteranceId = null
                }
            }

            override fun onDone(utteranceId: String?) {
                if (utteranceId != null && utteranceId == openFollowUpAfterUtteranceId) {
                    openFollowUpAfterUtteranceId = null
                    mainHandler.post {
                        if (!isFinishing && !isDestroyed) {
                            setState("Follow-up")
                            startListening()
                        }
                    }
                }
            }
        })
    }

    private fun setupSpeechRecognizer() {
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this)
        speechRecognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                isListening = true
                setState(if (pendingStore.peekActive() != null || slotDraft != null) "Follow-up" else "Listening")
                statusText("Listening...")
            }

            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}

            override fun onEndOfSpeech() {
                isListening = false
                setState("Thinking")
                statusText("Thinking...")
            }

            override fun onError(error: Int) {
                isListening = false
                // Don't clobber an active confirmation prompt on silence timeout
                if (pendingStore.peekActive() != null) {
                    setState("Awaiting Confirmation")
                    statusText("Tap Confirm or Cancel, or tap Speak to answer.")
                    return
                }
                setState("Idle")
                val msg = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Didn't catch that. Tap Speak to try again."
                    else -> "Speech error ($error). Tap Speak to try again."
                }
                statusText(msg)
            }

            override fun onResults(results: Bundle?) {
                isListening = false
                val spoken = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                if (spoken.isNullOrEmpty()) {
                    setState("Idle")
                    statusText("Didn't catch that.")
                    return
                }
                tvTranscript.text = "You: \"$spoken\""
                tvTranscript.visibility = View.VISIBLE
                handleUserUtterance(spoken)
            }

            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
    }

    private fun startListening() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            setState("Idle")
            statusText("Speech recognition is unavailable on this device.")
            return
        }
        runCatching { speechRecognizer.cancel() }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault())
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
        }
        speechRecognizer.startListening(intent)
    }

    private fun handleUserUtterance(text: String) {
        // 1. Immediate voice kill switch / cancel at any step
        if (SafetyGuard.isCancelPhrase(text)) {
            val active = pendingStore.peekActive()
            cancelPendingAction(active?.actionId, "Okay, cancelled.")
            return
        }

        // 2. Client-side sensitive / blocked guardrail
        if (SafetyGuard.isBlockedText(text)) {
            pendingStore.clear()
            slotDraft = null
            hideConfirmationCard()
            val reply = "I can't automate payments, security settings, passwords, uninstalls, or deletions for your safety."
            auditLogger.log(null, "blocked", RiskLevel.BLOCKED, "blocked_client", text)
            refreshAuditLog()
            setState("Blocked")
            statusText(reply)
            speak(reply, followUp = false)
            return
        }

        // 3. Pending confirmation voice handling (Yes / Send / Change it to...)
        val pending = pendingStore.peekActive()
        if (pending != null) {
            if (SafetyGuard.isConfirmPhrase(text)) {
                approvePendingAction(pending.actionId)
                return
            }
            if (SafetyGuard.isEditPhrase(text)) {
                // Convert pending action back into a slot draft so the LLM merges the correction
                slotDraft = SlotDraft(pending.intent, pending.paramsJson, emptyList())
                pendingStore.clear()
                hideConfirmationCard()
                sendToBackend(text, pendingActionId = null, draft = slotDraft)
                return
            }
        }

        // 4. Send command (plus any incomplete slot draft) to FastAPI /command
        sendToBackend(text, pendingActionId = pending?.actionId, draft = slotDraft)
    }

    private fun sendToBackend(text: String, pendingActionId: String?, draft: SlotDraft?) {
        setState("Thinking")
        statusText("Thinking...")

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val payload = JSONObject().put("text", text).put("session_id", sessionId)
                if (!pendingActionId.isNullOrBlank()) {
                    payload.put("pending_action_id", pendingActionId)
                }
                if (draft != null) {
                    payload.put(
                        "pending_draft",
                        JSONObject()
                            .put("intent", draft.intent)
                            .put("params", JSONObject(draft.paramsJson))
                            .put("missing_slots", JSONArray(draft.missingSlots))
                    )
                }

                val req = Request.Builder()
                    .url(commandUrl)
                    .post(payload.toString().toRequestBody("application/json".toMediaType()))
                    .build()

                val body = httpClient.newCall(req).execute().use { res ->
                    val textBody = res.body?.string() ?: ""
                    if (!res.isSuccessful) throw Exception("HTTP ${res.code}: $textBody")
                    textBody
                }

                val parsed = parseAssistantResponse(body)
                withContext(Dispatchers.Main) {
                    handleBackendResponse(parsed)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    setState("Idle")
                    statusText("Network error: ${e.message}")
                }
            }
        }
    }

    private fun parseAssistantResponse(rawJson: String): AssistantResponse {
        val obj = JSONObject(rawJson)
        val intent = obj.optString("intent", "none")
        val params = obj.optJSONObject("params") ?: JSONObject()
        val serverRisk = RiskLevel.fromString(obj.optString("risk_level", "SAFE"))
        val enforcedRisk = SafetyGuard.enforceRiskFloor(intent, serverRisk)
        val missingArr = obj.optJSONArray("missing_slots") ?: JSONArray()
        val missing = buildList {
            for (i in 0 until missingArr.length()) {
                val slot = missingArr.optString(i).trim()
                if (slot.isNotEmpty()) add(slot)
            }
        }
        val actionId = if (obj.isNull("action_id")) null else obj.optString("action_id").ifBlank { null }
        val requiresConfirm = obj.optBoolean("requires_confirmation", false) ||
            (enforcedRisk == RiskLevel.CONFIRM_REQUIRED && missing.isEmpty())
        val reply = obj.optString("tts_reply").ifBlank { obj.optString("speech", "Okay.") }

        return AssistantResponse(
            actionId = actionId,
            intent = intent,
            params = params,
            riskLevel = enforcedRisk,
            requiresConfirmation = requiresConfirm,
            missingSlots = missing,
            ttsReply = reply
        )
    }

    private fun handleBackendResponse(res: AssistantResponse) {
        // BLOCKED: never execute
        if (res.riskLevel == RiskLevel.BLOCKED || res.intent == "blocked") {
            pendingStore.clear()
            slotDraft = null
            hideConfirmationCard()
            auditLogger.log(res.actionId, res.intent, RiskLevel.BLOCKED, "blocked", res.ttsReply)
            refreshAuditLog()
            setState("Blocked")
            statusText(res.ttsReply)
            speak(res.ttsReply, followUp = false)
            return
        }

        // Multi-turn slot filling: hold draft and reopen mic automatically
        if (res.missingSlots.isNotEmpty()) {
            pendingStore.clear()
            hideConfirmationCard()
            slotDraft = SlotDraft(res.intent, res.params.toString(), res.missingSlots)
            auditLogger.log(null, res.intent, res.riskLevel, "needs_slot", res.missingSlots.joinToString(","))
            refreshAuditLog()
            setState("Follow-up")
            statusText(res.ttsReply)
            speak(res.ttsReply, followUp = true)
            return
        }

        // Draft complete
        slotDraft = null

        // CONFIRM_REQUIRED: stage single-use token (20s TTL), show card, read back & reopen mic
        if (res.requiresConfirmation || res.riskLevel == RiskLevel.CONFIRM_REQUIRED) {
            val staged = pendingStore.stage(
                actionId = res.actionId,
                intent = res.intent,
                paramsJson = res.params.toString(),
                riskLevel = RiskLevel.CONFIRM_REQUIRED,
                summary = res.ttsReply
            )
            auditLogger.log(staged.actionId, staged.intent, staged.riskLevel, "pending_confirmation")
            refreshAuditLog()
            showConfirmationCard(staged)
            setState("Awaiting Confirmation")
            statusText(res.ttsReply)
            speak(res.ttsReply, followUp = true)
            return
        }

        // SAFE: execute immediately
        pendingStore.clear()
        hideConfirmationCard()
        val result = executor.execute(res.intent, res.params, confirmed = false)
        val finalReply = if (result.success) (result.message ?: res.ttsReply) else (result.message ?: "Couldn't do that.")
        auditLogger.log(
            null,
            res.intent,
            RiskLevel.SAFE,
            if (result.success) "executed_safe" else "failed",
            finalReply
        )
        refreshAuditLog()
        setState("Idle")
        statusText(finalReply)
        speak(finalReply, followUp = false)
    }

    private fun approvePendingAction(actionId: String) {
        val consumed = pendingStore.consumeIfValid(actionId)
        hideConfirmationCard()
        if (consumed == null) {
            setState("Idle")
            val msg = "That confirmation expired. Please say the command again."
            statusText(msg)
            speak(msg, followUp = false)
            auditLogger.log(actionId, "unknown", RiskLevel.CONFIRM_REQUIRED, "expired_or_reused")
            refreshAuditLog()
            return
        }

        // Notify backend /confirm asynchronously to consume the server-side token & audit it
        notifyBackendConfirm(consumed.actionId, "approve")

        val params = JSONObject(consumed.paramsJson)
        val result = executor.execute(
            intentName = consumed.intent,
            params = params,
            confirmed = true,
            actionId = consumed.actionId
        )
        val reply = result.message ?: if (result.success) "Done." else "Couldn't complete that action."
        auditLogger.log(
            consumed.actionId,
            consumed.intent,
            consumed.riskLevel,
            if (result.success) "executed_confirmed" else "failed",
            reply
        )
        refreshAuditLog()
        setState("Idle")
        statusText(reply)
        speak(reply, followUp = false)
    }

    private fun cancelPendingAction(actionId: String?, reply: String) {
        val cleared = pendingStore.clear()
        slotDraft = null
        hideConfirmationCard()
        AssistantAccessibilityService.disarmAll()
        val targetId = actionId ?: cleared?.actionId
        if (!targetId.isNullOrBlank()) {
            notifyBackendConfirm(targetId, "cancel")
        }
        auditLogger.log(targetId, cleared?.intent ?: "none", RiskLevel.SAFE, "cancelled")
        refreshAuditLog()
        setState("Cancelled")
        statusText(reply)
        speak(reply, followUp = false)
    }

    private fun triggerKillSwitch(message: String) {
        openFollowUpAfterUtteranceId = null
        runCatching { speechRecognizer.cancel() }
        if (ttsReady) runCatching { tts.stop() }
        isListening = false
        cancelPendingAction(pendingStore.peekActive()?.actionId, message)
    }

    private fun notifyBackendConfirm(actionId: String, decision: String) {
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching {
                val payload = JSONObject()
                    .put("action_id", actionId)
                    .put("decision", decision)
                    .toString()
                val req = Request.Builder()
                    .url(confirmUrl)
                    .post(payload.toRequestBody("application/json".toMediaType()))
                    .build()
                httpClient.newCall(req).execute().close()
            }
        }
    }

    private fun showConfirmationCard(action: PendingAction) {
        tvConfirmSummary.text = action.summary
        tvConfirmTimer.text = "Expires in ${pendingStore.remainingSeconds()}s"
        cardConfirm.visibility = View.VISIBLE
        mainHandler.removeCallbacks(countdownRunnable)
        mainHandler.post(countdownRunnable)
    }

    private fun hideConfirmationCard() {
        mainHandler.removeCallbacks(countdownRunnable)
        cardConfirm.visibility = View.GONE
    }

    private fun speak(text: String, followUp: Boolean) {
        if (!ttsReady) {
            if (followUp) mainHandler.postDelayed({ startListening() }, 400L)
            return
        }
        val utteranceId = UUID.randomUUID().toString()
        openFollowUpAfterUtteranceId = if (followUp) utteranceId else null
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
    }

    private fun setState(label: String) {
        tvState.text = label
    }

    private fun statusText(text: String) {
        tvStatus.text = text
    }

    private fun refreshAccessibilityStatus() {
        val enabled = AssistantAccessibilityService.isEnabled(this)
        tvAccessibilityStatus.text = if (enabled) {
            "WhatsApp Auto-Send Accessibility: Enabled (scoped to com.whatsapp)"
        } else {
            "WhatsApp Auto-Send Accessibility: Off (drafts only until enabled)"
        }
    }

    private fun refreshAuditLog() {
        val entries = auditLogger.readRecent(6)
        if (entries.isEmpty()) {
            tvAuditLog.text = "No actions logged yet."
            return
        }
        tvAuditLog.text = entries.joinToString("\n") { entry ->
            val shortTime = entry.timestamp.substringAfter("T").removeSuffix("Z")
            "[$shortTime] ${entry.intent} | ${entry.riskLevel} | ${entry.status}"
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(countdownRunnable)
        openFollowUpAfterUtteranceId = null
        AssistantAccessibilityService.disarmAll()
        runCatching { speechRecognizer.destroy() }
        runCatching { tts.shutdown() }
        super.onDestroy()
    }
}
