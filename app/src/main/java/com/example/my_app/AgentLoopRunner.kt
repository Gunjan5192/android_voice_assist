package com.example.my_app

import android.util.Log
import kotlinx.coroutines.delay
import org.json.JSONObject

/**
 * Plan-First Autonomous Android Agent Runner:
 * 1. Pre-plans expected ordered steps via POST /agent/plan (0ms playbooks + LLM fallback).
 * 2. Executes predicted steps directly using local Accessibility matching (including optional
 *    popup/ad X-button dismissal after OPEN_APP) — zero slow LLM calls per step on the happy path.
 * 3. If ANY non-optional planned step fails, immediately falls back to the reactive closed-loop
 *    Observe -> Verify -> Plan -> Act cycle (POST /agent/step) with goal-aware screen reading!
 */
class AgentLoopRunner(
    private val observer: suspend () -> AgentScreenSnapshot?,
    private val planner: suspend (AgentStepRequest) -> AgentStepResponse,
    private val performer: suspend (AgentAction) -> String,
    private val goalPlanner: (suspend (AgentPlanRequest) -> AgentPlanResponse)? = null,
    private val onStatusUpdate: (String) -> Unit = {},
    private val onStepLogged: (step: Int, action: AgentAction?, result: String?, verified: Boolean, note: String, status: String) -> Unit = { _, _, _, _, _, _ -> },
    private val delayFn: suspend (Long) -> Unit = { ms -> delay(ms) },
    private val maxSteps: Int = MAX_STEPS,
    private val maxUnchangedStreak: Int = MAX_UNCHANGED_STREAK,
    private val ownPackageName: String = DEFAULT_OWN_PACKAGE,
    private val accessibilityReadyCheck: () -> Boolean = { true },
    private val installedAppsProvider: () -> List<String> = { emptyList() },
    private val logger: (String) -> Unit = { msg -> runCatching { Log.d(LOG_TAG, msg) } }
) {

    sealed class LoopResult {
        data class Done(val reply: String) : LoopResult()
        data class AskUser(val prompt: String) : LoopResult()
        data class ConfirmRequired(val action: AgentAction, val prompt: String) : LoopResult()
        data class Stuck(val message: String) : LoopResult()
        data class Failed(val message: String) : LoopResult()
        data object Cancelled : LoopResult()
    }

    @Volatile
    private var cancelled = false

    private var savedGoal: String = ""
    private var savedHypotheses: List<String> = emptyList()
    private var savedSessionId: String = ""
    private var savedStepNumber: Int = 0
    private var savedHistory: MutableList<JSONObject> = mutableListOf()
    private var pausedAction: AgentAction? = null
    private var pausedScreenHash: String = ""
    private var pausedForUserInput: Boolean = false
    private var unchangedStreak: Int = 0
    private var retryCount: Int = 0
    private var isRetryAttempt: Boolean = false
    private var madeProgress: Boolean = false
    private var savedInitialAction: AgentAction? = null

    fun cancel() {
        cancelled = true
        pausedAction = null
        pausedForUserInput = false
    }

    fun hasPausedAction(): Boolean = pausedAction != null
    fun hasPendingQuestion(): Boolean = pausedForUserInput

    suspend fun resumeWithUserAnswer(answer: String): LoopResult {
        pausedForUserInput = false
        cancelled = false
        val clean = answer.trim()
        if (clean.isNotEmpty()) {
            savedGoal = "$savedGoal (User chose: $clean)"
            savedHistory.add(
                JSONObject()
                    .put("step", savedStepNumber)
                    .put("verified", true)
                    .put("note", "User answered: ${clean.take(60)}")
                    .put("action", "ASK_USER")
                    .put("result", "ANSWERED")
            )
        }
        unchangedStreak = 0
        savedStepNumber++
        return runLoop(previousAction = null, previousResult = "USER_ANSWERED")
    }

    suspend fun start(
        sessionId: String,
        goal: String,
        initialAction: AgentAction? = null,
        hypotheses: List<String> = emptyList()
    ): LoopResult {
        cancelled = false
        savedSessionId = sessionId
        savedGoal = goal
        savedHypotheses = hypotheses.take(5)
        savedInitialAction = initialAction
        savedStepNumber = 1
        savedHistory.clear()
        pausedAction = null
        pausedScreenHash = ""
        pausedForUserInput = false
        unchangedStreak = 0
        retryCount = 0
        isRetryAttempt = false
        madeProgress = false

        if (!accessibilityReadyCheck()) {
            logger("Step 1 | pkg= | nodes=0 | action=ABORT | result=ACCESSIBILITY_OFF | backend_ms=0")
            return LoopResult.Failed(ACCESSIBILITY_OFF_MESSAGE)
        }

        // Phase 1: Optional Plan-First direct execution
        if (goalPlanner != null) {
            val planResult = tryExecutePrePlannedSteps(sessionId, goal)
            if (planResult != null) return planResult
        }

        // Phase 2: Direct LLM Observe -> Verify -> Plan -> Act loop
        // STRICT retry rule: ONLY retry (max 1x) when genuinely STUCK with NO progress made yet!
        // Never wipe out a half-finished task (e.g. Gmail draft or BookMyShow seat selection) to reopen!
        var result = runInitialThenLoop()
        if (!cancelled &&
            retryCount < MAX_RETRIES &&
            result is LoopResult.Stuck &&
            !madeProgress
        ) {
            retryCount++
            isRetryAttempt = true
            logger("Auto-retry $retryCount/$MAX_RETRIES triggered (stuck before any progress)")
            onStatusUpdate("Retrying cleanly...")
            runCatching { performer(AgentAction(type = "PRESS_HOME", waitMs = 600L)) }
            delayFn(RETRY_HOME_SETTLE_MS)
            if (cancelled) return LoopResult.Cancelled
            savedHistory.clear()
            savedStepNumber = 1
            unchangedStreak = 0
            pausedAction = null
            pausedScreenHash = ""
            result = runInitialThenLoop()
        }
        return result
    }

    private suspend fun runInitialThenLoop(): LoopResult {
        val init = savedInitialAction
        if (init != null) {
            onStatusUpdate(init.shortLabel())
            val code = performer(init)
            if (cancelled) return LoopResult.Cancelled
            if (init.type.equals("OPEN_APP", ignoreCase = true) && code == "SUCCESS") {
                waitForLaunchedAppScreen()
            } else {
                delayFn(init.waitMs.coerceIn(300L, 4000L))
            }
            if (cancelled) return LoopResult.Cancelled
            savedHistory.add(
                JSONObject()
                    .put("step", 0)
                    .put("verified", code == "SUCCESS")
                    .put("note", if (code == "SUCCESS") "Launched ${init.text.orEmpty()}" else "Failed to launch ${init.text.orEmpty()}")
                    .put("action", init.type)
                    .put("result", code)
            )
            if (code != "SUCCESS") {
                return LoopResult.Failed("Couldn't open ${init.text.orEmpty()}")
            }
            return runLoop(previousAction = init, previousResult = code)
        }
        return runLoop(previousAction = null, previousResult = null)
    }

    private suspend fun tryExecutePrePlannedSteps(sessionId: String, goal: String): LoopResult? {
        val currentPkg = runCatching { observer()?.packageName.orEmpty() }.getOrDefault("")
        val planResp = runCatching { goalPlanner!!.invoke(AgentPlanRequest(sessionId, goal, currentPkg)) }.getOrNull()
        val plan = planResp?.plan.orEmpty()
        if (plan.isEmpty()) {
            logger("Plan empty; using reactive screen-read loop")
            return null
        }

        logger("Plan ready (${planResp?.source}) | steps=${plan.size} | ${planResp?.summary}")
        onStatusUpdate("Following plan (${plan.size} steps)")

        var lastAction: AgentAction? = null
        var lastResult: String? = null

        for ((idx, planned) in plan.withIndex()) {
            if (cancelled) return LoopResult.Cancelled
            if (!accessibilityReadyCheck()) return LoopResult.Failed(ACCESSIBILITY_OFF_MESSAGE)

            val stepNum = idx + 1
            val actionText = when {
                planned.type.equals("CLICK_TEXT", ignoreCase = true) && planned.matchTexts.isNotEmpty() ->
                    planned.matchTexts.joinToString("||")
                planned.type.equals("TYPE_TEXT", ignoreCase = true) -> planned.text
                else -> planned.text
            }
            val action = AgentAction(
                type = planned.type,
                text = actionText,
                direction = planned.direction,
                waitMs = planned.waitMs
            )

            // Hard safety gate before clicking any planned financial/destructive label
            val emptySnap = AgentScreenSnapshot("", "", "", emptyList())
            val safetyHit = SafetyGuard.getAgentActionSafetyHit(action, emptySnap)
            if (safetyHit != null) {
                pausedAction = action
                pausedScreenHash = "plan_step_$stepNum"
                savedStepNumber = stepNum
                return LoopResult.ConfirmRequired(action, "Confirm '$safetyHit'?")
            }

            onStatusUpdate(planned.note.ifBlank { "Plan $stepNum/${plan.size}: ${action.shortLabel()}" })
            val execCode = performer(action)
            if (cancelled || execCode == "AWAITING_USER_CHOICE") return LoopResult.Cancelled

            // Optional popup dismissal that found no popup -> skip immediately with zero delay
            if (planned.optional && (execCode == "NO_POPUP" || execCode == "NODE_NOT_FOUND")) {
                logger("Plan $stepNum/${plan.size} | ${action.type} | skipped ($execCode)")
                onStepLogged(stepNum, action, execCode, true, "Optional step skipped", "PLAN_SKIP")
                continue
            }

            if (action.type.equals("OPEN_APP", ignoreCase = true) && execCode == "SUCCESS") {
                waitForLaunchedAppScreen()
            } else if (execCode == "SUCCESS") {
                delayFn(planned.waitMs.coerceIn(250L, 4000L))
            }
            if (cancelled) return LoopResult.Cancelled

            logger("Plan $stepNum/${plan.size} | ${action.type} | result=$execCode")
            onStepLogged(stepNum, action, execCode, execCode == "SUCCESS", planned.note.ifBlank { "Planned step" }, if (execCode == "SUCCESS") "PLAN_OK" else "PLAN_FALLBACK")
            savedHistory.add(
                JSONObject()
                    .put("step", stepNum)
                    .put("verified", execCode == "SUCCESS")
                    .put("note", (if (execCode == "SUCCESS") "Planned ok: " else "Planned failed: ") + planned.note.take(50))
                    .put("action", action.type)
                    .put("result", execCode)
            )

            lastAction = action
            lastResult = execCode

            // On any non-optional failure, immediately fall back to live screen-reading LLM loop!
            if (execCode != "SUCCESS") {
                logger("Plan step $stepNum failed ($execCode) -> falling back to screen-read loop")
                onStatusUpdate("Reading screen to recover...")
                savedStepNumber = stepNum + 1
                // Resume reactive loop directly with failure context (returns LoopResult)
                return runLoop(previousAction = lastAction, previousResult = lastResult)
            }
        }

        // All planned steps executed cleanly!
        onStatusUpdate("Done")
        return LoopResult.Done(if (planResp?.summary.isNullOrBlank()) "Done" else "Done")
    }

    /** Executes the paused financial/destructive action after explicit user confirmation, then continues. */
    suspend fun resumeAfterConfirm(): LoopResult {
        val action = pausedAction ?: return LoopResult.Failed("Nothing to confirm")
        pausedAction = null
        cancelled = false

        onStatusUpdate("Step $savedStepNumber: ${action.shortLabel()}")
        val execCode = performer(action)
        if (cancelled) return LoopResult.Cancelled

        val afterScreen = if (action.type.equals("OPEN_APP", ignoreCase = true) && execCode == "SUCCESS") {
            waitForLaunchedAppScreen()
        } else {
            delayFn(action.waitMs.coerceIn(300L, 4000L))
            if (cancelled) return LoopResult.Cancelled
            observeWithEmptyRetry()
        }

        val effectiveResult = if (execCode == "SUCCESS" && afterScreen != null && afterScreen.screenHash == pausedScreenHash) {
            unchangedStreak++
            "SCREEN_UNCHANGED"
        } else {
            if (execCode == "SUCCESS") unchangedStreak = 0
            execCode
        }
        savedStepNumber++
        return runLoop(previousAction = action, previousResult = effectiveResult)
    }

    private fun isLauncherPackage(pkg: String): Boolean {
        val low = pkg.lowercase()
        return low.contains("launcher") || low.contains("quickstep") || low.contains("trebuchet")
    }

    /**
     * Patient app-launch wait: polls every 350ms (up to 7000ms) until foreground package leaves
     * ownPackageName AND the launcher AND >=4 meaningful nodes render (avoids splash/launcher race!).
     */
    private suspend fun waitForLaunchedAppScreen(): AgentScreenSnapshot? {
        var elapsed = 0L
        var latest: AgentScreenSnapshot? = null
        while (!cancelled && elapsed < OPEN_APP_POLL_TIMEOUT_MS) {
            delayFn(OPEN_APP_POLL_INTERVAL_MS)
            elapsed += OPEN_APP_POLL_INTERVAL_MS
            if (cancelled) return null
            val snap = observer()
            latest = snap
            if (snap != null &&
                snap.packageName.isNotBlank() &&
                snap.packageName != ownPackageName &&
                !isLauncherPackage(snap.packageName) &&
                snap.nodes.size >= MIN_READY_NODES &&
                !isLikelySplashScreen(snap)
            ) {
                return snap
            }
        }
        return latest
    }

    private fun isLikelySplashScreen(snap: AgentScreenSnapshot): Boolean {
        if (snap.nodes.size <= 2) return true
        val texts = snap.nodes.mapNotNull { it.text.trim().lowercase().ifEmpty { null } }
        return texts.size == 1 && (texts[0].contains("loading") || texts[0].contains("please wait"))
    }

    /**
     * Simultaneous observe/wait optimization: polls every 250ms and returns immediately the moment
     * the screen changes (with a tiny 180ms settle delay), instead of always sleeping the full wait_ms.
     */
    private suspend fun waitForScreenChangeOrTimeout(prevHash: String, maxWaitMs: Long): AgentScreenSnapshot? {
        val cappedWait = maxWaitMs.coerceIn(500L, 4000L)
        var elapsed = 0L
        var latest: AgentScreenSnapshot? = null
        while (!cancelled && elapsed < cappedWait) {
            delayFn(CHANGE_POLL_INTERVAL_MS)
            elapsed += CHANGE_POLL_INTERVAL_MS
            if (cancelled) return latest
            val snap = observer()
            latest = snap
            if (snap != null && snap.nodes.isNotEmpty() && snap.screenHash != prevHash) {
                // Brief settle tick so animations/dropdown rows finish rendering
                delayFn(SETTLE_DELAY_MS)
                return observer() ?: snap
            }
        }
        return latest ?: observeWithEmptyRetry()
    }

    /** Never sends an empty node list without retrying once after 600ms. */
    private suspend fun observeWithEmptyRetry(): AgentScreenSnapshot? {
        val first = observer()
        if (first != null && first.nodes.isNotEmpty()) return first
        delayFn(EMPTY_SCREEN_RETRY_MS)
        if (cancelled) return first
        return observer() ?: first
    }

    private suspend fun runLoop(
        previousAction: AgentAction?,
        previousResult: String?
    ): LoopResult {
        var prevAction = previousAction
        var prevResult = previousResult

        while (!cancelled) {
            if (!accessibilityReadyCheck()) {
                logger("Step $savedStepNumber | pkg= | nodes=0 | action=ABORT | result=ACCESSIBILITY_OFF | backend_ms=0")
                return LoopResult.Failed(ACCESSIBILITY_OFF_MESSAGE)
            }
            if (unchangedStreak >= maxUnchangedStreak) {
                return LoopResult.Stuck(STUCK_MESSAGE)
            }
            if (savedStepNumber > maxSteps) {
                return LoopResult.Stuck(STUCK_MESSAGE)
            }

            val observed = observeWithEmptyRetry()
            if (savedStepNumber > 1 && (observed == null || observed.nodes.isEmpty())) {
                logger("Step $savedStepNumber | pkg=${observed?.packageName.orEmpty()} | nodes=0 | action=ABORT | result=EMPTY_SCREEN | backend_ms=0")
                val msg = if (!accessibilityReadyCheck()) ACCESSIBILITY_OFF_MESSAGE else SCREEN_UNREADABLE_MESSAGE
                return LoopResult.Failed(msg)
            }
            val screen = observed ?: AgentScreenSnapshot(
                packageName = "",
                activityName = "",
                screenHash = "empty_${savedStepNumber}",
                nodes = emptyList()
            )
            if (cancelled) return LoopResult.Cancelled

            val request = AgentStepRequest(
                sessionId = savedSessionId,
                goal = savedGoal,
                hypotheses = savedHypotheses,
                installedApps = if (savedStepNumber <= 2) runCatching { installedAppsProvider().take(60) }.getOrDefault(emptyList()) else emptyList(),
                recentTurns = if (savedStepNumber <= 2) runCatching { ShortTermMemory.getRecentTurnSummaries(5) }.getOrDefault(emptyList()) else emptyList(),
                stepNumber = savedStepNumber,
                currentScreen = screen,
                previousAction = prevAction,
                previousActionResult = prevResult,
                stepHistory = savedHistory.takeLast(5),
                isRetry = isRetryAttempt
            )

            val backendStartMs = System.currentTimeMillis()
            val response = try {
                planner(request)
            } catch (e: Exception) {
                logger("Step $savedStepNumber | pkg=${screen.packageName} | nodes=${screen.nodes.size} | action=PLAN_ERROR | result=${e.message} | backend_ms=${System.currentTimeMillis() - backendStartMs}")
                return LoopResult.Failed(e.message ?: "Agent error")
            }
            val backendMs = System.currentTimeMillis() - backendStartMs
            if (cancelled) return LoopResult.Cancelled

            val action = response.nextAction
            logger("Step $savedStepNumber | pkg=${screen.packageName} | nodes=${screen.nodes.size} | action=${action?.type ?: response.status} | result=${prevResult ?: "INIT"} | backend_ms=$backendMs")

            onStepLogged(
                savedStepNumber,
                action,
                prevResult,
                response.previousStepVerified,
                response.verificationNote,
                response.status
            )

            savedHistory.add(
                JSONObject()
                    .put("step", savedStepNumber)
                    .put("verified", response.previousStepVerified)
                    .put("note", response.verificationNote.take(80))
                    .put("action", action?.type ?: "NONE")
                    .put("result", prevResult ?: "")
            )

            when (response.status) {
                "DONE" -> {
                    onStatusUpdate("Done")
                    return LoopResult.Done(response.ttsReply?.ifBlank { "Task done" } ?: "Task done")
                }
                "FAILED" -> return LoopResult.Failed(response.ttsReply?.ifBlank { STUCK_MESSAGE } ?: STUCK_MESSAGE)
                "ASK_USER" -> {
                    pausedForUserInput = true
                    return LoopResult.AskUser(response.userPrompt ?: response.ttsReply ?: "Need your input")
                }
                "CONFIRM_REQUIRED" -> {
                    val prompt = response.userPrompt ?: response.ttsReply ?: "Confirm this action?"
                    if (action != null) {
                        pausedAction = action
                        pausedScreenHash = screen.screenHash
                        return LoopResult.ConfirmRequired(action, prompt)
                    }
                    return LoopResult.AskUser(prompt)
                }
            }

            if (action == null) {
                return LoopResult.Failed("No action returned")
            }

            val safetyHit = SafetyGuard.getAgentActionSafetyHit(action, screen)
            if (safetyHit != null) {
                pausedAction = action
                pausedScreenHash = screen.screenHash
                return LoopResult.ConfirmRequired(action, "Confirm '$safetyHit'?")
            }

            val statusLabel = if (action.type.equals("OPEN_APP", ignoreCase = true)) {
                action.shortLabel()
            } else {
                "Step $savedStepNumber: ${action.shortLabel()}"
            }
            onStatusUpdate(statusLabel)

            val execCode = performer(action)
            if (cancelled || execCode == "AWAITING_USER_CHOICE") return LoopResult.Cancelled

            var nextScreen = if (action.type.equals("OPEN_APP", ignoreCase = true) && execCode == "SUCCESS") {
                waitForLaunchedAppScreen()
            } else if (action.type.equals("WAIT", ignoreCase = true)) {
                delayFn(action.waitMs.coerceIn(600L, 4000L))
                if (cancelled) return LoopResult.Cancelled
                observeWithEmptyRetry()
            } else {
                waitForScreenChangeOrTimeout(screen.screenHash, maxOf(action.waitMs, 1400L))
            }
            if (cancelled) return LoopResult.Cancelled

            // Auto-recover from silent ACTION_CLICK false-positives (Blinkit ADD / Uber Where to / Gmail chips):
            // if CLICK_NODE reported SUCCESS but screen didn't change, immediately try coordinate tap once!
            if (execCode == "SUCCESS" &&
                action.type.equals("CLICK_NODE", ignoreCase = true) &&
                action.bounds != null && action.bounds.size == 4 &&
                nextScreen != null && nextScreen.screenHash == screen.screenHash
            ) {
                logger("CLICK_NODE left screen unchanged; auto-trying TAP_COORDS fallback")
                performer(AgentAction(type = "TAP_COORDS", targetNodeId = action.targetNodeId, bounds = action.bounds, text = action.text, waitMs = 1000L))
                nextScreen = waitForScreenChangeOrTimeout(screen.screenHash, 1200L)
            }

            val nextResult = when {
                execCode == "SCREEN_DRIFTED" -> {
                    unchangedStreak = 0
                    "SCREEN_DRIFTED"
                }
                execCode != "SUCCESS" -> {
                    if (execCode == "SCREEN_UNCHANGED") unchangedStreak++ else unchangedStreak = 0
                    execCode
                }
                nextScreen != null && nextScreen.screenHash == screen.screenHash && action.type != "OPEN_APP" && action.type != "WAIT" -> {
                    unchangedStreak++
                    "SCREEN_UNCHANGED"
                }
                else -> {
                    unchangedStreak = 0
                    if (action.type != "OPEN_APP" && action.type != "WAIT" && savedStepNumber >= 2) {
                        madeProgress = true
                    }
                    "SUCCESS"
                }
            }

            prevAction = action
            prevResult = nextResult
            savedStepNumber++
        }
        return LoopResult.Cancelled
    }

    companion object {
        const val LOG_TAG = "AgentLoop"
        const val MAX_STEPS = 18
        const val MAX_RETRIES = 1
        const val MAX_UNCHANGED_STREAK = 4
        const val RETRY_HOME_SETTLE_MS = 600L
        const val OPEN_APP_POLL_INTERVAL_MS = 350L
        const val OPEN_APP_POLL_TIMEOUT_MS = 7000L
        const val CHANGE_POLL_INTERVAL_MS = 300L
        const val SETTLE_DELAY_MS = 180L
        const val EMPTY_SCREEN_RETRY_MS = 600L
        const val MIN_READY_NODES = 4
        const val DEFAULT_OWN_PACKAGE = "com.example.my_app"
        const val STUCK_MESSAGE = "I got stuck on this screen"
        const val ACCESSIBILITY_OFF_MESSAGE = "Enable Accessibility Service"
        const val SCREEN_UNREADABLE_MESSAGE = "Screen unreadable"
    }
}
