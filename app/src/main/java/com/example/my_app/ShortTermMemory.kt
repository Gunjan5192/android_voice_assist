package com.example.my_app

/**
 * Shared process-wide short-term conversational & task memory (5-minute TTL, last 8 turns).
 *
 * Shared across FloatingBubbleService, MainActivity, VoiceTriggerActivity, and AgentLoopRunner
 * so follow-ups like:
 *   "Call Raj" -> "Found 5 contacts. Which one?" -> "first one" / "pehla wala"
 *   "Write email to Raj" -> "type hello"
 * never lose context even across UI/service handoffs or inside multi-tool agent chains.
 */
object ShortTermMemory {

    const val DEFAULT_TTL_MS = 300_000L // 5 minutes
    const val MAX_TURNS = 8

    data class MemoryTurn(
        val userText: String,
        val assistantSummary: String,
        val intent: String,
        val timestampMs: Long
    )

    data class DisambiguationState(
        val intent: String,
        val baseParamsJson: String,
        val candidates: List<ContactCandidate>,
        val timestampMs: Long
    )

    @Volatile
    private var clockMs: () -> Long = { System.currentTimeMillis() }

    @Volatile
    private var ttlMs: Long = DEFAULT_TTL_MS

    private val turns = ArrayDeque<MemoryTurn>()
    private var pendingDisambiguation: DisambiguationState? = null
    private var lastApp: String? = null
    private var lastGoal: String? = null
    private var lastRecipient: String? = null
    private var lastUpdatedMs: Long = 0L

    /** Allows deterministic clock injection in JVM unit tests. */
    @Synchronized
    fun configureForTest(customClock: () -> Long = { System.currentTimeMillis() }, customTtlMs: Long = DEFAULT_TTL_MS) {
        clockMs = customClock
        ttlMs = customTtlMs
    }

    @Synchronized
    private fun purgeIfExpired() {
        val now = clockMs()
        if (lastUpdatedMs > 0L && (now - lastUpdatedMs) > ttlMs) {
            turns.clear()
            lastApp = null
            lastGoal = null
            lastRecipient = null
        }
        val d = pendingDisambiguation
        if (d != null && (now - d.timestampMs) > ttlMs) {
            pendingDisambiguation = null
        }
    }

    @Synchronized
    fun recordTurn(
        userText: String,
        assistantSummary: String = "",
        intent: String = "",
        app: String? = null,
        goal: String? = null,
        recipient: String? = null
    ) {
        purgeIfExpired()
        val now = clockMs()
        if (turns.size >= MAX_TURNS) turns.removeFirst()
        turns.addLast(
            MemoryTurn(
                userText = userText.trim().take(160),
                assistantSummary = assistantSummary.trim().take(120),
                intent = intent.trim(),
                timestampMs = now
            )
        )
        if (!app.isNullOrBlank()) lastApp = app
        if (!goal.isNullOrBlank()) lastGoal = goal.take(200)
        if (!recipient.isNullOrBlank()) lastRecipient = recipient
        lastUpdatedMs = now
    }

    @Synchronized
    fun getRecentTurnSummaries(max: Int = 5): List<String> {
        purgeIfExpired()
        return turns.takeLast(max).map { t ->
            buildString {
                append("User: ").append(t.userText)
                if (t.intent.isNotBlank()) append(" [").append(t.intent).append(']')
                if (t.assistantSummary.isNotBlank()) append(" -> ").append(t.assistantSummary)
            }
        }
    }

    @Synchronized
    fun getLastApp(): String? {
        purgeIfExpired()
        return lastApp
    }

    @Synchronized
    fun getLastGoal(): String? {
        purgeIfExpired()
        return lastGoal
    }

    @Synchronized
    fun getLastRecipient(): String? {
        purgeIfExpired()
        return lastRecipient
    }

    @Synchronized
    fun setDisambiguation(intent: String, baseParamsJson: String, candidates: List<ContactCandidate>) {
        if (candidates.isEmpty()) {
            pendingDisambiguation = null
            return
        }
        val now = clockMs()
        pendingDisambiguation = DisambiguationState(
            intent = intent,
            baseParamsJson = baseParamsJson,
            candidates = candidates,
            timestampMs = now
        )
        lastUpdatedMs = now
        recordTurn(
            userText = "ambiguous contact ($intent)",
            assistantSummary = "Offered ${candidates.size} choices: ${candidates.take(5).joinToString(", ") { it.displayName }}",
            intent = intent
        )
    }

    @Synchronized
    fun peekDisambiguation(): DisambiguationState? {
        purgeIfExpired()
        return pendingDisambiguation
    }

    @Synchronized
    fun clearDisambiguation() {
        pendingDisambiguation = null
    }

    @Synchronized
    fun clearAll() {
        turns.clear()
        pendingDisambiguation = null
        lastApp = null
        lastGoal = null
        lastRecipient = null
        lastUpdatedMs = 0L
    }
}
