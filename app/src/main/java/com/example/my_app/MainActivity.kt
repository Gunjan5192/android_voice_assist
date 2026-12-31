package com.example.my_app

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.card.MaterialCardView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

class MainActivity : AppCompatActivity() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingStore = PendingActionStore()
    private val sessionMemory = SessionMemoryTracker()

    private var slotDraft: SlotDraft? = null
    private var pendingDisambiguation: PendingDisambiguation? = null
    private var openFollowUpAfterUtteranceId: String? = null
    private var ttsReady = false
    private var lastHypotheses: List<String> = emptyList()

    private lateinit var voiceManager: VoiceCaptureManager
    private lateinit var tts: TextToSpeech
    private lateinit var executor: ActionExecutor
    private lateinit var auditLogger: AuditLogger

    private lateinit var cardOfflineBanner: MaterialCardView
    private lateinit var tvState: TextView
    private lateinit var tvLatency: TextView
    private lateinit var tvTranscript: TextView
    private lateinit var tvStatus: TextView
    private lateinit var cardConfirm: MaterialCardView
    private lateinit var tvConfirmRecipient: TextView
    private lateinit var tvConfirmNumber: TextView
    private lateinit var tvConfirmMessage: TextView
    private lateinit var tvConfirmSummary: TextView
    private lateinit var tvConfirmTimer: TextView
    private lateinit var cardDisambiguation: MaterialCardView
    private lateinit var layoutDisambiguationChoices: LinearLayout
    private lateinit var btnToggleBubble: Button
    private lateinit var tvAccessibilityStatus: TextView
    private lateinit var tvBackendSummary: TextView
    private lateinit var tvAuditLog: TextView

    private data class PendingDisambiguation(
        val intent: String,
        val baseParamsJson: String,
        val candidates: List<ContactCandidate>
    )

    private val countdownRunnable = object : Runnable {
        override fun run() {
            val active = pendingStore.peekActive()
            if (active == null) {
                if (cardConfirm.visibility == View.VISIBLE) {
                    hideConfirmationCard()
                    setState(BubbleState.IDLE, "Idle")
                    statusText("Confirmation expired.")
                    auditLogger.log(null, "unknown", RiskLevel.CONFIRM_REQUIRED, "expired")
                    refreshAuditLog()
                }
                return
            }
            val secs = pendingStore.remainingSeconds()
            tvConfirmTimer.text = "Expires in ${secs}s • Say 'yes', 'change it to ...', or 'cancel'"
            mainHandler.postDelayed(this, 1000L)
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results[Manifest.permission.RECORD_AUDIO] == true) {
            startListening()
        } else {
            if (PermissionManager.isPermanentlyDenied(this, Manifest.permission.RECORD_AUDIO)) {
                Toast.makeText(this, "Microphone denied permanently. Opening App Info.", Toast.LENGTH_LONG).show()
                runCatching { startActivity(PermissionManager.buildAppDetailsIntent(this)) }
            }
            setState(BubbleState.IDLE, "Idle")
            statusText("Microphone permission required.")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        cardOfflineBanner = findViewById(R.id.cardOfflineBanner)
        tvState = findViewById(R.id.tvState)
        tvLatency = findViewById(R.id.tvLatency)
        tvTranscript = findViewById(R.id.tvTranscript)
        tvStatus = findViewById(R.id.tvStatus)
        cardConfirm = findViewById(R.id.cardConfirm)
        tvConfirmRecipient = findViewById(R.id.tvConfirmRecipient)
        tvConfirmNumber = findViewById(R.id.tvConfirmNumber)
        tvConfirmMessage = findViewById(R.id.tvConfirmMessage)
        tvConfirmSummary = findViewById(R.id.tvConfirmSummary)
        tvConfirmTimer = findViewById(R.id.tvConfirmTimer)
        cardDisambiguation = findViewById(R.id.cardDisambiguation)
        layoutDisambiguationChoices = findViewById(R.id.layoutDisambiguationChoices)
        btnToggleBubble = findViewById(R.id.btnToggleBubble)
        tvAccessibilityStatus = findViewById(R.id.tvAccessibilityStatus)
        tvBackendSummary = findViewById(R.id.tvBackendSummary)
        tvAuditLog = findViewById(R.id.tvAuditLog)

        executor = ActionExecutor(this)
        auditLogger = AuditLogger(this)
        setupTts()
        setupVoiceManager()

        findViewById<Button>(R.id.btnSpeak).setOnClickListener {
            val perms = buildList {
                add(Manifest.permission.RECORD_AUDIO)
                add(Manifest.permission.CALL_PHONE)
                add(Manifest.permission.READ_CONTACTS)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    add(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
            perms.forEach { PermissionManager.markRequested(this, it) }
            permissionLauncher.launch(perms.toTypedArray())
        }

        findViewById<Button>(R.id.btnStop).setOnClickListener { triggerKillSwitch() }
        findViewById<Button>(R.id.btnConfirmSend).setOnClickListener {
            pendingStore.peekActive()?.let { approvePendingAction(it.actionId) }
        }
        findViewById<Button>(R.id.btnConfirmCancel).setOnClickListener {
            cancelPendingAction(pendingStore.peekActive()?.actionId)
        }
        btnToggleBubble.setOnClickListener { toggleFloatingBubble() }
        findViewById<Button>(R.id.btnOpenReadiness).setOnClickListener {
            startActivity(Intent(this, ReadinessActivity::class.java))
        }
        findViewById<Button>(R.id.btnClearAudit).setOnClickListener {
            auditLogger.clear()
            refreshAuditLog()
        }

        observeRuntimeBus()
    }

    override fun onResume() {
        super.onResume()
        refreshSystemSummary()
        refreshAuditLog()
        btnToggleBubble.text = if (AssistantRuntimeBus.bubbleRunning.value) "Stop Bubble" else "Start Bubble"
        pingBackendQuietly()
    }

    private fun observeRuntimeBus() {
        lifecycleScope.launch {
            AssistantRuntimeBus.bubbleRunning.collect { running ->
                btnToggleBubble.text = if (running) "Stop Bubble" else "Start Bubble"
            }
        }
        lifecycleScope.launch {
            AssistantRuntimeBus.backendOffline.collect { offline ->
                cardOfflineBanner.visibility = if (offline) View.VISIBLE else View.GONE
            }
        }
    }

    private fun toggleFloatingBubble() {
        if (AssistantRuntimeBus.bubbleRunning.value) {
            AssistantConfig.setBubbleDesired(this, false)
            FloatingBubbleService.stop(this)
            return
        }
        if (!PermissionManager.hasRecordAudio(this)) {
            startActivity(Intent(this, ReadinessActivity::class.java))
            return
        }
        if (!PermissionManager.hasOverlay(this)) {
            runCatching { startActivity(PermissionManager.buildOverlayIntent(this)) }
            return
        }
        FloatingBubbleService.start(this)
        btnToggleBubble.text = "Stop Bubble"
    }

    private fun setupTts() {
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts.language = Locale.forLanguageTag("en-IN")
                ttsReady = true
            }
        }
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onError(utteranceId: String?) {
                val followUp = utteranceId != null && utteranceId == openFollowUpAfterUtteranceId
                if (followUp) openFollowUpAfterUtteranceId = null
                voiceManager.resumeAfterTts(shouldListenNow = false)
            }

            override fun onDone(utteranceId: String?) {
                val followUp = utteranceId != null && utteranceId == openFollowUpAfterUtteranceId
                if (followUp) openFollowUpAfterUtteranceId = null
                mainHandler.post {
                    if (!isFinishing && !isDestroyed) {
                        if (followUp) setState(BubbleState.AWAITING_CONFIRMATION, "Follow-up")
                        voiceManager.resumeAfterTts(shouldListenNow = followUp)
                    }
                }
            }
        })
    }

    private fun setupVoiceManager() {
        voiceManager = VoiceCaptureManager(
            context = this,
            callback = object : VoiceCaptureManager.Callback {
                override fun onReadyForSpeech() {
                    val isFollowUp = pendingStore.peekActive() != null || slotDraft != null || pendingDisambiguation != null
                    setState(
                        if (isFollowUp) BubbleState.AWAITING_CONFIRMATION else BubbleState.LISTENING,
                        if (isFollowUp) "Follow-up" else "Listening"
                    )
                    statusText("Listening...")
                }

                override fun onPartialResult(partialText: String) {
                    tvTranscript.text = "Hearing: \"$partialText\""
                    tvTranscript.visibility = View.VISIBLE
                }

                override fun onEndOfSpeech() {
                    setState(BubbleState.THINKING, "Thinking")
                }

                override fun onFinalResult(text: String, hypotheses: List<String>) {
                    lastHypotheses = hypotheses
                    tvTranscript.text = "You: \"$text\""
                    tvTranscript.visibility = View.VISIBLE
                    handleUserUtterance(text, hypotheses)
                }

                override fun onError(errorCode: Int, message: String, recovering: Boolean) {
                    if (recovering) {
                        statusText(message)
                        return
                    }
                    setState(if (pendingStore.peekActive() != null) BubbleState.AWAITING_CONFIRMATION else BubbleState.IDLE, if (pendingStore.peekActive() != null) "Confirm" else "Idle")
                    statusText(message)
                }
            }
        )
    }

    private fun startListening() {
        val wasSpeaking = ttsReady && runCatching { tts.isSpeaking }.getOrDefault(false)
        if (ttsReady) runCatching { tts.stop() }
        voiceManager.startListening(
            autoRetryNoMatchCount = 1,
            delayMs = if (wasSpeaking) VoiceCaptureManager.TTS_MIC_GAP_MS else 0L
        )
    }

    private val complexAgentRegex = Regex(
        """\b(book|order|buy|uber|ola|rapido|zepto|jepto|zapto|blinkit|blink\s*it|blanket|grofers|bigbasket|instamart|swiggy|zomato|amazon|flipkart|cart|checkout|add\s+.+\s+to\s+(?:cart|card)|search\s+.+\s+in|and\s+then|then\s+|open\s+.+\s+and)\b""",
        RegexOption.IGNORE_CASE
    )

    private fun handleUserUtterance(text: String, hypotheses: List<String>) {
        val startedMs = System.currentTimeMillis()

        // 0a. Resume or cancel a paused AgentLoopRunner safety confirmation
        if (AgentController.hasPausedAction()) {
            if (SafetyGuard.isCancelPhrase(text)) {
                AgentController.cancel()
                setState(BubbleState.IDLE, "Cancelled")
                statusText("Cancelled")
                speak("Cancelled", followUp = false, silent = false)
                return
            }
            if (SafetyGuard.isConfirmPhrase(text)) {
                setState(BubbleState.THINKING, "Running")
                AgentController.resumeAfterConfirm { loopResult ->
                    mainHandler.post { handleAgentResult(loopResult) }
                }
                return
            }
        }

        // 0a-2. Resume waiting agent loop when user answers ASK_USER (e.g., "cab", "auto", "bike")
        if (AgentController.hasPendingQuestion()) {
            if (SafetyGuard.isCancelPhrase(text)) {
                AgentController.cancel()
                setState(BubbleState.IDLE, "Cancelled")
                statusText("Cancelled")
                speak("Cancelled", followUp = false, silent = false)
                return
            }
            setState(BubbleState.THINKING, "Continuing")
            AgentController.resumeWithUserAnswer(text) { loopResult ->
                mainHandler.post { handleAgentResult(loopResult) }
            }
            return
        }

        // 0b. Always cancel any previous running agent task when a new command arrives
        AgentController.cancel()

        // 0. Stateful ordinal disambiguation ("call 4th", "first one", "first ine", "fourth", "last", or contact name)
        //    Shared via ShortTermMemory so follow-ups work seamlessly across MainActivity & Bubble!
        val sharedDisambig = ShortTermMemory.peekDisambiguation()
        val disambig = pendingDisambiguation ?: sharedDisambig?.let {
            PendingDisambiguation(it.intent, it.baseParamsJson, it.candidates)
        }
        if (disambig != null) {
            if (SafetyGuard.isCancelPhrase(text)) {
                pendingDisambiguation = null
                ShortTermMemory.clearDisambiguation()
                hideDisambiguationCard()
                cancelPendingAction(null)
                return
            }
            val chosen = hypotheses.firstNotNullOfOrNull { h ->
                LocalFastPathRouter.matchDisambiguationChoice(h, disambig.candidates)
            }
            if (chosen != null) {
                pendingDisambiguation = null
                ShortTermMemory.clearDisambiguation()
                hideDisambiguationCard()
                ShortTermMemory.recordTurn(text, "Picked ${chosen.displayName}", disambig.intent, recipient = chosen.displayName)
                proceedWithChosenContact(disambig.intent, JSONObject(disambig.baseParamsJson), chosen, startedMs)
                return
            }
            speak(LocalFastPathRouter.formatDisambiguationPrompt(disambig.candidates), followUp = true, silent = false)
            return
        }

        ShortTermMemory.recordTurn(text)

        // 1. Blocked guardrail
        if (SafetyGuard.isBlockedText(text)) {
            pendingStore.clear()
            slotDraft = null
            hideConfirmationCard()
            auditLogger.log(null, "blocked", RiskLevel.BLOCKED, "blocked_client", text, System.currentTimeMillis() - startedMs)
            refreshAuditLog()
            setState(BubbleState.ERROR, "Blocked")
            statusText("Blocked for safety.")
            speak("Blocked", followUp = false, silent = false)
            return
        }

        // 2. Meta-complaints ("don't repeat the number")
        if (LocalFastPathRouter.isMetaFeedback(text)) {
            setState(BubbleState.IDLE, "Idle")
            statusText("Understood.")
            return
        }

        val pending = pendingStore.peekActive()
        val fastRoute = LocalFastPathRouter.route(
            rawText = text,
            hasPendingConfirmation = pending != null,
            hasActiveDraft = slotDraft != null,
            offlineFallback = false
        )
        if (fastRoute != null) {
            handleLocalRoute(fastRoute, pending, text, hypotheses, startedMs)
            return
        }

        if (complexAgentRegex.containsMatchIn(text)) {
            startClosedLoopAgent(text, hypotheses = hypotheses)
            return
        }

        sendToBackend(text, hypotheses, pending?.actionId, slotDraft, startedMs, stepCount = 0)
    }

    private fun startClosedLoopAgent(goal: String, initialAction: AgentAction? = null, hypotheses: List<String> = emptyList()) {
        if (!AssistantAccessibilityService.isEnabled(this) || !AssistantAccessibilityService.isConnected()) {
            auditLogger.log(null, "AGENT_ABORT", RiskLevel.SAFE, "accessibility_off", goal)
            refreshAuditLog()
            setState(BubbleState.ERROR, "Accessibility OFF")
            statusText("Enable Accessibility Service first (Readiness -> Accessibility).")
            speak("Enable Accessibility Service", followUp = false, silent = false)
            startActivity(Intent(this, ReadinessActivity::class.java))
            return
        }
        val baseUrl = AssistantConfig.getBackendBaseUrl(this)
        val sessionId = AssistantConfig.getSessionId(this)
        val runner = AgentLoopRunner(
            observer = {
                withContext(Dispatchers.Default) {
                    AssistantAccessibilityService.captureAgentScreen(ScreenSnapshotExtractor.MAX_NODES, goal)
                }
            },
            planner = { req ->
                withContext(Dispatchers.IO) { BackendClient.agentStep(baseUrl, req) }
            },
            performer = { action ->
                val t = action.type.uppercase()
                val arg = action.text.orEmpty().trim()
                when (t) {
                    "OPEN_APP" -> {
                        val res = withContext(Dispatchers.IO) {
                            executor.execute("open_app", JSONObject().put("app_name", arg), confirmed = false, hypotheses = hypotheses)
                        }
                        if (res.success) "SUCCESS" else "NODE_NOT_FOUND"
                    }
                    "TOGGLE_FLASHLIGHT" -> {
                        val on = arg.lowercase() !in setOf("off", "false", "0", "disable", "close")
                        if (withContext(Dispatchers.IO) { executor.execute("toggle_flashlight", JSONObject().put("enabled", on), false).success }) "SUCCESS" else "GESTURE_FAILED"
                    }
                    "ADJUST_VOLUME" -> {
                        val lvl = arg.replace("%", "").toIntOrNull()
                        val params = if (lvl != null) JSONObject().put("direction", "set").put("level", lvl.coerceIn(0, 100))
                        else JSONObject().put("direction", arg.ifBlank { "up" })
                        if (withContext(Dispatchers.IO) { executor.execute("adjust_volume", params, false).success }) "SUCCESS" else "GESTURE_FAILED"
                    }
                    "OPEN_SETTINGS" -> {
                        if (withContext(Dispatchers.IO) { executor.execute("open_settings", JSONObject().put("setting", arg.ifBlank { "general" }), false).success }) "SUCCESS" else "NODE_NOT_FOUND"
                    }
                    "PLAY_MEDIA" -> {
                        if (withContext(Dispatchers.IO) { executor.execute("PLAY_MEDIA", JSONObject().put("query", arg).put("platform", "youtube"), false).success }) "SUCCESS" else "NODE_NOT_FOUND"
                    }
                    "MAPS_NAVIGATE" -> {
                        if (withContext(Dispatchers.IO) { executor.execute("maps_navigate", JSONObject().put("destination", arg), false).success }) "SUCCESS" else "NODE_NOT_FOUND"
                    }
                    "WEB_SEARCH" -> {
                        if (withContext(Dispatchers.IO) { executor.execute("web_search", JSONObject().put("query", arg), false).success }) "SUCCESS" else "NODE_NOT_FOUND"
                    }
                    "CALL_CONTACT", "WHATSAPP_AUDIO_CALL", "WHATSAPP_VIDEO_CALL" -> {
                        val mappedIntent = if (t == "CALL_CONTACT") "call_contact" else t
                        val lookup = withContext(Dispatchers.IO) { ContactResolver.resolve(applicationContext, arg, hypotheses) }
                        if (lookup is ContactResolver.Result.Single) {
                            val params = JSONObject()
                                .put("contact_name", lookup.candidate.displayName)
                                .put("phone_number", lookup.candidate.e164Number)
                                .put("phone", lookup.candidate.e164Number)
                            if (withContext(Dispatchers.IO) { executor.execute(mappedIntent, params, true, SafetyGuard.newActionId()).success }) "SUCCESS" else "GESTURE_FAILED"
                        } else "NODE_NOT_FOUND"
                    }
                    else -> withContext(Dispatchers.Default) {
                        AssistantAccessibilityService.performAgentAction(action)
                    }
                }
            },
            onStatusUpdate = { statusLine ->
                mainHandler.post { if (!isFinishing && !isDestroyed) statusText(statusLine) }
            },
            onStepLogged = { step, action, result, verified, note, status ->
                auditLogger.log(
                    null, "AGENT_STEP_$step",
                    if (status == "CONFIRM_REQUIRED") RiskLevel.CONFIRM_REQUIRED else RiskLevel.SAFE,
                    "${action?.type ?: "NONE"}:${result ?: "INIT"}:$status",
                    "verified=$verified | $note"
                )
            },
            ownPackageName = packageName,
            accessibilityReadyCheck = { AssistantAccessibilityService.isConnected() },
            installedAppsProvider = {
                runCatching { AppLauncherResolver.getLaunchableApps(applicationContext).map { it.label }.take(60) }.getOrDefault(emptyList())
            }
        )
        setState(BubbleState.THINKING, "Agent Running")
        statusText("Starting agent...")
        AgentController.start(runner, sessionId, goal, initialAction, hypotheses) { loopResult ->
            mainHandler.post { handleAgentResult(loopResult) }
        }
    }

    private fun handleAgentResult(result: AgentLoopRunner.LoopResult) {
        if (!isFinishing && !isDestroyed) refreshAuditLog()
        when (result) {
            is AgentLoopRunner.LoopResult.Done -> {
                val spoken = result.reply.ifBlank { "Task done" }
                if (!isFinishing && !isDestroyed) { setState(BubbleState.IDLE, "Done"); statusText(spoken) }
                speak(spoken, followUp = false, silent = false)
            }
            is AgentLoopRunner.LoopResult.AskUser -> {
                if (!isFinishing && !isDestroyed) { setState(BubbleState.AWAITING_CONFIRMATION, "Input Needed"); statusText(result.prompt) }
                speak(result.prompt, followUp = true, silent = false)
            }
            is AgentLoopRunner.LoopResult.ConfirmRequired -> {
                if (!isFinishing && !isDestroyed) { setState(BubbleState.AWAITING_CONFIRMATION, "Confirm"); statusText(result.prompt) }
                speak(result.prompt, followUp = true, silent = false)
            }
            is AgentLoopRunner.LoopResult.Stuck -> {
                if (!isFinishing && !isDestroyed) { setState(BubbleState.ERROR, "Stuck"); statusText(result.message) }
                speak(result.message, followUp = false, silent = false)
            }
            is AgentLoopRunner.LoopResult.Failed -> {
                if (!isFinishing && !isDestroyed) { setState(BubbleState.ERROR, "Error"); statusText(result.message) }
                speak(result.message, followUp = false, silent = false)
            }
            is AgentLoopRunner.LoopResult.Cancelled -> {
                if (!isFinishing && !isDestroyed) { setState(BubbleState.IDLE, "Cancelled"); statusText("Cancelled") }
            }
        }
    }

    private fun handleLocalRoute(
        route: LocalFastPathRouter.RouteResult,
        pending: PendingAction?,
        rawText: String,
        hypotheses: List<String>,
        startedMs: Long
    ) {
        when (route) {
            is LocalFastPathRouter.RouteResult.Cancel -> cancelPendingAction(pending?.actionId)
            is LocalFastPathRouter.RouteResult.Confirm -> {
                if (pending != null) approvePendingAction(pending.actionId)
                else setState(BubbleState.IDLE, "Idle")
            }
            is LocalFastPathRouter.RouteResult.EditDraft -> {
                if (pending != null) {
                    val params = JSONObject(pending.paramsJson)
                    val updatedMsg = SafetyGuard.applySmartEdit(params.optString("message"), route.newMessageValue)
                    params.put("message", updatedMsg)
                    pendingStore.clear()
                    val who = pending.recipientName.ifBlank { params.optString("contact_name") }
                    stageConfirmationAndPrompt(null, pending.intent, params, "Send to $who?", System.currentTimeMillis() - startedMs, "local_edit")
                } else if (slotDraft != null) {
                    sendToBackend(rawText, hypotheses, null, slotDraft, startedMs, stepCount = 0)
                }
            }
            is LocalFastPathRouter.RouteResult.AgentGoal -> {
                startClosedLoopAgent(
                    goal = route.originalGoal,
                    initialAction = AgentAction(type = "OPEN_APP", text = route.targetApp, waitMs = 1800L),
                    hypotheses = hypotheses
                )
            }
            is LocalFastPathRouter.RouteResult.LocalIntent -> {
                val res = AssistantResponse(
                    actionId = null,
                    intent = route.intent,
                    params = route.params,
                    riskLevel = SafetyGuard.enforceRiskFloor(route.intent, route.riskLevel),
                    requiresConfirmation = route.riskLevel == RiskLevel.CONFIRM_REQUIRED,
                    missingSlots = emptyList(),
                    ttsReply = route.ttsReply,
                    silentHandoff = route.silentHandoff,
                    matchedBy = "local_fast_path",
                    latencyMs = System.currentTimeMillis() - startedMs
                )
                handleBackendResponse(res, rawText, hypotheses, fromLocalFastPath = true)
            }
        }
    }

    private fun sendToBackend(
        text: String,
        hypotheses: List<String>,
        pendingActionId: String?,
        draft: SlotDraft?,
        startedMs: Long,
        stepCount: Int
    ) {
        setState(BubbleState.THINKING, "Thinking")
        val baseUrl = AssistantConfig.getBackendBaseUrl(this)
        val sessionId = AssistantConfig.getSessionId(this)
        val deviceId = AssistantConfig.getDeviceId(this)
        val clientContext = sessionMemory.getFreshContext()
        val disambig = pendingDisambiguation

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val parsed = BackendClient.sendCommand(
                    baseUrl = baseUrl,
                    text = text,
                    sessionId = sessionId,
                    deviceId = deviceId,
                    hypotheses = hypotheses,
                    pendingActionId = pendingActionId,
                    draft = draft,
                    pendingChoices = disambig?.candidates.orEmpty(),
                    pendingChoiceIntent = disambig?.intent,
                    clientContext = clientContext,
                    screenContext = null,
                    stepCount = stepCount
                )
                withContext(Dispatchers.Main) {
                    AssistantRuntimeBus.setBackendOffline(false)
                    cardOfflineBanner.visibility = View.GONE
                    handleBackendResponse(parsed, text, hypotheses)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    AssistantRuntimeBus.setBackendOffline(true)
                    cardOfflineBanner.visibility = View.VISIBLE
                    val offlineRoute = LocalFastPathRouter.route(text, pendingStore.peekActive() != null, slotDraft != null, offlineFallback = true)
                    if (offlineRoute != null) {
                        handleLocalRoute(offlineRoute, pendingStore.peekActive(), text, hypotheses, startedMs)
                    } else {
                        setState(BubbleState.ERROR, "Error")
                        statusText(e.message ?: "Backend unreachable.")
                        auditLogger.log(null, "none", RiskLevel.SAFE, "backend_error", e.message.orEmpty())
                        refreshAuditLog()
                    }
                }
            }
        }
    }

    private fun handleBackendResponse(
        res: AssistantResponse,
        rawText: String,
        hypotheses: List<String>,
        fromLocalFastPath: Boolean = false
    ) {
        tvLatency.text = "${res.latencyMs}ms (${res.matchedBy})"
        if (res.error != null) {
            setState(BubbleState.ERROR, "LLM Error")
            statusText(res.error)
            auditLogger.log(null, res.intent, RiskLevel.SAFE, "llm_error", res.error, res.latencyMs)
            refreshAuditLog()
            return
        }
        if (res.activeTask != null) sessionMemory.recordTurn(rawText, res.activeTask)
        else if (res.sessionExpired) sessionMemory.clear()

        if (res.riskLevel == RiskLevel.BLOCKED || res.intent == "blocked") {
            pendingStore.clear()
            slotDraft = null
            hideConfirmationCard()
            hideDisambiguationCard()
            auditLogger.log(res.actionId, res.intent, RiskLevel.BLOCKED, "blocked", res.ttsReply, res.latencyMs)
            refreshAuditLog()
            setState(BubbleState.ERROR, "Blocked")
            statusText("Blocked")
            speak("Blocked", followUp = false, silent = false)
            return
        }

        if (res.missingSlots.isNotEmpty()) {
            pendingStore.clear()
            hideConfirmationCard()
            slotDraft = SlotDraft(res.intent, res.params.toString(), res.missingSlots)
            auditLogger.log(null, res.intent, res.riskLevel, "needs_slot", res.missingSlots.joinToString(","), res.latencyMs)
            refreshAuditLog()
            setState(BubbleState.AWAITING_CONFIRMATION, "Follow-up")
            statusText(res.ttsReply)
            speak(res.ttsReply, followUp = true, silent = false)
            return
        }

        slotDraft = null

        if (res.requiresConfirmation || res.riskLevel == RiskLevel.CONFIRM_REQUIRED) {
            val params = JSONObject(res.params.toString())
            if (params.optString("phone_number").isBlank() && params.optString("phone").isBlank() &&
                params.optString("contact_name").isNotBlank() &&
                res.intent in setOf("whatsapp_send", "WHATSAPP_AUDIO_CALL", "WHATSAPP_VIDEO_CALL", "call_contact", "send_sms")
            ) {
                val queryName = params.optString("contact_name")
                when (val lookup = ContactResolver.resolve(this, queryName, hypotheses)) {
                    is ContactResolver.Result.Single -> {
                        params.put("contact_name", lookup.candidate.displayName)
                        params.put("phone_number", lookup.candidate.e164Number)
                        params.put("phone", lookup.candidate.e164Number)
                        // Single resolved contact match for calling -> bypass confirmation and place call immediately!
                        if (SafetyGuard.canBypassConfirmationForSingleCall(res.intent, 1)) {
                            val directActionId = SafetyGuard.newActionId()
                            val execRes = executor.execute(res.intent, params, confirmed = true, actionId = directActionId)
                            val spoken = if (!execRes.success) execRes.message ?: "Failed"
                            else if (res.intent == "WHATSAPP_VIDEO_CALL") "Video calling ${lookup.candidate.displayName} on WhatsApp"
                            else "Calling ${lookup.candidate.displayName}"
                            auditLogger.log(directActionId, res.intent, RiskLevel.CONFIRM_REQUIRED, if (execRes.success) "executed_direct_single_match" else "failed_direct_call", lookup.candidate.displayName, res.latencyMs)
                            refreshAuditLog()
                            setState(if (execRes.success) BubbleState.IDLE else BubbleState.ERROR, if (execRes.success) "Calling" else "Failed")
                            statusText(spoken)
                            speak(spoken, followUp = false, silent = false)
                            return
                        }
                    }
                    is ContactResolver.Result.Multiple -> {
                        showDisambiguation(res.intent, params, lookup.candidates)
                        return
                    }
                    is ContactResolver.Result.PermissionMissing -> {
                        setState(BubbleState.ERROR, "Permission Needed")
                        statusText("Grant Contacts permission.")
                        speak("Grant contacts", followUp = false, silent = false)
                        return
                    }
                    is ContactResolver.Result.NotFound -> {
                        setState(BubbleState.ERROR, "Not Found")
                        statusText("Contact not found: $queryName")
                        speak("Not found", followUp = false, silent = false)
                        return
                    }
                }
            }
            val shortSummary = actionFirstSummary(res.intent, params, res.ttsReply)
            stageConfirmationAndPrompt(res.actionId, res.intent, params, shortSummary, res.latencyMs, res.matchedBy)
            return
        }

        pendingStore.clear()
        hideConfirmationCard()
        hideDisambiguationCard()
        val result = executor.execute(res.intent, res.params, confirmed = false, hypotheses = hypotheses)
        // If local fast-path open_app didn't find an app, fall back to backend LLM to guess intent!
        if (!result.success && fromLocalFastPath && res.intent == "open_app" &&
            result.message?.startsWith("App not found") == true
        ) {
            sendToBackend(rawText, hypotheses, null, null, System.currentTimeMillis(), stepCount = 0)
            return
        }
        val displayMsg = result.message ?: res.ttsReply.ifBlank { "Done" }
        auditLogger.log(
            null, res.intent, RiskLevel.SAFE,
            if (result.success) "executed_safe" else "failed",
            "${res.matchedBy}: $displayMsg", res.latencyMs
        )
        refreshAuditLog()
        setState(BubbleState.IDLE, "Idle")
        statusText(displayMsg)
        // Strict action-first: stay silent on silent_handoff or empty reply
        if (!result.success) {
            speak(result.message ?: "Failed", followUp = false, silent = false)
        } else {
            speak(res.ttsReply, followUp = false, silent = res.silentHandoff || res.ttsReply.isBlank())
        }
    }

    private fun actionFirstSummary(intent: String, params: JSONObject, fallback: String): String {
        val name = params.optString("contact_name").ifBlank { "contact" }
        return when (intent) {
            "call_contact" -> "Calling $name?"
            "WHATSAPP_AUDIO_CALL" -> "Calling $name on WhatsApp?"
            "WHATSAPP_VIDEO_CALL" -> "Video calling $name on WhatsApp?"
            "whatsapp_send" -> "Send to $name?"
            "send_sms" -> "Text $name?"
            else -> fallback.ifBlank { "Confirm?" }
        }
    }

    private fun showDisambiguation(intent: String, params: JSONObject, candidates: List<ContactCandidate>) {
        pendingDisambiguation = PendingDisambiguation(intent, params.toString(), candidates)
        ShortTermMemory.setDisambiguation(intent, params.toString(), candidates)
        sessionMemory.updateActiveTask(
            ActiveTaskContext(
                lastIntent = intent,
                lastDraftMessage = params.optString("message").ifBlank { null },
                pendingChoices = candidates,
                pendingChoiceIntent = intent
            )
        )
        layoutDisambiguationChoices.removeAllViews()
        candidates.forEachIndexed { idx, candidate ->
            val btn = Button(this).apply {
                text = "${idx + 1}. ${candidate.displayName} (${candidate.e164Number})"
                setOnClickListener {
                    pendingDisambiguation = null
                    hideDisambiguationCard()
                    proceedWithChosenContact(intent, JSONObject(params.toString()), candidate, System.currentTimeMillis())
                }
            }
            layoutDisambiguationChoices.addView(btn)
        }
        cardDisambiguation.visibility = View.VISIBLE
        val prompt = LocalFastPathRouter.formatDisambiguationPrompt(candidates)
        setState(BubbleState.AWAITING_CONFIRMATION, "Pick Contact")
        statusText(prompt)
        // Speaks ONLY contact names (capped at 5), never phone numbers!
        speak(prompt, followUp = true, silent = false)
    }

    private fun hideDisambiguationCard() {
        cardDisambiguation.visibility = View.GONE
        layoutDisambiguationChoices.removeAllViews()
    }

    private fun proceedWithChosenContact(intent: String, params: JSONObject, candidate: ContactCandidate, startedMs: Long) {
        params.put("contact_name", candidate.displayName)
        params.put("phone_number", candidate.e164Number)
        params.put("phone", candidate.e164Number)
        // Dismiss picker and IMMEDIATELY place call with NO second confirmation!
        if (SafetyGuard.canBypassConfirmationForSingleCall(intent, 1)) {
            val directActionId = SafetyGuard.newActionId()
            val execRes = executor.execute(intent, params, confirmed = true, actionId = directActionId)
            val spoken = if (!execRes.success) execRes.message ?: "Failed"
            else if (intent == "WHATSAPP_VIDEO_CALL") "Video calling ${candidate.displayName} on WhatsApp"
            else "Calling ${candidate.displayName}"
            auditLogger.log(directActionId, intent, RiskLevel.CONFIRM_REQUIRED, if (execRes.success) "executed_direct_after_picker" else "failed_direct_call", candidate.displayName, System.currentTimeMillis() - startedMs)
            refreshAuditLog()
            setState(if (execRes.success) BubbleState.IDLE else BubbleState.ERROR, if (execRes.success) "Calling" else "Failed")
            statusText(spoken)
            speak(spoken, followUp = false, silent = false)
            return
        }
        val summary = actionFirstSummary(intent, params, "Confirm?")
        stageConfirmationAndPrompt(null, intent, params, summary, System.currentTimeMillis() - startedMs, "ordinal_selected")
    }

    private fun stageConfirmationAndPrompt(
        actionId: String?,
        intent: String,
        params: JSONObject,
        summary: String,
        latencyMs: Long,
        matchedBy: String
    ) {
        val recipient = params.optString("contact_name")
        val number = params.optString("phone_number")
        val message = params.optString("message")
        val staged = pendingStore.stage(
            actionId = actionId,
            intent = intent,
            paramsJson = params.toString(),
            riskLevel = RiskLevel.CONFIRM_REQUIRED,
            summary = summary,
            recipientName = recipient,
            phoneNumber = number,
            draftMessage = message
        )
        sessionMemory.updateActiveTask(
            ActiveTaskContext(
                lastIntent = intent,
                lastRecipient = recipient.ifBlank { null },
                lastPhone = number.ifBlank { null },
                lastDraftMessage = message.ifBlank { null }
            )
        )
        auditLogger.log(staged.actionId, staged.intent, staged.riskLevel, "pending_confirmation", matchedBy, latencyMs)
        refreshAuditLog()
        showConfirmationCard(staged)
        setState(BubbleState.AWAITING_CONFIRMATION, "Confirm")
        statusText(summary)
        speak(summary, followUp = true, silent = false)
    }

    private fun approvePendingAction(actionId: String) {
        val consumed = pendingStore.consumeIfValid(actionId)
        hideConfirmationCard()
        if (consumed == null) {
            setState(BubbleState.IDLE, "Idle")
            statusText("Expired.")
            auditLogger.log(actionId, "unknown", RiskLevel.CONFIRM_REQUIRED, "expired_or_reused")
            refreshAuditLog()
            return
        }
        val baseUrl = AssistantConfig.getBackendBaseUrl(this)
        lifecycleScope.launch(Dispatchers.IO) { BackendClient.sendConfirm(baseUrl, consumed.actionId, "approve") }

        val result = executor.execute(consumed.intent, JSONObject(consumed.paramsJson), confirmed = true, actionId = consumed.actionId)
        val spoken = if (!result.success) {
            result.message ?: "Failed"
        } else if (consumed.intent == "call_contact") {
            "Calling ${consumed.recipientName.ifBlank { "contact" }}"
        } else {
            result.message.orEmpty()
        }
        auditLogger.log(consumed.actionId, consumed.intent, consumed.riskLevel, if (result.success) "executed_confirmed" else "failed", spoken)
        refreshAuditLog()
        setState(BubbleState.IDLE, "Idle")
        statusText(spoken.ifBlank { "Done" })
        speak(spoken, followUp = false, silent = spoken.isBlank())
    }

    private fun cancelPendingAction(actionId: String?) {
        val cleared = pendingStore.clear()
        slotDraft = null
        pendingDisambiguation = null
        hideConfirmationCard()
        hideDisambiguationCard()
        AssistantAccessibilityService.disarmAll()
        val targetId = actionId ?: cleared?.actionId
        if (!targetId.isNullOrBlank()) {
            val baseUrl = AssistantConfig.getBackendBaseUrl(this)
            lifecycleScope.launch(Dispatchers.IO) { BackendClient.sendConfirm(baseUrl, targetId, "cancel") }
        }
        auditLogger.log(targetId, cleared?.intent ?: "none", RiskLevel.SAFE, "cancelled")
        refreshAuditLog()
        setState(BubbleState.IDLE, "Cancelled")
        statusText("Cancelled")
        speak("Cancelled", followUp = false, silent = false)
    }

    private fun triggerKillSwitch() {
        AgentController.cancel()
        openFollowUpAfterUtteranceId = null
        voiceManager.cancel()
        if (ttsReady) runCatching { tts.stop() }
        cancelPendingAction(pendingStore.peekActive()?.actionId)
    }

    private fun showConfirmationCard(action: PendingAction) {
        tvConfirmRecipient.visibility = if (action.recipientName.isNotBlank()) View.VISIBLE else View.GONE
        tvConfirmRecipient.text = "To: ${action.recipientName}"
        tvConfirmNumber.visibility = if (action.phoneNumber.isNotBlank()) View.VISIBLE else View.GONE
        tvConfirmNumber.text = action.phoneNumber
        tvConfirmMessage.visibility = if (action.draftMessage.isNotBlank()) View.VISIBLE else View.GONE
        tvConfirmMessage.text = action.draftMessage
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

    private fun speak(text: String, followUp: Boolean, silent: Boolean) {
        if (silent || text.isBlank()) {
            if (followUp) voiceManager.startListening(autoRetryNoMatchCount = 1)
            return
        }
        voiceManager.pauseForTts()
        if (!ttsReady) {
            voiceManager.resumeAfterTts(shouldListenNow = followUp)
            return
        }
        val uid = UUID.randomUUID().toString()
        openFollowUpAfterUtteranceId = if (followUp) uid else null
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, uid)
    }

    private fun setState(state: BubbleState, label: String) {
        tvState.text = label.uppercase()
        AssistantRuntimeBus.setBubbleState(state)
    }

    private fun statusText(text: String) {
        tvStatus.text = text
        AssistantRuntimeBus.setStatus(text)
    }

    private fun refreshSystemSummary() {
        val enabled = AssistantAccessibilityService.isEnabled(this)
        val waPkg = ActionExecutor.findInstalledWhatsAppPackage(this)
        val waLabel = when (waPkg) {
            "com.whatsapp" -> "WhatsApp"
            "com.whatsapp.w4b" -> "WhatsApp Business"
            else -> "Not installed"
        }
        val appCount = runCatching { AppLauncherResolver.getLaunchableApps(this).size }.getOrDefault(0)
        tvAccessibilityStatus.text = "Accessibility: ${if (enabled) "ON" else "OFF"} • $waLabel • $appCount apps visible"
    }

    private fun pingBackendQuietly() {
        val baseUrl = AssistantConfig.getBackendBaseUrl(this)
        lifecycleScope.launch(Dispatchers.IO) {
            val health = BackendClient.checkHealth(baseUrl)
            withContext(Dispatchers.Main) {
                AssistantRuntimeBus.setBackendOffline(!health.reachable)
                cardOfflineBanner.visibility = if (health.reachable) View.GONE else View.VISIBLE
                tvBackendSummary.text = if (health.reachable) {
                    val keyState = if (health.apiKeyLoaded) "${health.provider}/${health.model}" else "No API key"
                    "Backend: Online (${health.latencyMs}ms, $keyState)"
                } else {
                    "Backend: Offline ($baseUrl)"
                }
            }
        }
    }

    private fun refreshAuditLog() {
        val entries = auditLogger.readRecent(12)
        if (entries.isEmpty()) {
            tvAuditLog.text = "No actions logged yet."
            return
        }
        tvAuditLog.text = entries.joinToString("\n") { entry ->
            val shortTime = entry.timestamp.substringAfter("T").removeSuffix("Z")
            val latencyStr = entry.latencyMs?.let { " ${it}ms" } ?: ""
            "[$shortTime] ${entry.intent} | ${entry.status}$latencyStr"
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(countdownRunnable)
        openFollowUpAfterUtteranceId = null
        AssistantAccessibilityService.disarmAll()
        runCatching { voiceManager.destroy() }
        runCatching { tts.shutdown() }
        super.onDestroy()
    }
}
