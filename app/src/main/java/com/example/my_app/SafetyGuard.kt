package com.example.my_app

import java.util.UUID

/**
 * Client-side defense-in-depth safety guard.
 * Enforces risk floor, sensitive-screen checks, single-use confirmation tokens (20s TTL),
 * package allowlisting (WhatsApp + WhatsApp Business), session TTL checks (5 min),
 * and voice command classification independent of the LLM.
 */
object SafetyGuard {

    const val PENDING_TIMEOUT_MS = 20_000L
    const val SESSION_TTL_MS = 300_000L // 5-minute multi-turn session TTL
    const val ACCESSIBILITY_ARM_TIMEOUT_MS = 3_500L // Abort safely if Send not found quickly
    const val YOUTUBE_AUTOPLAY_TIMEOUT_MS = 4_500L
    const val WHATSAPP_CALL_TIMEOUT_MS = 4_000L

    /** Strictly allowlisted packages for AccessibilityService automation. */
    val ALLOWLISTED_ACCESSIBILITY_PACKAGES: Set<String> = setOf(
        "com.whatsapp",
        "com.whatsapp.w4b"
    )

    private val CONFIRM_REQUIRED_INTENTS = setOf(
        "whatsapp_send",
        "WHATSAPP_AUDIO_CALL",
        "WHATSAPP_VIDEO_CALL",
        "send_sms",
        "call_contact",
        "create_calendar_event"
    )

    private val BLOCKED_INTENTS = setOf("blocked")

    val BLOCKED_SETTINGS = setOf(
        "security",
        "lockscreen",
        "biometric",
        "fingerprint",
        "privacy",
        "factory_reset",
        "reset",
        "developer",
        "accessibility",
        "device_admin",
        "passwords",
        "accounts"
    )

    private val SENSITIVE_TEXT_REGEX = Regex(
        """\b(upi|gpay|google\s*pay|phonepe|paytm|bhim|bank(ing)?|transfer\s+money|send\s+money|payment|netbanking|neft|imps|rtgs|cvv|otp|one[\s-]*time\s*password|verification\s*code|2fa|password\s*manager|1password|bitwarden|keepass|lastpass|keychain|factory\s*reset|wipe\s*(phone|device|data)|erase\s*all|uninstall|delete\s+(all\s+)?(files|photos|videos|app|data|messages|contacts)|format\s+(storage|sd\s*card|phone)|disable\s+(lock|pin|password|security))\b""",
        RegexOption.IGNORE_CASE
    )

    private val SENSITIVE_PACKAGE_TOKENS = listOf(
        "bank", "upi", "paytm", "phonepe", "gpay", "paisa", "wallet",
        "1password", "bitwarden", "keepass", "lastpass", "authenticator",
        "packageinstaller", "settings.security"
    )

    private val DESTRUCTIVE_CLICK_REGEX = Regex(
        """\b(confirm\s*ride|book\s*ride|book\s*now|request\s*uber|confirm\s*uber|pay\s*now|place\s*order|checkout|complete\s*payment|send\s*money|transfer|delete|uninstall|remove\s*account|send\s*message|^send$|^pay$|^book$)\b""",
        RegexOption.IGNORE_CASE
    )

    private val AGENT_FINANCIAL_DESTRUCTIVE_REGEX = Regex(
        """\b(pay|place\s*order|book|confirm\s*ride|buy|delete|send|transfer|checkout|request\s*uber)\b""",
        RegexOption.IGNORE_CASE
    )

    private val CANCEL_REGEX = Regex(
        """^\s*(cancel|stop|never\s*mind|abort|forget\s*it|no\s+thanks|don'?t\s+send|don'?t|nah|no|ruko|band\s+karo)\s*[.!?]*\s*$""",
        RegexOption.IGNORE_CASE
    )

    private val CONFIRM_REGEX = Regex(
        """^\s*(yes|yep|yeah|yes\s*,?\s*confirm|yes\s*,?\s*send(\s+it)?|send|send\s+it|confirm|go\s+ahead|do\s+it|call|place\s+it|create\s+it|okay\s+send|ok\s+send|ok|okay|sure|proceed|haan\s*kar\s*do|ha\s*kar\s*do|haan|kar\s*do)\s*[.!?]*\s*$""",
        RegexOption.IGNORE_CASE
    )

