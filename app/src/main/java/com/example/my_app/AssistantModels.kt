package com.example.my_app

import org.json.JSONObject

enum class RiskLevel(val severity: Int) {
    SAFE(0),
    CONFIRM_REQUIRED(1),
    BLOCKED(2);

    companion object {
        fun fromString(raw: String?): RiskLevel = when (raw?.uppercase()) {
            "BLOCKED" -> BLOCKED
            "CONFIRM_REQUIRED" -> CONFIRM_REQUIRED
            else -> SAFE
        }

        fun strictest(a: RiskLevel, b: RiskLevel): RiskLevel =
            if (a.severity >= b.severity) a else b
    }
}

data class AssistantResponse(
    val actionId: String?,
    val intent: String,
    val params: JSONObject,
    val riskLevel: RiskLevel,
    val requiresConfirmation: Boolean,
    val missingSlots: List<String>,
    val ttsReply: String
)

data class PendingAction(
    val actionId: String,
    val intent: String,
    val paramsJson: String,
    val riskLevel: RiskLevel,
    val summary: String,
    val expiresAtMs: Long,
    val used: Boolean = false
)

data class SlotDraft(
    val intent: String,
    val paramsJson: String,
    val missingSlots: List<String>
)

data class ExecutionResult(
    val success: Boolean,
    val message: String? = null,
    val awaitingAccessibility: Boolean = false
)

data class AuditEntry(
    val timestamp: String,
    val actionId: String?,
    val intent: String,
    val riskLevel: String,
    val status: String,
    val detail: String
)
