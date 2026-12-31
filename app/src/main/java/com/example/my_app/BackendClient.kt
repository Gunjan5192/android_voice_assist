package com.example.my_app

import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Shared OkHttpClient singleton with persistent HTTP keep-alive connections
 * and tuned timeouts for low-latency voice & screen-aware requests.
 */
object BackendClient {

    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(4, 2, TimeUnit.MINUTES))
        .retryOnConnectionFailure(true)
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .build()

    private val healthClient: OkHttpClient = httpClient.newBuilder()
        .connectTimeout(2500, TimeUnit.MILLISECONDS)
        .readTimeout(2500, TimeUnit.MILLISECONDS)
        .build()

    fun checkHealth(baseUrl: String): BackendHealth {
        val startMs = System.currentTimeMillis()
        val req = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/health")
            .get()
            .build()
        return runCatching {
            healthClient.newCall(req).execute().use { res ->
                val latency = System.currentTimeMillis() - startMs
                val raw = res.body?.string().orEmpty()
                if (!res.isSuccessful) {
                    return BackendHealth(false, latencyMs = latency, error = "HTTP ${res.code}")
                }
                val obj = JSONObject(raw)
                BackendHealth(
                    reachable = obj.optString("status") == "ok",
                    provider = obj.optString("provider", ""),
                    apiKeyLoaded = obj.optBoolean("api_key_loaded", false),
                    model = obj.optString("model", ""),
                    latencyMs = latency
                )
            }
        }.getOrElse { err ->
            BackendHealth(
                reachable = false,
                latencyMs = System.currentTimeMillis() - startMs,
                error = err.message ?: "Unreachable"
            )
        }
    }

    fun sendCommand(
        baseUrl: String,
        text: String,
        sessionId: String,
        deviceId: String,
        hypotheses: List<String> = emptyList(),
        pendingActionId: String? = null,
        draft: SlotDraft? = null,
        pendingChoices: List<ContactCandidate> = emptyList(),
        pendingChoiceIntent: String? = null,
        clientContext: ActiveTaskContext? = null,
        screenContext: ScreenSnapshot? = null,
        stepCount: Int = 0
    ): AssistantResponse {
        val startedMs = System.currentTimeMillis()
        val payload = JSONObject()
            .put("text", text)
            .put("session_id", sessionId)
            .put("device_id", deviceId)
            .put("step_count", stepCount)

        if (hypotheses.isNotEmpty()) {
            payload.put("hypotheses", JSONArray(hypotheses.take(5)))
        }
        if (!pendingActionId.isNullOrBlank()) {
            payload.put("pending_action_id", pendingActionId)
        }
        if (draft != null) {
            payload.put(
                "pending_draft",
                JSONObject()
                    .put("intent", draft.intent)
                    .put("params", JSONObject(draft.paramsJson))
                    .put("missing_slots", JSONArray(draft.missingSlots))
            )
        }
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
            payload.put("pending_choices", arr)
            if (!pendingChoiceIntent.isNullOrBlank()) {
                payload.put("pending_choice_intent", pendingChoiceIntent)
            }
        }
        if (clientContext != null) {
            payload.put("client_context", clientContext.toJson())
        }
        if (screenContext != null && screenContext.nodes.isNotEmpty()) {
            payload.put("screen_context", screenContext.toJson())
        }

        val req = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/command")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()

        val body = httpClient.newCall(req).execute().use { res ->
            val raw = res.body?.string().orEmpty()
            if (!res.isSuccessful) {
                val errField = runCatching {
                    val j = JSONObject(raw)
                    j.optString("error").ifBlank { j.optString("detail") }
                }.getOrNull()
                throw IllegalStateException(
                    if (!errField.isNullOrBlank()) "HTTP ${res.code}: $errField" else "HTTP ${res.code}: $raw"
                )
            }
            raw
        }

        val obj = JSONObject(body)
        val intent = obj.optString("intent", "none")
        val params = obj.optJSONObject("params") ?: JSONObject()
        val serverRisk = RiskLevel.fromString(obj.optString("risk_level", "SAFE"))
        val enforcedRisk = SafetyGuard.enforceRiskFloor(intent, serverRisk)
        val missingArr = obj.optJSONArray("missing_slots") ?: JSONArray()
        val missing = buildList {
            for (i in 0 until missingArr.length()) {
                val slot = missingArr.optString(i).trim()
                if (slot.isNotEmpty()) add(slot)
            }
        }
        val stepsArr = obj.optJSONArray("steps") ?: JSONArray()
        val steps = buildList {
            for (i in 0 until stepsArr.length()) {
                val so = stepsArr.optJSONObject(i) ?: continue
                val si = so.optString("intent").trim()
                if (si.isNotEmpty()) {
                    val waitMs = if (so.has("wait_ms") && !so.isNull("wait_ms")) so.optLong("wait_ms") else null
                    val reqCheck = so.optBoolean("requires_screen_check", false)
                    add(ActionStep(si, so.optJSONObject("params") ?: JSONObject(), waitMs = waitMs, requiresScreenCheck = reqCheck))
                }
            }
        }
        val actionId = if (obj.isNull("action_id")) null else obj.optString("action_id").ifBlank { null }
        val requiresConfirm = obj.optBoolean("requires_confirmation", false) ||
            (enforcedRisk == RiskLevel.CONFIRM_REQUIRED && missing.isEmpty())
        val reply = obj.optString("tts_reply", "")
        val silentHandoff = obj.optBoolean("silent_handoff", false)
        val continueAutonomous = obj.optBoolean("continue_autonomous", false)
        val matchedBy = obj.optString("matched_by", "llm")
        val sessionExpired = obj.optBoolean("session_expired", false)
        val activeTask = ActiveTaskContext.fromJson(obj.optJSONObject("active_task"))
        val error = if (obj.has("error") && !obj.isNull("error")) obj.optString("error").ifBlank { null } else null

        return AssistantResponse(
            actionId = actionId,
            intent = intent,
            params = params,
            steps = steps,
            riskLevel = enforcedRisk,
            requiresConfirmation = requiresConfirm,
            missingSlots = missing,
            ttsReply = reply,
            silentHandoff = silentHandoff,
            continueAutonomous = continueAutonomous,
            matchedBy = matchedBy,
            latencyMs = System.currentTimeMillis() - startedMs,
            sessionExpired = sessionExpired,
            activeTask = activeTask,
            error = error
        )
    }

    fun sendConfirm(baseUrl: String, actionId: String, decision: String) {
        val payload = JSONObject()
            .put("action_id", actionId)
            .put("decision", decision)
            .toString()
        val req = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/confirm")
            .post(payload.toRequestBody(JSON_MEDIA))
            .build()
        runCatching {
            httpClient.newCall(req).execute().close()
        }
    }

    /** Calls POST /agent/plan to predict fast ordered steps before reading any screen. */
    fun agentPlan(baseUrl: String, request: AgentPlanRequest): AgentPlanResponse {
        val req = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/agent/plan")
            .post(request.toJson().toString().toRequestBody(JSON_MEDIA))
            .build()
        httpClient.newCall(req).execute().use { res ->
            val raw = res.body?.string().orEmpty()
            if (!res.isSuccessful) {
                throw IllegalStateException("HTTP ${res.code}: ${raw.take(200)}")
            }
            return AgentPlanResponse.fromJson(JSONObject(raw))
        }
    }

    /** Calls POST /agent/step for one closed-loop Observe -> Verify -> Plan -> Act turn. */
    fun agentStep(baseUrl: String, request: AgentStepRequest): AgentStepResponse {
        val req = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/agent/step")
            .post(request.toJson().toString().toRequestBody(JSON_MEDIA))
            .build()
        httpClient.newCall(req).execute().use { res ->
            val raw = res.body?.string().orEmpty()
            if (!res.isSuccessful) {
                throw IllegalStateException("HTTP ${res.code}: ${raw.take(200)}")
            }
            return AgentStepResponse.fromJson(JSONObject(raw))
        }
    }
}