    private val EDIT_PREFIX_REGEX = Regex(
        """^\s*(?:actually\s*,?\s*)?(?:change|edit|make|update|replace)(?:\s+(?:the\s+)?(?:message|text|it|draft))?\s+(?:to|with)\s+(.+?)\s*[.!?]*$""",
        RegexOption.IGNORE_CASE
    )

    private val EDIT_REGEX = Regex(
        """\b(change|edit|update|replace|instead|modify)\b""",
        RegexOption.IGNORE_CASE
    )

    private val TIME_VALUE_REGEX = Regex("""^\d{1,2}(?::\d{2})?\s*(?:am|pm)?$""", RegexOption.IGNORE_CASE)
    private val TIME_IN_TEXT_REGEX = Regex("""\b(\d{1,2}(?::\d{2})?\s*(?:am|pm)?)\b""", RegexOption.IGNORE_CASE)

    private val DIRECT_SINGLE_MATCH_CALL_INTENTS = setOf(
        "call_contact",
        "dial_contact",
        "WHATSAPP_AUDIO_CALL",
        "WHATSAPP_VIDEO_CALL"
    )

    /** True when a call intent has resolved to exactly 1 contact and can dial immediately without confirmation. */
    fun canBypassConfirmationForSingleCall(intent: String, resolvedContactCount: Int): Boolean =
        intent in DIRECT_SINGLE_MATCH_CALL_INTENTS && resolvedContactCount == 1

    fun enforceRiskFloor(intent: String, serverRisk: RiskLevel): RiskLevel {
        val localFloor = when {
            intent in BLOCKED_INTENTS -> RiskLevel.BLOCKED
            intent in CONFIRM_REQUIRED_INTENTS -> RiskLevel.CONFIRM_REQUIRED
            else -> RiskLevel.SAFE
        }
        return RiskLevel.strictest(localFloor, serverRisk)
    }

    fun isCancelPhrase(text: String): Boolean = CANCEL_REGEX.matches(text)

    fun isConfirmPhrase(text: String): Boolean = CONFIRM_REGEX.matches(text)

    fun isEditPhrase(text: String): Boolean = EDIT_REGEX.containsMatchIn(text)

    fun extractEditValue(text: String): String? =
        EDIT_PREFIX_REGEX.matchEntire(text.trim())?.groupValues?.getOrNull(1)?.trim()?.trim('\'', '"')

    fun applySmartEdit(oldMessage: String, editValue: String): String {
        val clean = editValue.trim().trim('\'', '"')
        if (oldMessage.isNotBlank() && TIME_VALUE_REGEX.matches(clean) && TIME_IN_TEXT_REGEX.containsMatchIn(oldMessage)) {
            return TIME_IN_TEXT_REGEX.replaceFirst(oldMessage, clean)
        }
        return clean
    }

    fun isBlockedText(text: String): Boolean = SENSITIVE_TEXT_REGEX.containsMatchIn(text)

    fun isBlockedSetting(setting: String): Boolean = setting.lowercase().trim() in BLOCKED_SETTINGS

    fun isAccessibilityPackageAllowed(packageName: String?): Boolean =
        packageName != null && packageName in ALLOWLISTED_ACCESSIBILITY_PACKAGES

    fun isSensitivePackage(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        val lower = packageName.lowercase()
        return SENSITIVE_PACKAGE_TOKENS.any { lower.contains(it) }
    }

    fun isSensitiveScreenText(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        return Regex("""\b(otp|cvv|pin|enter\s+password|upi\s+pin|enter\s+mpin|bank\s+account)\b""", RegexOption.IGNORE_CASE)
            .containsMatchIn(text)
    }

    fun isDestructiveClickLabel(label: String?): Boolean {
        if (label.isNullOrBlank()) return false
        return DESTRUCTIVE_CLICK_REGEX.containsMatchIn(label.trim())
    }

