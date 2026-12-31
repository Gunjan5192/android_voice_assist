package com.example.my_app

import kotlinx.coroutines.delay

/**
 * Sequential coroutine task runner for compound 2–5 step voice commands.
 * - Executes steps strictly in order: steps[0] -> optional waitMs -> steps[1] -> ...
 * - Pauses cleanly if a step requires user input (contact disambiguation or confirmation),
 *   retaining remaining pendingSteps so execution resumes seamlessly once the user responds.
 * - Clears the entire queue immediately on cancel().
 */
class TaskQueueRunner(
    private val delayFn: suspend (Long) -> Unit = { ms -> delay(ms) }
) {
    sealed class StepOutcome {
        data class Completed(
            val defaultWaitMs: Long = 0L,
            val requiresScreenCheck: Boolean = false
        ) : StepOutcome()
        data object PausedForUser : StepOutcome()
        data class Failed(val reason: String) : StepOutcome()
    }

    sealed class RunResult {
        data object Finished : RunResult()
        data object Paused : RunResult()
        data object Cancelled : RunResult()
        data class Failed(val reason: String) : RunResult()
    }

    private val queue = ArrayDeque<ActionStep>()
    @Volatile
    private var cancelled = false

    @Synchronized
    fun pendingSteps(): List<ActionStep> = queue.toList()

    @Synchronized
    fun hasPending(): Boolean = queue.isNotEmpty()

    @Synchronized
    fun clear() {
        cancelled = true
        queue.clear()
    }

    @Synchronized
    fun replaceQueue(steps: List<ActionStep>) {
        cancelled = false
        queue.clear()
        steps.forEach { queue.addLast(it) }
    }

    suspend fun runAll(
        steps: List<ActionStep>,
        executor: suspend (ActionStep) -> StepOutcome
    ): RunResult {
        replaceQueue(steps)
        return drainQueue(executor)
    }

    suspend fun resume(
        executor: suspend (ActionStep) -> StepOutcome
    ): RunResult {
        synchronized(this) {
            if (queue.isEmpty()) return RunResult.Finished
            cancelled = false
        }
        return drainQueue(executor)
    }

    private suspend fun drainQueue(
        executor: suspend (ActionStep) -> StepOutcome
    ): RunResult {
        while (true) {
            val next = synchronized(this) {
                if (cancelled) return RunResult.Cancelled
                queue.removeFirstOrNull()
            } ?: return RunResult.Finished

            when (val outcome = executor(next)) {
                is StepOutcome.PausedForUser -> return RunResult.Paused
                is StepOutcome.Failed -> {
                    synchronized(this) { queue.clear() }
                    return RunResult.Failed(outcome.reason)
                }
                is StepOutcome.Completed -> {
                    val waitMs = maxOf(next.waitMs ?: 0L, outcome.defaultWaitMs)
                    val stillMore = synchronized(this) { !cancelled && queue.isNotEmpty() }
                    if (stillMore && waitMs > 0L) {
                        delayFn(waitMs)
                    }
                    if (cancelled) return RunResult.Cancelled
                }
            }
        }
    }
}
