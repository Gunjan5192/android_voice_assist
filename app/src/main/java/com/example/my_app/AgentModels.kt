package com.example.my_app

import org.json.JSONArray
import org.json.JSONObject

data class AgentUiNode(
    val id: Int,
    val text: String = "",
    val desc: String = "",
    val hint: String = "",
    val fieldLabel: String = "",
    val role: String = "",
    val viewId: String = "",
    val cls: String = "",
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val focused: Boolean = false,
    val selected: Boolean = false,
    val scrollable: Boolean = false,
    val isCloseButton: Boolean = false,
    val bounds: List<Int> = emptyList()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        if (text.isNotEmpty()) put("text", text)
        if (desc.isNotEmpty()) put("desc", desc)
        if (hint.isNotEmpty()) put("hint", hint)
        if (fieldLabel.isNotEmpty()) put("field_label", fieldLabel)
        if (role.isNotEmpty()) put("role", role)
        if (viewId.isNotEmpty()) put("viewId", viewId)
        if (cls.isNotEmpty()) put("cls", cls)
        if (clickable) put("clickable", true)
        if (editable) put("editable", true)
        if (focused) put("focused", true)
        if (selected) put("selected", true)
        if (scrollable) put("scrollable", true)
        if (isCloseButton) put("is_close_button", true)
        if (bounds.size == 4) {
            val arr = JSONArray()
            bounds.forEach { arr.put(it) }
            put("bounds", arr)
        }
    }
}

data class PlannedStep(
    val type: String,
    val text: String? = null,
    val matchTexts: List<String> = emptyList(),
    val optional: Boolean = false,
    val direction: String? = null,
    val waitMs: Long = 900L,
    val note: String = ""
) {
    companion object {
        fun fromJson(obj: JSONObject?): PlannedStep? {
            if (obj == null) return null
            val type = obj.optString("type").trim()
            if (type.isBlank()) return null
            val matches = mutableListOf<String>()
            val arr = obj.optJSONArray("match_texts")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val s = arr.optString(i).trim()
                    if (s.isNotEmpty()) matches.add(s)
                }
            }
            val text = if (obj.has("text") && !obj.isNull("text")) obj.optString("text").ifBlank { null } else null
            val dir = if (obj.has("direction") && !obj.isNull("direction")) obj.optString("direction").ifBlank { null } else null
            return PlannedStep(
                type = type,
                text = text,
                matchTexts = matches,
                optional = obj.optBoolean("optional", false),
                direction = dir,
                waitMs = obj.optLong("wait_ms", 900L).coerceIn(250L, 4000L),
                note = obj.optString("note", "")
            )
        }
    }
}

data class AgentPlanRequest(
    val sessionId: String,
    val goal: String,
    val currentPackage: String = ""
) {
    fun toJson(): JSONObject = JSONObject()
        .put("session_id", sessionId)
        .put("goal", goal)
        .put("current_package", currentPackage)
}

data class AgentPlanResponse(
    val plan: List<PlannedStep>,
    val source: String,
    val summary: String
) {
    companion object {
        fun fromJson(obj: JSONObject): AgentPlanResponse {
            val steps = mutableListOf<PlannedStep>()
            val arr = obj.optJSONArray("plan")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    PlannedStep.fromJson(arr.optJSONObject(i))?.let { steps.add(it) }
                }
            }
            return AgentPlanResponse(
                plan = steps,
                source = obj.optString("source", "llm"),
                summary = obj.optString("summary", "")
            )
        }
    }
}

data class AgentScreenSnapshot(
    val packageName: String,
    val activityName: String = "",
    val screenHash: String,
    val nodes: List<AgentUiNode>
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("package_name", packageName)
        put("activity_name", activityName)
        put("screen_hash", screenHash)
        val arr = JSONArray()
        nodes.forEach { arr.put(it.toJson()) }
        put("nodes", arr)
    }
}

