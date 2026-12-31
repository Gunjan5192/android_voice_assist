package com.example.my_app

import org.json.JSONArray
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

enum class BubbleState {
    IDLE,
    LISTENING,
    THINKING,
    AWAITING_CONFIRMATION,
    ERROR
}

enum class PermissionStatus {
    GRANTED,
    MISSING,
    RESTRICTED
}

data class ActionStep(
    val intent: String,
    val params: JSONObject,
    val waitMs: Long? = null,
    val requiresScreenCheck: Boolean = false
)

data class ScreenNodeSnapshot(
    val nodeId: Int,
    val text: String = "",
    val contentDesc: String = "",
    val viewId: String = "",
    val className: String = "",
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val scrollable: Boolean = false
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("nodeId", nodeId)
        if (text.isNotEmpty()) put("text", text)
        if (contentDesc.isNotEmpty()) put("contentDesc", contentDesc)
        if (viewId.isNotEmpty()) put("viewId", viewId)
        if (className.isNotEmpty()) put("className", className)
        if (clickable) put("clickable", true)
        if (editable) put("editable", true)
        if (scrollable) put("scrollable", true)
    }
}

data class ScreenSnapshot(
    val packageName: String,
    val nodes: List<ScreenNodeSnapshot>
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("packageName", packageName)
        val arr = JSONArray()
        nodes.forEach { arr.put(it.toJson()) }
        put("nodes", arr)
    }
}

data class AssistantResponse(
    val actionId: String?,
    val intent: String,
    val params: JSONObject,
    val steps: List<ActionStep> = emptyList(),
    val riskLevel: RiskLevel,
    val requiresConfirmation: Boolean,
    val missingSlots: List<String>,
    val ttsReply: String,
    val silentHandoff: Boolean = false,
    val continueAutonomous: Boolean = false,
    val matchedBy: String = "llm",
    val latencyMs: Long = 0L,
    val sessionExpired: Boolean = false,
    val activeTask: ActiveTaskContext? = null,
    val error: String? = null
)

data class PendingAction(
    val actionId: String,
    val intent: String,
    val paramsJson: String,
    val riskLevel: RiskLevel,
    val summary: String,
    val expiresAtMs: Long,
    val used: Boolean = false,
    val recipientName: String = "",
    val phoneNumber: String = "",
    val draftMessage: String = ""
)

data class SlotDraft(
    val intent: String,
    val paramsJson: String,
    val missingSlots: List<String>
)

data class ActiveTaskContext(
    val lastIntent: String,
    val lastRecipient: String? = null,
    val lastPhone: String? = null,
    val lastDraftMessage: String? = null,
    val lastApp: String? = null,
    val pendingChoices: List<ContactCandidate> = emptyList(),
    val pendingChoiceIntent: String? = null,
    val timestampMs: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("last_intent", lastIntent)
        if (!lastRecipient.isNullOrBlank()) put("last_recipient", lastRecipient)
        if (!lastPhone.isNullOrBlank()) put("last_phone", lastPhone)
        if (!lastDraftMessage.isNullOrBlank()) put("last_draft_message", lastDraftMessage)
        if (!lastApp.isNullOrBlank()) put("last_app", lastApp)
        if (!pendingChoiceIntent.isNullOrBlank()) put("pending_choice_intent", pendingChoiceIntent)
        if (pendingChoices.isNotEmpty()) {
            val arr = JSONArray()
            pendingChoices.forEach { c ->
                arr.put(
                    JSONObject()
                        .put("display_name", c.displayName)
                        .put("phone_number", c.rawNumber)
                        .put("e164_number", c.e164Number)
                )
            }
            put("pending_choices", arr)
        }
        put("timestamp", timestampMs / 1000.0)
    }

    companion object {
        fun fromJson(obj: JSONObject?): ActiveTaskContext? {
            if (obj == null) return null
            val intent = obj.optString("last_intent").trim()
            if (intent.isBlank()) return null
            val rawTs = obj.optDouble("timestamp", 0.0)
            val tsMs = when {
                rawTs <= 0.0 -> System.currentTimeMillis()
                rawTs > 10_000_000_000.0 -> rawTs.toLong()
                else -> (rawTs * 1000.0).toLong()
            }
            return ActiveTaskContext(
                lastIntent = intent,
                lastRecipient = obj.optString("last_recipient").ifBlank { null },
                lastPhone = obj.optString("last_phone").ifBlank { null },
                lastDraftMessage = obj.optString("last_draft_message").ifBlank { null },
                lastApp = obj.optString("last_app").ifBlank { null },
                timestampMs = tsMs
            )
        }
    }
}

data class ContactCandidate(
    val displayName: String,
    val rawNumber: String,
    val e164Number: String,
    val whatsappDigits: String
)

data class ExecutionResult(
    val success: Boolean,
    val message: String? = null,
    val awaitingAccessibility: Boolean = false,
    val shouldRecheckScreenAfterMs: Long = 0L
)

data class AuditEntry(
    val timestamp: String,
    val actionId: String?,
    val intent: String,
    val riskLevel: String,
    val status: String,
    val detail: String,
    val latencyMs: Long? = null
)

data class BackendHealth(
    val reachable: Boolean,
    val provider: String = "",
    val apiKeyLoaded: Boolean = false,
    val model: String = "",
    val latencyMs: Long = 0L,
    val error: String? = null
)
