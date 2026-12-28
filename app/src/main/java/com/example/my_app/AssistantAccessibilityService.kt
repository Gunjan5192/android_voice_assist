package com.example.my_app

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.provider.Settings
import android.text.TextUtils
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Strictly scoped, Intent-last AccessibilityService.
 *
 * Security guarantees:
 * 1. Allowlisted strictly to [SafetyGuard.ALLOWLISTED_ACCESSIBILITY_PACKAGES] (`com.whatsapp`).
 * 2. Never scrapes or uploads `rootInActiveWindow` to any external API.
 * 3. Only acts when explicitly armed with a confirmed single-use `actionId` and 15s TTL.
 * 4. Immediately aborts if the foreground window leaves the allowlisted package or shows
 *    sensitive text (e.g., OTP, PIN, bank, payment).
 */
class AssistantAccessibilityService : AccessibilityService() {

    private lateinit var auditLogger: AuditLogger

    override fun onServiceConnected() {
        super.onServiceConnected()
        auditLogger = AuditLogger(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val armed = pendingRequest ?: return

        // Expire stale requests immediately
        if (System.currentTimeMillis() >= armed.expiresAtMs) {
            disarm("expired", armed.actionId)
            return
        }

        val pkg = event.packageName?.toString()
        // Abort immediately if foreground switches away from allowlisted package
        if (!SafetyGuard.isAccessibilityPackageAllowed(pkg) || SafetyGuard.isSensitivePackage(pkg)) {
            disarm("aborted_non_allowlisted_package:$pkg", armed.actionId)
            return
        }

        val root = rootInActiveWindow ?: return
        try {
            // Double-check root package matches allowlist
            val rootPkg = root.packageName?.toString()
            if (!SafetyGuard.isAccessibilityPackageAllowed(rootPkg)) {
                disarm("aborted_root_mismatch:$rootPkg", armed.actionId)
                return
            }

            // Never click on screens containing sensitive prompts
            if (containsSensitiveText(root)) {
                disarm("aborted_sensitive_screen", armed.actionId)
                return
            }

            // Look for WhatsApp Send button (view ID first, then content description)
            val sendButton = findSendButton(root)
            if (sendButton != null && sendButton.isEnabled && sendButton.isClickable) {
                val clicked = sendButton.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                if (clicked) {
                    auditLogger.log(
                        armed.actionId,
                        "whatsapp_send",
                        RiskLevel.CONFIRM_REQUIRED,
                        "whatsapp_auto_sent",
                        "Tapped Send in com.whatsapp"
                    )
                    pendingRequest = null
                }
            }
        } finally {
            @Suppress("DEPRECATION")
            root.recycle()
        }
    }

    override fun onInterrupt() {
        disarm("interrupted")
    }

    override fun onDestroy() {
        disarm("service_destroyed")
        super.onDestroy()
    }

    private fun findSendButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val byId = root.findAccessibilityNodeInfosByViewId("com.whatsapp:id/send")
        if (!byId.isNullOrEmpty()) {
            return byId.firstOrNull { it.isVisibleToUser && it.isClickable }
        }
        val byDesc = root.findAccessibilityNodeInfosByText("Send")
        return byDesc?.firstOrNull { node ->
            val desc = node.contentDescription?.toString() ?: ""
            desc.equals("Send", ignoreCase = true) && node.isVisibleToUser && node.isClickable
        }
    }

    private fun containsSensitiveText(node: AccessibilityNodeInfo?, depth: Int = 0): Boolean {
        if (node == null || depth > 8) return false
        val text = node.text?.toString()
        val desc = node.contentDescription?.toString()
        if (SafetyGuard.isSensitiveScreenText(text) || SafetyGuard.isSensitiveScreenText(desc)) {
            return true
        }
        for (i in 0 until node.childCount) {
            if (containsSensitiveText(node.getChild(i), depth + 1)) return true
        }
        return false
    }

    private fun disarm(reason: String, actionId: String? = pendingRequest?.actionId) {
        if (pendingRequest != null) {
            if (::auditLogger.isInitialized) {
                auditLogger.log(actionId, "whatsapp_send", RiskLevel.CONFIRM_REQUIRED, reason)
            }
            pendingRequest = null
        }
    }

    data class ArmedSend(
        val actionId: String,
        val targetPackage: String,
        val expiresAtMs: Long
    )

    companion object {
        @Volatile
        private var pendingRequest: ArmedSend? = null

        fun armWhatsAppSend(actionId: String): Boolean {
            if (!SafetyGuard.isAccessibilityPackageAllowed("com.whatsapp")) return false
            pendingRequest = ArmedSend(
                actionId = actionId,
                targetPackage = "com.whatsapp",
                expiresAtMs = System.currentTimeMillis() + SafetyGuard.ACCESSIBILITY_ARM_TIMEOUT_MS
            )
            return true
        }

        fun disarmAll() {
            pendingRequest = null
        }

        fun isEnabled(context: Context): Boolean {
            val expected = "${context.packageName}/${AssistantAccessibilityService::class.java.name}"
            val enabledServices = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            val splitter = TextUtils.SimpleStringSplitter(':')
            splitter.setString(enabledServices)
            while (splitter.hasNext()) {
                if (splitter.next().equals(expected, ignoreCase = true)) return true
            }
            return false
        }
    }
}
