package com.example.my_app

import java.util.UUID

/**
 * Client-side defense-in-depth safety guard.
 * Enforces risk floor, sensitive-screen checks, single-use confirmation tokens (20s TTL),
 * package allowlisting, and voice command classification independent of the LLM.
 */
object SafetyGuard {

    const val PENDING_TIMEOUT_MS = 20_000L
    const val ACCESSIBILITY_ARM_TIMEOUT_MS = 15_000L

    /** Strictly allowlisted packages for AccessibilityService automation. */
    val ALLOWLISTED_ACCESSIBILITY_PACKAGES: Set<String> = setOf(
        "com.whatsapp"
    )

    private val CONFIRM_REQUIRED_INTENTS = setOf(
        "whatsapp_send",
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

    private val CANCEL_REGEX = Regex(
        """^\s*(cancel|stop|never\s*mind|abort|forget\s*it|no\s+thanks|don'?t\s+send|don'?t|nah|no)\s*[.!?]*\s*$""",
        RegexOption.IGNORE_CASE
    )

    private val CONFIRM_REGEX = Regex(
        """^\s*(yes|yep|yeah|send|send\s+it|confirm|go\s+ahead|do\s+it|call|place\s+it|create\s+it|okay\s+send|ok\s+send|ok|okay|sure|proceed)\s*[.!?]*\s*$""",
        RegexOption.IGNORE_CASE
    )

    private val EDIT_REGEX = Regex(
        """\b(change|edit|update|replace|instead|modify)\b""",
        RegexOption.IGNORE_CASE
    )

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
        summary: String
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
            used = false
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
