package com.example.my_app

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Locale
import java.util.UUID
import kotlin.math.abs

/**
 * High-performance floating bubble service:
 * - NO top bar when listening, hearing, typing, or processing.
 * - Uses unmistakable icon/animation states inside the bubble (BubbleIndicatorView):
 *   IDLE (mic) -> LISTENING (animated waveform) -> THINKING (animated 3 dots) -> CONFIRM (check) / ERROR (!).
 * - All heavy work (screen snapshot, contact lookup, app discovery, network) runs off the main thread.
 * - Cancels any previous in-flight Job when a new tap/command arrives (prevents lag & 2–3 command failures).
 * - Supports long multi-step autonomous tasks up to 12 steps (including open_app -> wait -> interact loops).
 * - Only displays a compact bottom-center action sheet when user choice/confirmation is actually needed.
 */
class FloatingBubbleService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingStore = PendingActionStore()
    private val sessionMemory = SessionMemoryTracker()

    private var activeJob: Job? = null
    private var errorResetRunnable: Runnable? = null

    private lateinit var windowManager: WindowManager
    private lateinit var executor: ActionExecutor
    private lateinit var auditLogger: AuditLogger
    private lateinit var voiceManager: VoiceCaptureManager
    private lateinit var tts: TextToSpeech

    private var ttsReady = false
    private var openFollowUpUtteranceId: String? = null
    private var slotDraft: SlotDraft? = null
    private var pendingDisambiguation: PendingDisambiguation? = null
    private var activeAutonomousCommand: String? = null
    private var autonomousCancelled = false

    private var bubbleView: FrameLayout? = null
    private var indicatorView: BubbleIndicatorView? = null
    private var dismissZoneView: FrameLayout? = null
    private var choiceSheetView: LinearLayout? = null
    private var choiceTitleTv: TextView? = null
    private var choiceActionsContainer: LinearLayout? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var currentState: BubbleState = BubbleState.IDLE

    private var touchSlop = 16
    private var screenWidth = 1080
    private var screenHeight = 2200
    private var bubbleSizePx = 168
    private var dismissSizePx = 160
    private var edgeMarginPx = 24

    private data class PendingDisambiguation(
        val intent: String,
        val baseParamsJson: String,
        val candidates: List<ContactCandidate>
    )

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        executor = ActionExecutor(this)
        auditLogger = AuditLogger(this)
        touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        bubbleSizePx = dpToPx(58)
        dismissSizePx = dpToPx(64)
        edgeMarginPx = dpToPx(10)
        updateScreenBounds()

        createNotificationChannel()
        startForegroundCompat()
        setupTts()
        setupVoiceManager()

        if (PermissionManager.hasOverlay(this)) {
            createChoiceSheet()
            createBubbleOverlay()
            createDismissZone()
            AssistantRuntimeBus.setBubbleRunning(true)
            AssistantConfig.setBubbleDesired(this, true)
            // Warm app cache off the main thread so first "open shrome" is instant
            serviceScope.launch(Dispatchers.IO) {
                runCatching { AppLauncherResolver.getLaunchableApps(applicationContext) }
            }
        } else {
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            AssistantConfig.setBubbleDesired(this, false)
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_TRIGGER_LISTEN) {
            mainHandler.post { startVoiceCapture() }
        }
        if (bubbleView == null && PermissionManager.hasOverlay(this)) {
            createChoiceSheet()
            createBubbleOverlay()
            createDismissZone()
            AssistantRuntimeBus.setBubbleRunning(true)
        }
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateScreenBounds()
        val params = bubbleParams ?: return
        val view = bubbleView ?: return
        params.y = params.y.coerceIn(dpToPx(48), (screenHeight - bubbleSizePx - dpToPx(48)).coerceAtLeast(dpToPx(48)))
        val snapRight = params.x + bubbleSizePx / 2 >= screenWidth / 2
        params.x = if (snapRight) screenWidth - bubbleSizePx - edgeMarginPx else edgeMarginPx
        runCatching { windowManager.updateViewLayout(view, params) }
    }

    override fun onDestroy() {
        autonomousCancelled = true
        activeJob?.cancel()
        errorResetRunnable?.let { mainHandler.removeCallbacks(it) }
        AssistantRuntimeBus.setBubbleRunning(false)
        AssistantRuntimeBus.setBubbleState(BubbleState.IDLE)
        AssistantAccessibilityService.disarmAll()
        AssistantAccessibilityService.clearCachedNodes()
        mainHandler.removeCallbacksAndMessages(null)
        serviceScope.cancel()
        runCatching { voiceManager.destroy() }
        runCatching { tts.shutdown() }
        removeOverlays()
        super.onDestroy()
    }

    private fun startForegroundCompat() {
        val notification = buildNotification("Tap bubble to speak")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                if (PermissionManager.hasRecordAudio(this)) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                } else {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && PermissionManager.hasRecordAudio(this)) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                0
            }
            runCatching { startForeground(NOTIFICATION_ID, notification, fgsType) }
                .onFailure { startForeground(NOTIFICATION_ID, notification) }
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "Floating Voice Assistant", NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stopIntent = PendingIntent.getService(this, 1, Intent(this, FloatingBubbleService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_bubble_mic)
            .setContentTitle("Voice Assistant Ready")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Hide", stopIntent)
            .build()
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
                val reopen = utteranceId != null && utteranceId == openFollowUpUtteranceId
                if (reopen) openFollowUpUtteranceId = null
                voiceManager.resumeAfterTts(shouldListenNow = false)
            }

            override fun onDone(utteranceId: String?) {
                val reopen = utteranceId != null && utteranceId == openFollowUpUtteranceId
                if (reopen) openFollowUpUtteranceId = null
                voiceManager.resumeAfterTts(shouldListenNow = reopen)
            }
        })
    }

    private fun setupVoiceManager() {
        voiceManager = VoiceCaptureManager(
            context = this,
            completeSilenceMs = 1200L,
            possiblyCompleteSilenceMs = 900L,
            callback = object : VoiceCaptureManager.Callback {
                override fun onReadyForSpeech() {
                    val waiting = pendingStore.peekActive() != null || pendingDisambiguation != null
                    setBubbleState(if (waiting) BubbleState.AWAITING_CONFIRMATION else BubbleState.LISTENING)
                    // Intentionally NO top bar while listening!
                }

                override fun onPartialResult(partialText: String) {
                    // Only update in-process bus silently; NO floating typing bar on top!
                    AssistantRuntimeBus.setTranscript(partialText)
                }

                override fun onEndOfSpeech() {
                    setBubbleState(BubbleState.THINKING) // Shows animated 3 dots inside bubble
                }

                override fun onFinalResult(text: String, hypotheses: List<String>) {
                    AssistantRuntimeBus.setTranscript(text)
                    handleUtterance(text, hypotheses)
                }

                override fun onError(errorCode: Int, message: String, recovering: Boolean) {
                    if (recovering) return
                    val hasPending = pendingStore.peekActive() != null || pendingDisambiguation != null
                    if (hasPending) {
                        setBubbleState(BubbleState.AWAITING_CONFIRMATION)
                    } else {
                        flashErrorThenIdle()
                    }
                }
            }
        )
    }

    private fun startVoiceCapture() {
        if (!PermissionManager.hasRecordAudio(this)) {
            flashErrorThenIdle()
            openMainActivity()
            return
        }
        // Cancel any previous in-flight task so requests never pile up or lag
        autonomousCancelled = true
        activeJob?.cancel()
        activeJob = null
        openFollowUpUtteranceId = null
        if (ttsReady) runCatching { tts.stop() }
        if (pendingDisambiguation == null && pendingStore.peekActive() == null) {
            hideChoiceSheet()
        }
        voiceManager.startListening(autoRetryNoMatchCount = 1)
    }

    private fun isLauncherPackage(pkg: String?): Boolean {
        if (pkg.isNullOrBlank()) return true
        val lower = pkg.lowercase()
        return lower.contains("launcher") || lower.contains("trebuchet") || lower.contains("quickstep")
    }

    private fun handleUtterance(text: String, hypotheses: List<String>) {
        val startedMs = System.currentTimeMillis()
        autonomousCancelled = false
        activeJob?.cancel()

        // 0. Disambiguation reply ("first one", "1st", "call 4th", "pehla", "last", or contact name)
        val disambig = pendingDisambiguation
        if (disambig != null) {
            if (SafetyGuard.isCancelPhrase(text)) {
                pendingDisambiguation = null
                cancelAll()
                return
            }
            val chosen = hypotheses.firstNotNullOfOrNull {
                LocalFastPathRouter.matchDisambiguationChoice(it, disambig.candidates)
            }
            if (chosen != null) {
                pendingDisambiguation = null
                hideChoiceSheet()
                val merged = JSONObject(disambig.baseParamsJson)
                    .put("contact_name", chosen.displayName)
                    .put("phone_number", chosen.e164Number)
                val summary = if (disambig.intent == "whatsapp_send") "Send to ${chosen.displayName}?" else "Calling ${chosen.displayName}?"
                stageConfirmation(null, disambig.intent, merged, summary)
                return
            }
            showDisambiguationSheet(disambig.intent, disambig.baseParamsJson, disambig.candidates)
            speak("Which number?", followUp = true, silent = false)
            return
        }

        // 1. Safety guardrail
        if (SafetyGuard.isBlockedText(text)) {
            pendingStore.clear()
            slotDraft = null
            hideChoiceSheet()
            flashErrorThenIdle()
            auditLogger.log(null, "blocked", RiskLevel.BLOCKED, "blocked_bubble", text, System.currentTimeMillis() - startedMs)
            speak("Blocked", followUp = false, silent = false)
            return
        }

        // 2. Meta feedback ("don't repeat the number")
        if (LocalFastPathRouter.isMetaFeedback(text)) {
            hideChoiceSheet()
            setBubbleState(BubbleState.IDLE)
            return
        }

        // 3. Do screen capture + routing + execution entirely OFF the main thread so the bubble stays 60fps
        setBubbleState(BubbleState.THINKING) // 3 animated dots
        activeJob = serviceScope.launch {
            val screenSnapshot = withContext(Dispatchers.Default) {
                AssistantAccessibilityService.captureScreenSnapshot(maxNodes = 50)
            }
            if (autonomousCancelled) return@launch

            val hasRealAppScreen = screenSnapshot != null && screenSnapshot.nodes.isNotEmpty() &&
                !isLauncherPackage(screenSnapshot.packageName)
            val pending = pendingStore.peekActive()
            val route = LocalFastPathRouter.route(
                rawText = text,
                hasPendingConfirmation = pending != null,
                hasActiveDraft = slotDraft != null,
                offlineFallback = false,
                hasScreenContext = hasRealAppScreen,
                isOnLauncherHome = isLauncherPackage(screenSnapshot?.packageName)
            )
            if (route != null) {
                handleLocalRoute(route, pending, hypotheses, startedMs, text, screenSnapshot)
                return@launch
            }

            activeAutonomousCommand = text
            runBackendStep(text, hypotheses, pending?.actionId, slotDraft, screenSnapshot, stepCount = 0, blankRetries = 0)
        }
    }

    private suspend fun runBackendStep(
        text: String,
        hypotheses: List<String>,
        pendingActionId: String?,
        draft: SlotDraft?,
        screenSnapshot: ScreenSnapshot?,
        stepCount: Int,
        blankRetries: Int
    ) {
        if (autonomousCancelled) return
        setBubbleState(BubbleState.THINKING) // 3 animated dots inside bubble

        val baseUrl = AssistantConfig.getBackendBaseUrl(this)
        val sessionId = AssistantConfig.getSessionId(this)
        val deviceId = AssistantConfig.getDeviceId(this)
        val clientCtx = sessionMemory.getFreshContext()
        val disambig = pendingDisambiguation

        val result = withContext(Dispatchers.IO) {
            runCatching {
                BackendClient.sendCommand(
                    baseUrl = baseUrl,
                    text = text,
                    sessionId = sessionId,
                    deviceId = deviceId,
                    hypotheses = hypotheses,
                    pendingActionId = pendingActionId,
                    draft = draft,
                    pendingChoices = disambig?.candidates.orEmpty(),
                    pendingChoiceIntent = disambig?.intent,
                    clientContext = clientCtx,
                    screenContext = screenSnapshot,
                    stepCount = stepCount
                )
            }
        }

        if (autonomousCancelled) return

        result.onSuccess { res ->
            AssistantRuntimeBus.setBackendOffline(false)
            handleBackendResponse(res, text, hypotheses, stepCount, fromLocalFastPath = false, screenSnapshot = screenSnapshot, blankRetries = blankRetries)
        }.onFailure { err ->
            AssistantRuntimeBus.setBackendOffline(true)
            val offline = LocalFastPathRouter.route(
                rawText = text,
                hasPendingConfirmation = pendingStore.peekActive() != null,
                hasActiveDraft = slotDraft != null,
                offlineFallback = true,
                isOnLauncherHome = true
            )
            if (offline != null) {
                handleLocalRoute(offline, pendingStore.peekActive(), hypotheses, System.currentTimeMillis(), text, screenSnapshot)
            } else {
                auditLogger.log(null, "none", RiskLevel.SAFE, "bubble_error", err.message.orEmpty())
                flashErrorThenIdle()
            }
        }
    }

    private suspend fun handleLocalRoute(
        route: LocalFastPathRouter.RouteResult,
        pending: PendingAction?,
        hypotheses: List<String>,
        startedMs: Long,
        rawText: String,
        screenSnapshot: ScreenSnapshot?
    ) {
        when (route) {
            is LocalFastPathRouter.RouteResult.Cancel -> cancelAll()
            is LocalFastPathRouter.RouteResult.Confirm -> {
                if (pending != null) executeConfirmedAction(pending.actionId) else setBubbleState(BubbleState.IDLE)
            }
            is LocalFastPathRouter.RouteResult.EditDraft -> {
                if (pending != null) {
                    val params = JSONObject(pending.paramsJson)
                    val updatedMsg = SafetyGuard.applySmartEdit(params.optString("message"), route.newMessageValue)
                    params.put("message", updatedMsg)
                    pendingStore.clear()
                    val who = pending.recipientName.ifBlank { params.optString("contact_name") }
                    stageConfirmation(null, pending.intent, params, "Send to $who?")
                }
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
                handleBackendResponse(res, rawText, hypotheses, stepCount = 0, fromLocalFastPath = true, screenSnapshot = screenSnapshot, blankRetries = 0)
            }
        }
    }

    private suspend fun handleBackendResponse(
        res: AssistantResponse,
        rawText: String,
        hypotheses: List<String>,
        stepCount: Int,
        fromLocalFastPath: Boolean,
        screenSnapshot: ScreenSnapshot?,
        blankRetries: Int
    ) {
        if (autonomousCancelled) return
        if (res.error != null) {
            auditLogger.log(null, res.intent, RiskLevel.SAFE, "llm_error_bubble", res.error, res.latencyMs)
            flashErrorThenIdle()
            return
        }
        if (res.activeTask != null) sessionMemory.recordTurn(rawText, res.activeTask)

        if (res.riskLevel == RiskLevel.BLOCKED || res.intent == "blocked") {
            pendingStore.clear()
            slotDraft = null
            hideChoiceSheet()
            auditLogger.log(res.actionId, res.intent, RiskLevel.BLOCKED, "blocked", res.ttsReply, res.latencyMs)
            flashErrorThenIdle()
            speak("Blocked", followUp = false, silent = false)
            return
        }

        if (res.missingSlots.isNotEmpty()) {
            pendingStore.clear()
            slotDraft = SlotDraft(res.intent, res.params.toString(), res.missingSlots)
            setBubbleState(BubbleState.AWAITING_CONFIRMATION)
            speak(res.ttsReply, followUp = true, silent = false)
            return
        }
        slotDraft = null

        if (res.requiresConfirmation || res.riskLevel == RiskLevel.CONFIRM_REQUIRED) {
            val params = JSONObject(res.params.toString())
            if (params.optString("phone_number").isBlank() && params.optString("contact_name").isNotBlank()
                && res.intent in setOf("whatsapp_send", "call_contact", "send_sms")
            ) {
                val queryName = params.optString("contact_name")
                // Run contact lookup on IO thread so the bubble NEVER freezes!
                val lookup = withContext(Dispatchers.IO) {
                    ContactResolver.resolve(applicationContext, queryName, hypotheses)
                }
                if (autonomousCancelled) return
                when (lookup) {
                    is ContactResolver.Result.Single -> {
                        params.put("contact_name", lookup.candidate.displayName)
                        params.put("phone_number", lookup.candidate.e164Number)
                    }
                    is ContactResolver.Result.Multiple -> {
                        showDisambiguationSheet(res.intent, params.toString(), lookup.candidates)
                        speak("Found ${lookup.candidates.size} matches. Which number?", followUp = true, silent = false)
                        return
                    }
                    is ContactResolver.Result.PermissionMissing -> {
                        flashErrorThenIdle()
                        speak("Grant contacts", followUp = false, silent = false)
                        return
                    }
                    is ContactResolver.Result.NotFound -> {
                        flashErrorThenIdle()
                        speak("Not found", followUp = false, silent = false)
                        return
                    }
                }
            }
            val who = params.optString("contact_name").ifBlank { "contact" }
            val summary = when (res.intent) {
                "call_contact" -> "Calling $who?"
                "whatsapp_send" -> "Send to $who?"
                "send_sms" -> "Text $who?"
                else -> res.ttsReply.ifBlank { "Confirm?" }
            }
            stageConfirmation(res.actionId, res.intent, params, summary)
            return
        }

        // Execute steps off the main thread so app discovery / Binder calls don't stall the bubble
        val stepsToRun = if (res.steps.isNotEmpty()) res.steps else listOf(ActionStep(res.intent, res.params))
        var recheckDelayMs = 0L
        var lastResult = ExecutionResult(true, null)
        for (step in stepsToRun) {
            if (autonomousCancelled) return
            lastResult = withContext(Dispatchers.IO) {
                executor.execute(step.intent, step.params, confirmed = false, hypotheses = hypotheses)
            }
            auditLogger.log(
                null, step.intent, RiskLevel.SAFE,
                if (lastResult.success) "executed_step" else "failed_step",
                lastResult.message.orEmpty(), res.latencyMs
            )
            if (!lastResult.success) break
            if (lastResult.shouldRecheckScreenAfterMs > 0L) {
                recheckDelayMs = maxOf(recheckDelayMs, lastResult.shouldRecheckScreenAfterMs)
            }
        }

        if (autonomousCancelled) return

        // Smart fallback: if local fast-path open_app didn't find an app, ask backend LLM to infer intent
        if (!lastResult.success && fromLocalFastPath && res.intent == "open_app" &&
            lastResult.message?.startsWith("App not found") == true
        ) {
            activeAutonomousCommand = rawText
            runBackendStep(rawText, hypotheses, null, null, screenSnapshot, stepCount = 0, blankRetries = 0)
            return
        }

        if (!lastResult.success) {
            flashErrorThenIdle()
            speak(lastResult.message ?: "Failed", followUp = false, silent = false)
            return
        }

        // Continue long autonomous tasks (up to 12 steps), including right after open_app when requested!
        val hasUiAction = stepsToRun.any { it.intent in setOf("CLICK_NODE", "TYPE_TEXT", "SCROLL", "WAIT_AND_RECHECK") }
        val shouldContinue = (hasUiAction || res.continueAutonomous) &&
            (recheckDelayMs > 0L || res.continueAutonomous) &&
            (stepCount + 1 < MAX_AUTONOMOUS_STEPS)

        if (shouldContinue && !autonomousCancelled) {
            val cmd = activeAutonomousCommand ?: rawText
            val waitMs = if (recheckDelayMs > 0L) recheckDelayMs else 1400L
            setBubbleState(BubbleState.THINKING) // Keep 3 animated dots while working through long task
            delay(waitMs)
            if (autonomousCancelled) return
            val fresh = withContext(Dispatchers.Default) {
                AssistantAccessibilityService.captureScreenSnapshot(maxNodes = 50)
            }
            if (fresh != null && fresh.nodes.isNotEmpty()) {
                runBackendStep(cmd, hypotheses, null, null, fresh, stepCount = stepCount + 1, blankRetries = 0)
            } else if (blankRetries < 2) {
                // Tolerate splash screens / loading transitions during long tasks
                delay(1100L)
                if (autonomousCancelled) return
                val retrySnap = withContext(Dispatchers.Default) {
                    AssistantAccessibilityService.captureScreenSnapshot(maxNodes = 50)
                }
                if (retrySnap != null && retrySnap.nodes.isNotEmpty()) {
                    runBackendStep(cmd, hypotheses, null, null, retrySnap, stepCount = stepCount + 1, blankRetries = blankRetries + 1)
                } else {
                    setBubbleState(BubbleState.IDLE)
                }
            } else {
                setBubbleState(BubbleState.IDLE)
            }
            return
        }

        setBubbleState(BubbleState.IDLE)
        hideChoiceSheet()
        if (!res.silentHandoff && res.ttsReply.isNotBlank()) {
            speak(res.ttsReply, followUp = false, silent = false)
        }
    }

    private fun showDisambiguationSheet(intent: String, baseParamsJson: String, candidates: List<ContactCandidate>) {
        pendingDisambiguation = PendingDisambiguation(intent, baseParamsJson, candidates)
        sessionMemory.updateActiveTask(
            ActiveTaskContext(
                lastIntent = intent,
                lastDraftMessage = runCatching { JSONObject(baseParamsJson).optString("message").ifBlank { null } }.getOrNull(),
                pendingChoices = candidates,
                pendingChoiceIntent = intent
            )
        )
        setBubbleState(BubbleState.AWAITING_CONFIRMATION)
        showChoiceSheet("Pick Contact (say 'first one' or tap)") { container ->
            candidates.forEachIndexed { idx, candidate ->
                val btn = Button(this).apply {
                    text = "${idx + 1}. ${candidate.displayName}"
                    textSize = 13f
                    isAllCaps = false
                    setOnClickListener {
                        pendingDisambiguation = null
                        hideChoiceSheet()
                        val merged = JSONObject(baseParamsJson)
                            .put("contact_name", candidate.displayName)
                            .put("phone_number", candidate.e164Number)
                        val summary = if (intent == "whatsapp_send") "Send to ${candidate.displayName}?" else "Calling ${candidate.displayName}?"
                        stageConfirmation(null, intent, merged, summary)
                    }
                }
                container.addView(btn)
            }
            container.addView(Button(this).apply {
                text = "Cancel"
                textSize = 12f
                setOnClickListener { cancelAll() }
            })
        }
    }

    private fun stageConfirmation(actionId: String?, intent: String, params: JSONObject, summary: String) {
        val staged = pendingStore.stage(
            actionId = actionId,
            intent = intent,
            paramsJson = params.toString(),
            riskLevel = RiskLevel.CONFIRM_REQUIRED,
            summary = summary,
            recipientName = params.optString("contact_name"),
            phoneNumber = params.optString("phone_number"),
            draftMessage = params.optString("message")
        )
        sessionMemory.updateActiveTask(
            ActiveTaskContext(
                lastIntent = intent,
                lastRecipient = params.optString("contact_name").ifBlank { null },
                lastPhone = params.optString("phone_number").ifBlank { null },
                lastDraftMessage = params.optString("message").ifBlank { null }
            )
        )
        auditLogger.log(staged.actionId, intent, RiskLevel.CONFIRM_REQUIRED, "pending_confirmation_bubble")
        setBubbleState(BubbleState.AWAITING_CONFIRMATION)
        showChoiceSheet(summary) { container ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(Button(this).apply {
                text = "Cancel"
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener { cancelAll() }
            })
            row.addView(Button(this).apply {
                text = "Confirm"
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener { executeConfirmedAction(staged.actionId) }
            })
            container.addView(row)
        }
        speak(summary, followUp = true, silent = false)
    }

    private fun executeConfirmedAction(actionId: String) {
        val consumed = pendingStore.consumeIfValid(actionId) ?: run {
            hideChoiceSheet()
            setBubbleState(BubbleState.IDLE)
            return
        }
        hideChoiceSheet()
        setBubbleState(BubbleState.THINKING)
        val baseUrl = AssistantConfig.getBackendBaseUrl(this)
        serviceScope.launch(Dispatchers.IO) {
            BackendClient.sendConfirm(baseUrl, consumed.actionId, "approve")
            val result = executor.execute(consumed.intent, JSONObject(consumed.paramsJson), confirmed = true, actionId = consumed.actionId)
            val spoken = if (!result.success) result.message ?: "Failed"
            else if (consumed.intent == "call_contact") "Calling ${consumed.recipientName.ifBlank { "contact" }}"
            else result.message.orEmpty()
            auditLogger.log(consumed.actionId, consumed.intent, consumed.riskLevel, if (result.success) "executed_confirmed_bubble" else "failed_bubble", spoken)
            withContext(Dispatchers.Main) {
                if (result.success) setBubbleState(BubbleState.IDLE) else flashErrorThenIdle()
                speak(spoken, followUp = false, silent = spoken.isBlank())
            }
        }
    }

    private fun cancelAll() {
        autonomousCancelled = true
        activeJob?.cancel()
        activeJob = null
        activeAutonomousCommand = null
        openFollowUpUtteranceId = null
        voiceManager.cancel()
        if (ttsReady) runCatching { tts.stop() }
        val cleared = pendingStore.clear()
        slotDraft = null
        pendingDisambiguation = null
        hideChoiceSheet()
        AssistantAccessibilityService.disarmAll()
        AssistantAccessibilityService.clearCachedNodes()
        if (cleared != null) {
            val baseUrl = AssistantConfig.getBackendBaseUrl(this)
            serviceScope.launch(Dispatchers.IO) { BackendClient.sendConfirm(baseUrl, cleared.actionId, "cancel") }
        }
        auditLogger.log(cleared?.actionId, cleared?.intent ?: "none", RiskLevel.SAFE, "cancelled_bubble")
        setBubbleState(BubbleState.IDLE)
        speak("Cancelled", followUp = false, silent = false)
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
        openFollowUpUtteranceId = if (followUp) uid else null
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, uid)
    }

    private fun flashErrorThenIdle() {
        setBubbleState(BubbleState.ERROR)
        errorResetRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            errorResetRunnable = null
            if (currentState == BubbleState.ERROR) setBubbleState(BubbleState.IDLE)
        }
        errorResetRunnable = r
        mainHandler.postDelayed(r, 1200L)
    }

    private fun setBubbleState(state: BubbleState) {
        currentState = state
        AssistantRuntimeBus.setBubbleState(state)
        mainHandler.post {
            if (state != BubbleState.ERROR) {
                errorResetRunnable?.let { mainHandler.removeCallbacks(it) }
                errorResetRunnable = null
            }
            indicatorView?.setBubbleState(state)
        }
    }

    /** Bottom-center compact sheet ONLY shown for contact disambiguation or confirmation taps. */
    private fun createChoiceSheet() {
        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        val params = WindowManager.LayoutParams(
            (screenWidth - dpToPx(32)).coerceAtLeast(dpToPx(240)),
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dpToPx(88)
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dpToPx(14), dpToPx(12), dpToPx(14), dpToPx(12))
            background = GradientDrawable().apply {
                cornerRadius = dpToPx(16).toFloat()
                setColor(Color.parseColor("#F018181B"))
                setStroke(dpToPx(1), Color.parseColor("#3F3F46"))
            }
        }
        val titleTv = TextView(this).apply {
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
        }
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dpToPx(8), 0, 0)
        }
        card.addView(titleTv)
        card.addView(actions)

        choiceSheetView = card
        choiceTitleTv = titleTv
        choiceActionsContainer = actions
        runCatching { windowManager.addView(card, params) }
    }

    private fun showChoiceSheet(title: String, populateActions: (LinearLayout) -> Unit) {
        mainHandler.post {
            val card = choiceSheetView ?: return@post
            choiceTitleTv?.text = title
            choiceActionsContainer?.removeAllViews()
            choiceActionsContainer?.let(populateActions)
            card.visibility = View.VISIBLE
        }
    }

    private fun hideChoiceSheet() {
        mainHandler.post {
            choiceSheetView?.visibility = View.GONE
            choiceActionsContainer?.removeAllViews()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createBubbleOverlay() {
        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        val params = WindowManager.LayoutParams(
            bubbleSizePx, bubbleSizePx, overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = screenWidth - bubbleSizePx - edgeMarginPx
            y = screenHeight / 3
        }
        bubbleParams = params

        // Calm, consistent dark circle with subtle neutral border — icons/animations communicate state!
        val container = FrameLayout(this).apply {
            elevation = dpToPx(8).toFloat()
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#E618181B"))
                setStroke(dpToPx(2), Color.parseColor("#52525B"))
            }
        }
        val indicator = BubbleIndicatorView(this)
        container.addView(indicator, FrameLayout.LayoutParams(bubbleSizePx, bubbleSizePx))
        indicatorView = indicator
        bubbleView = container

        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var isDragging = false
        var longPressTriggered = false
        val longPressRunnable = Runnable {
            if (!isDragging) {
                longPressTriggered = true
                openMainActivity()
            }
        }

        container.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x; initialY = params.y
                    initialTouchX = event.rawX; initialTouchY = event.rawY
                    isDragging = false; longPressTriggered = false
                    mainHandler.postDelayed(longPressRunnable, ViewConfiguration.getLongPressTimeout().toLong())
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - initialTouchX
                    val dy = event.rawY - initialTouchY
                    if (!isDragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        isDragging = true
                        mainHandler.removeCallbacks(longPressRunnable)
                        dismissZoneView?.visibility = View.VISIBLE
                    }
                    if (isDragging) {
                        params.x = (initialX + dx.toInt()).coerceIn(0, (screenWidth - bubbleSizePx).coerceAtLeast(0))
                        params.y = (initialY + dy.toInt()).coerceIn(dpToPx(24), (screenHeight - bubbleSizePx).coerceAtLeast(dpToPx(24)))
                        runCatching { windowManager.updateViewLayout(container, params) }
                        val over = isOverDismissZone(params.x, params.y)
                        dismissZoneView?.scaleX = if (over) 1.2f else 1f
                        dismissZoneView?.scaleY = if (over) 1.2f else 1f
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    if (isDragging) {
                        val dropped = isOverDismissZone(params.x, params.y)
                        dismissZoneView?.visibility = View.GONE
                        if (dropped) { AssistantConfig.setBubbleDesired(this, false); stopSelf() }
                        else snapToNearestEdge(container, params)
                    } else if (!longPressTriggered && event.actionMasked == MotionEvent.ACTION_UP) {
                        when (currentState) {
                            BubbleState.LISTENING, BubbleState.THINKING -> cancelAll()
                            else -> startVoiceCapture()
                        }
                    }
                    true
                }
                else -> false
            }
        }
        runCatching { windowManager.addView(container, params) }
    }

    private fun createDismissZone() {
        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        val params = WindowManager.LayoutParams(
            dismissSizePx, dismissSizePx, overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dpToPx(36)
        }
        val zone = FrameLayout(this).apply {
            visibility = View.GONE
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#B91C1C"))
                setStroke(dpToPx(2), Color.WHITE)
            }
            addView(TextView(this@FloatingBubbleService).apply {
                text = "✕"; textSize = 24f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            }, FrameLayout.LayoutParams(dismissSizePx, dismissSizePx))
        }
        dismissZoneView = zone
        runCatching { windowManager.addView(zone, params) }
    }

    private fun isOverDismissZone(x: Int, y: Int): Boolean {
        val cx = x + bubbleSizePx / 2f
        val cy = y + bubbleSizePx / 2f
        val zx = screenWidth / 2f
        val zy = screenHeight - dpToPx(36) - dismissSizePx / 2f
        val dx = cx - zx; val dy = cy - zy
        return (dx * dx + dy * dy) <= (dpToPx(72) * dpToPx(72))
    }

    private fun snapToNearestEdge(view: View, params: WindowManager.LayoutParams) {
        val targetX = if (params.x + bubbleSizePx / 2 >= screenWidth / 2) screenWidth - bubbleSizePx - edgeMarginPx else edgeMarginPx
        ValueAnimator.ofInt(params.x, targetX).apply {
            duration = 160L
            addUpdateListener {
                params.x = it.animatedValue as Int
                runCatching { windowManager.updateViewLayout(view, params) }
            }
        }.start()
    }

    private fun removeOverlays() {
        bubbleView?.let { runCatching { windowManager.removeView(it) } }
        dismissZoneView?.let { runCatching { windowManager.removeView(it) } }
        choiceSheetView?.let { runCatching { windowManager.removeView(it) } }
        bubbleView = null; dismissZoneView = null; choiceSheetView = null
    }

    private fun updateScreenBounds() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            screenWidth = bounds.width(); screenHeight = bounds.height()
        } else {
            screenWidth = resources.displayMetrics.widthPixels
            screenHeight = resources.displayMetrics.heightPixels
        }
    }

    private fun openMainActivity() {
        runCatching {
            startActivity(Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            })
        }
    }

    private fun dpToPx(dp: Int): Int = (dp * resources.displayMetrics.density).toInt()

    companion object {
        const val CHANNEL_ID = "voice_assistant_bubble_channel"
        const val NOTIFICATION_ID = 4201
        const val MAX_AUTONOMOUS_STEPS = 12
        const val ACTION_STOP = "com.example.my_app.ACTION_STOP_BUBBLE"
        const val ACTION_TRIGGER_LISTEN = "com.example.my_app.ACTION_TRIGGER_LISTEN"

        fun start(context: Context) {
            val intent = Intent(context, FloatingBubbleService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
            else context.startService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, FloatingBubbleService::class.java))
        }
    }
}
