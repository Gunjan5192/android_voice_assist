package com.example.my_app

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Append-only local audit log (JSON Lines) stored inside app-private filesDir.
 * Never uploaded externally.
 */
class AuditLogger(context: Context) {

    private val file = File(context.applicationContext.filesDir, "assistant_audit.jsonl")
    private val lock = Any()

    fun log(
        actionId: String?,
        intent: String,
        riskLevel: RiskLevel,
        status: String,
        detail: String = "",
        latencyMs: Long? = null
    ) {
        val ts = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date())

        val obj = JSONObject()
            .put("timestamp", ts)
            .put("action_id", actionId ?: JSONObject.NULL)
            .put("intent", intent)
            .put("risk_level", riskLevel.name)
            .put("status", status)
            .put("detail", detail.take(160))
        if (latencyMs != null) {
            obj.put("latency_ms", latencyMs)
        }

        synchronized(lock) {
            runCatching {
                file.appendText(obj.toString() + "\n")
            }
        }
    }

    fun readRecent(limit: Int = 25): List<AuditEntry> {
        synchronized(lock) {
            if (!file.exists()) return emptyList()
            val lines = runCatching { file.readLines() }.getOrElse { return emptyList() }
            return lines.takeLast(limit).reversed().mapNotNull { line ->
                runCatching {
                    val obj = JSONObject(line)
                    AuditEntry(
                        timestamp = obj.optString("timestamp"),
                        actionId = if (obj.isNull("action_id")) null else obj.optString("action_id"),
                        intent = obj.optString("intent"),
                        riskLevel = obj.optString("risk_level"),
                        status = obj.optString("status"),
                        detail = obj.optString("detail"),
                        latencyMs = if (obj.has("latency_ms") && !obj.isNull("latency_ms")) obj.optLong("latency_ms") else null
                    )
                }.getOrNull()
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            runCatching { if (file.exists()) file.delete() }
        }
    }
}
