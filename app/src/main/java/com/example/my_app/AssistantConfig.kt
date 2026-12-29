package com.example.my_app

import android.content.Context
import java.util.UUID

/**
 * Persistent app configuration for backend host URL, device ID, and session ID.
 * Supports switching between ADB reverse (`http://127.0.0.1:8000`) and a custom LAN IP
 * without rebuilding the APK.
 */
object AssistantConfig {
    const val DEFAULT_BACKEND_URL = "http://127.0.0.1:8000"
    const val EMULATOR_BACKEND_URL = "http://10.0.2.2:8000"

    private const val PREFS_NAME = "assistant_config"
    private const val KEY_BACKEND_URL = "backend_base_url"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_SESSION_ID = "session_id"
    private const val KEY_BUBBLE_ENABLED = "bubble_enabled"

    fun getBackendBaseUrl(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_BACKEND_URL, DEFAULT_BACKEND_URL) ?: DEFAULT_BACKEND_URL
        return normalizeBaseUrl(raw) ?: DEFAULT_BACKEND_URL
    }

    fun setBackendBaseUrl(context: Context, rawUrl: String): String? {
        val normalized = normalizeBaseUrl(rawUrl) ?: return null
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_BACKEND_URL, normalized).apply()
        return normalized
    }

    fun normalizeBaseUrl(rawUrl: String): String? {
        val trimmed = rawUrl.trim().trimEnd('/')
        if (trimmed.isBlank()) return null
        val withScheme = if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) {
            trimmed
        } else {
            "http://$trimmed"
        }
        val lower = withScheme.lowercase()
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return null
        // Reject whitespace or obviously broken URLs
        if (withScheme.any { it.isWhitespace() }) return null
        return withScheme
    }

    fun getDeviceId(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_DEVICE_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val created = "android-" + UUID.randomUUID().toString().take(8)
        prefs.edit().putString(KEY_DEVICE_ID, created).apply()
        return created
    }

    fun getSessionId(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_SESSION_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val created = UUID.randomUUID().toString()
        prefs.edit().putString(KEY_SESSION_ID, created).apply()
        return created
    }

    fun resetSessionId(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val created = UUID.randomUUID().toString()
        prefs.edit().putString(KEY_SESSION_ID, created).apply()
        return created
    }

    fun isBubbleDesired(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_BUBBLE_ENABLED, false)
    }

    fun setBubbleDesired(context: Context, enabled: Boolean) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_BUBBLE_ENABLED, enabled).apply()
    }
}