    /**
     * Hard safety gate for AgentLoopRunner: returns the offending target label if clicking
     * this node touches financial or destructive actions (regardless of Gemini's status).
     */
    fun getAgentActionSafetyHit(action: AgentAction, screen: AgentScreenSnapshot): String? {
        if (action.type != "CLICK_NODE" && action.type != "TAP_COORDS") return null
        val node = action.targetNodeId?.let { id -> screen.nodes.firstOrNull { it.id == id } }
        val combined = listOfNotNull(
            action.text?.takeIf { it.isNotBlank() },
            node?.text?.takeIf { it.isNotBlank() },
            node?.desc?.takeIf { it.isNotBlank() }
        ).joinToString(" ").trim()
        return if (combined.isNotEmpty() && AGENT_FINANCIAL_DESTRUCTIVE_REGEX.containsMatchIn(combined)) {
            combined.take(48)
        } else null
    }

    fun newActionId(): String = UUID.randomUUID().toString()
}

/**
 * Thread-safe, single-use pending action store with a 20-second TTL.
 * Once consumed, cancelled, cleared, or expired, a token can never be replayed.
 */
class PendingActionStore(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val ttlMs: Long = SafetyGuard.PENDING_TIMEOUT_MS
) {
    private var current: PendingAction? = null

    @Synchronized
    fun stage(
        actionId: String?,
        intent: String,
        paramsJson: String,
        riskLevel: RiskLevel,
        summary: String,
        recipientName: String = "",
        phoneNumber: String = "",
        draftMessage: String = ""
    ): PendingAction {
        val now = clockMs()
        val id = actionId?.takeIf { it.isNotBlank() } ?: SafetyGuard.newActionId()
        val action = PendingAction(
            actionId = id,
            intent = intent,
            paramsJson = paramsJson,
            riskLevel = riskLevel,
            summary = summary,
            expiresAtMs = now + ttlMs,
            used = false,
            recipientName = recipientName,
            phoneNumber = phoneNumber,
            draftMessage = draftMessage
        )
        current = action
        return action
    }

    @Synchronized
    fun peekActive(): PendingAction? {
        val action = current ?: return null
        if (action.used || clockMs() >= action.expiresAtMs) {
            current = null
            return null
        }
        return action
    }

    @Synchronized
    fun remainingSeconds(): Int {
        val active = peekActive() ?: return 0
        val rem = active.expiresAtMs - clockMs()
        return if (rem <= 0L) 0 else ((rem + 999L) / 1000L).toInt()
    }

    @Synchronized
    fun consumeIfValid(actionId: String): PendingAction? {
        val action = current ?: return null
        val now = clockMs()
        if (action.used || now >= action.expiresAtMs || action.actionId != actionId) {
            if (now >= action.expiresAtMs || action.used) {
                current = null
            }
            return null
        }
        current = action.copy(used = true)
        current = null
        return action
    }

    @Synchronized
    fun clear(): PendingAction? {
        val old = current
        current = null
        return old
    }
}

/**
 * Lightweight client-side session memory tracker (5-minute TTL, last 5 turns).
 * Sent as `client_context` so a backend restart doesn't break an in-progress conversation,
 * and checked locally so stale memory never triggers destructive actions.
 */
class SessionMemoryTracker(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val ttlMs: Long = SafetyGuard.SESSION_TTL_MS,
    private val maxTurns: Int = 5
) {
    private val turns = ArrayDeque<String>()
    private var activeTask: ActiveTaskContext? = null

    @Synchronized
    fun recordTurn(userText: String, task: ActiveTaskContext?) {
        val now = clockMs()
        if (turns.size >= maxTurns) turns.removeFirst()
        turns.addLast(userText.take(120))
        if (task != null) {
            activeTask = task.copy(timestampMs = now)
        }
    }

    @Synchronized
    fun updateActiveTask(task: ActiveTaskContext?) {
        activeTask = task?.copy(timestampMs = clockMs())
    }

    @Synchronized
    fun getFreshContext(): ActiveTaskContext? {
        val task = activeTask ?: return null
        if (clockMs() - task.timestampMs > ttlMs) {
            activeTask = null
            turns.clear()
            return null
        }
        return task
    }

    @Synchronized
    fun isExpired(): Boolean {
        val task = activeTask ?: return false
        return if (clockMs() - task.timestampMs > ttlMs) {
            activeTask = null
            turns.clear()
            true
        } else {
            false
        }
    }

    @Synchronized
    fun recentTurns(): List<String> = turns.toList()

    @Synchronized
    fun clear() {
        activeTask = null
        turns.clear()
    }
}
