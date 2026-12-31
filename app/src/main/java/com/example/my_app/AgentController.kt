package com.example.my_app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Process-level singleton owning the persistent CoroutineScope for autonomous agent loops.
 * Ensures OPEN_APP backgrounding MainActivity (or any UI lifecycle change) never cancels
 * an in-flight Observe -> Plan -> Act -> Verify loop.
 */
object AgentController {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var activeRunner: AgentLoopRunner? = null
    @Volatile
    private var activeJob: Job? = null

    fun hasPausedAction(): Boolean = activeRunner?.hasPausedAction() == true
    fun hasPendingQuestion(): Boolean = activeRunner?.hasPendingQuestion() == true

    fun isRunning(): Boolean = activeJob?.isActive == true

    fun start(
        runner: AgentLoopRunner,
        sessionId: String,
        goal: String,
        initialAction: AgentAction? = null,
        hypotheses: List<String> = emptyList(),
        onResult: (AgentLoopRunner.LoopResult) -> Unit
    ) {
        cancel()
        activeRunner = runner
        activeJob = scope.launch {
            val result = runner.start(sessionId, goal, initialAction, hypotheses)
            val keepAlive = result is AgentLoopRunner.LoopResult.ConfirmRequired || result is AgentLoopRunner.LoopResult.AskUser
            if (!keepAlive && activeRunner === runner) {
                activeRunner = null
            }
            onResult(result)
        }
    }

    fun resumeWithUserAnswer(answer: String, onResult: (AgentLoopRunner.LoopResult) -> Unit) {
        val runner = activeRunner ?: run {
            onResult(AgentLoopRunner.LoopResult.Failed("No active question"))
            return
        }
        activeJob?.cancel()
        activeJob = scope.launch {
            val result = runner.resumeWithUserAnswer(answer)
            val keepAlive = result is AgentLoopRunner.LoopResult.ConfirmRequired || result is AgentLoopRunner.LoopResult.AskUser
            if (!keepAlive && activeRunner === runner) {
                activeRunner = null
            }
            onResult(result)
        }
    }

    fun resumeAfterConfirm(onResult: (AgentLoopRunner.LoopResult) -> Unit) {
        val runner = activeRunner ?: run {
            onResult(AgentLoopRunner.LoopResult.Failed("Nothing to confirm"))
            return
        }
        activeJob?.cancel()
        activeJob = scope.launch {
            val result = runner.resumeAfterConfirm()
            val keepAlive = result is AgentLoopRunner.LoopResult.ConfirmRequired || result is AgentLoopRunner.LoopResult.AskUser
            if (!keepAlive && activeRunner === runner) {
                activeRunner = null
            }
            onResult(result)
        }
    }

    fun cancel() {
        activeRunner?.cancel()
        activeRunner = null
        activeJob?.cancel()
        activeJob = null
    }
}