data class AgentAction(
    val type: String,
    val targetNodeId: Int? = null,
    val bounds: List<Int>? = null,
    val text: String? = null,
    val direction: String? = null,
    val waitMs: Long = 900L
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("type", type)
        if (targetNodeId != null) put("target_node_id", targetNodeId)
        if (bounds != null && bounds.size == 4) {
            val arr = JSONArray()
            bounds.forEach { arr.put(it) }
            put("bounds", arr)
        }
        if (!text.isNullOrEmpty()) put("text", text)
        if (!direction.isNullOrEmpty()) put("direction", direction)
        put("wait_ms", waitMs)
    }

    fun shortLabel(): String = when (type) {
        "OPEN_APP" -> "Opening ${text.orEmpty()}"
        "CLICK_NODE" -> "Tapping ${text?.take(18)?.ifBlank { "item" } ?: "item"}"
        "CLICK_TEXT" -> "Tapping ${text?.take(18)?.ifBlank { "item" } ?: "item"}"
        "DISMISS_POPUP" -> "Closing popup"
        "TAP_COORDS" -> "Tapping screen"
        "TYPE_TEXT" -> "Typing \"${text.orEmpty().take(16)}\""
        "PRESS_ENTER" -> "Searching"
        "SCROLL" -> "Scrolling ${direction?.lowercase() ?: "down"}"
        "PRESS_BACK" -> "Going back"
        "PRESS_HOME" -> "Going home"
        "WAIT" -> "Waiting"
        "CALL_CONTACT" -> "Calling ${text.orEmpty().take(18)}"
        "WHATSAPP_AUDIO_CALL" -> "WhatsApp calling ${text.orEmpty().take(16)}"
        "WHATSAPP_VIDEO_CALL" -> "Video calling ${text.orEmpty().take(16)}"
        "PLAY_MEDIA" -> "Playing ${text.orEmpty().take(18)}"
        "TOGGLE_FLASHLIGHT" -> "Flashlight ${text.orEmpty()}"
        "ADJUST_VOLUME" -> "Volume ${text.orEmpty()}"
        "OPEN_SETTINGS" -> "Opening ${text.orEmpty()} settings"
        "MAPS_NAVIGATE" -> "Navigating to ${text.orEmpty().take(16)}"
        "WEB_SEARCH" -> "Searching ${text.orEmpty().take(16)}"
        else -> type
    }

    companion object {
        fun fromJson(obj: JSONObject?): AgentAction? {
            if (obj == null) return null
            val type = obj.optString("type").trim()
            if (type.isBlank()) return null
            val boundsArr = obj.optJSONArray("bounds")
            val bounds = if (boundsArr != null && boundsArr.length() == 4) {
                listOf(boundsArr.optInt(0), boundsArr.optInt(1), boundsArr.optInt(2), boundsArr.optInt(3))
            } else null
            val nodeId = if (obj.has("target_node_id") && !obj.isNull("target_node_id")) {
                obj.optInt("target_node_id")
            } else null
            val text = if (obj.has("text") && !obj.isNull("text")) obj.optString("text").ifBlank { null } else null
            val direction = if (obj.has("direction") && !obj.isNull("direction")) obj.optString("direction").ifBlank { null } else null
            val waitMs = obj.optLong("wait_ms", 900L).coerceIn(300L, 4000L)
            return AgentAction(
                type = type,
                targetNodeId = nodeId,
                bounds = bounds,
                text = text,
                direction = direction,
                waitMs = waitMs
            )
        }
    }
}

data class AgentStepRequest(
    val sessionId: String,
    val goal: String,
    val hypotheses: List<String> = emptyList(),
    val installedApps: List<String> = emptyList(),
    val recentTurns: List<String> = emptyList(),
    val stepNumber: Int,
    val currentScreen: AgentScreenSnapshot,
    val previousAction: AgentAction? = null,
    val previousActionResult: String? = null,
    val stepHistory: List<JSONObject> = emptyList(),
    val isRetry: Boolean = false
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("session_id", sessionId)
        put("goal", goal)
        if (hypotheses.isNotEmpty()) put("hypotheses", JSONArray(hypotheses.take(5)))
        if (installedApps.isNotEmpty() && stepNumber <= 2) put("installed_apps", JSONArray(installedApps.take(60)))
        if (recentTurns.isNotEmpty() && stepNumber <= 2) put("recent_turns", JSONArray(recentTurns.takeLast(5)))
        put("step_number", stepNumber)
        put("current_screen", currentScreen.toJson())
        if (previousAction != null) put("previous_action", previousAction.toJson())
        if (!previousActionResult.isNullOrBlank()) put("previous_action_result", previousActionResult)
        if (isRetry) put("is_retry", true)
        val hist = JSONArray()
        stepHistory.takeLast(5).forEach { hist.put(it) }
        put("step_history", hist)
    }
}

data class AgentStepResponse(
    val previousStepVerified: Boolean,
    val verificationNote: String,
    val status: String,
    val nextAction: AgentAction? = null,
    val userPrompt: String? = null,
    val ttsReply: String? = null
) {
    companion object {
        fun fromJson(obj: JSONObject): AgentStepResponse = AgentStepResponse(
            previousStepVerified = obj.optBoolean("previous_step_verified", false),
            verificationNote = obj.optString("verification_note", ""),
            status = obj.optString("status", "FAILED").uppercase(),
            nextAction = AgentAction.fromJson(obj.optJSONObject("next_action")),
            userPrompt = if (obj.has("user_prompt") && !obj.isNull("user_prompt")) obj.optString("user_prompt").ifBlank { null } else null,
            ttsReply = if (obj.has("tts_reply") && !obj.isNull("tts_reply")) obj.optString("tts_reply").ifBlank { null } else null
        )
    }
}
