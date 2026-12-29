package com.example.my_app

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.lang.ref.WeakReference

/**
 * Dynamic screen-aware AccessibilityService + strictly gated WhatsApp auto-send.
 *
 * Performance & leak-prevention upgrades:
 * - Clears cached AccessibilityNodeInfo references between snapshots and on destroy (prevents Binder stalls
 *   after 2–3 commands).
 * - Prunes invisible/empty containers aggressively (max 50 nodes, depth 14, 150ms soft time budget)
 *   so screen snapshots return rapidly without lagging the bubble.
 * - Never snapshots sensitive banking, UPI, or password-manager apps.
 */
class AssistantAccessibilityService : AccessibilityService() {

    private lateinit var auditLogger: AuditLogger
    private val nodeCacheLock = Any()

    @Volatile
    private var lastNodes: Map<Int, AccessibilityNodeInfo> = emptyMap()
    @Volatile
    private var lastPackage: String = ""

    override fun onServiceConnected() {
        super.onServiceConnected()
        auditLogger = AuditLogger(this)
        instanceRef = WeakReference(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val armed = pendingRequest ?: return

        if (System.currentTimeMillis() >= armed.expiresAtMs) {
            disarm("aborted_timeout_send_not_found", armed.actionId)
            return
        }

        val keyguard = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (keyguard?.isKeyguardLocked == true) {
            disarm("aborted_screen_locked", armed.actionId)
            return
        }

        val pkg = event.packageName?.toString()
        if (!SafetyGuard.isAccessibilityPackageAllowed(pkg) || SafetyGuard.isSensitivePackage(pkg)) {
            if (pkg != null && pkg == "com.android.systemui") return
            if (pkg != null && pkg != armed.targetPackage) {
                disarm("aborted_non_allowlisted_package:$pkg", armed.actionId)
            }
            return
        }

        val root = rootInActiveWindow ?: return
        try {
            val rootPkg = root.packageName?.toString()
            if (!SafetyGuard.isAccessibilityPackageAllowed(rootPkg)) return
            if (containsSensitiveText(root)) {
                disarm("aborted_sensitive_screen", armed.actionId)
                return
            }
            val sendButton = findSendButtonResilient(root, rootPkg ?: armed.targetPackage)
            if (sendButton != null && sendButton.isEnabled && sendButton.isClickable) {
                if (sendButton.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    logEvent(armed.actionId, "whatsapp_send", RiskLevel.CONFIRM_REQUIRED, "whatsapp_auto_sent", "Tapped Send in $rootPkg")
                    disarmAll()
                }
            }
        } finally {
            @Suppress("DEPRECATION")
            runCatching { root.recycle() }
        }
    }

    private fun clearNodeCacheLocked() {
        lastNodes = emptyMap()
        lastPackage = ""
    }

    fun clearNodeCache() {
        synchronized(nodeCacheLock) {
            clearNodeCacheLocked()
        }
    }

    /** Captures a compact, pruned snapshot (max 50 nodes, soft 120ms budget) safe to call from Dispatchers.Default. */
    fun captureScreenSnapshotInternal(maxNodes: Int = 50): ScreenSnapshot? {
        val keyguard = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (keyguard?.isKeyguardLocked == true) return null

        val root = runCatching { rootInActiveWindow }.getOrNull() ?: return null
        val pkg = root.packageName?.toString().orEmpty()
        if (pkg.isBlank() || pkg == packageName || SafetyGuard.isSensitivePackage(pkg)) {
            clearNodeCache()
            return null
        }

        val deadlineMs = System.currentTimeMillis() + 120L
        val snapshots = ArrayList<ScreenNodeSnapshot>(minOf(maxNodes, 50))
        val nodeMap = LinkedHashMap<Int, AccessibilityNodeInfo>(minOf(maxNodes, 50))

        fun traverse(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 14 || snapshots.size >= maxNodes || System.currentTimeMillis() > deadlineMs) return
            val visible = runCatching { node.isVisibleToUser }.getOrDefault(false)
            if (!visible) return

            val text = node.text?.toString()?.trim().orEmpty().take(72)
            val desc = node.contentDescription?.toString()?.trim().orEmpty().take(72)
            val viewId = node.viewIdResourceName?.substringAfter(":id/")?.trim().orEmpty().take(40)
            val clsShort = node.className?.toString()?.substringAfterLast(".")?.trim().orEmpty()
            val clickable = node.isClickable
            val editable = node.isEditable
            val scrollable = node.isScrollable

            val isMeaningful = clickable || editable || scrollable || text.isNotEmpty() || desc.isNotEmpty()
            if (isMeaningful) {
                val id = snapshots.size
                snapshots.add(
                    ScreenNodeSnapshot(
                        nodeId = id,
                        text = text,
                        contentDesc = desc,
                        viewId = viewId,
                        className = clsShort,
                        clickable = clickable,
                        editable = editable,
                        scrollable = scrollable
                    )
                )
                nodeMap[id] = node
            }

            val childCount = node.childCount
            for (i in 0 until childCount) {
                if (snapshots.size >= maxNodes || System.currentTimeMillis() > deadlineMs) break
                val child = runCatching { node.getChild(i) }.getOrNull()
                if (child != null) traverse(child, depth + 1)
            }
        }

        traverse(root, 0)
        synchronized(nodeCacheLock) {
            lastNodes = nodeMap
            lastPackage = pkg
        }
        return ScreenSnapshot(packageName = pkg, nodes = snapshots)
    }

    /** Executes CLICK_NODE by nodeId, text, or contentDesc; walks up to nearest clickable parent. */
    fun clickNodeInternal(
        nodeId: Int?,
        text: String?,
        contentDesc: String?,
        confirmed: Boolean
    ): ExecutionResult {
        val keyguard = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (keyguard?.isKeyguardLocked == true) return ExecutionResult(false, "Unlock phone first.")
        val root = runCatching { rootInActiveWindow }.getOrNull() ?: return ExecutionResult(false, "No active screen.")
        val pkg = root.packageName?.toString().orEmpty()
        if (SafetyGuard.isSensitivePackage(pkg)) return ExecutionResult(false, "Blocked on sensitive app.")

        var target: AccessibilityNodeInfo? = synchronized(nodeCacheLock) {
            if (nodeId != null && pkg == lastPackage) lastNodes[nodeId] else null
        }

        // Verify cached node is still fresh; fallback to live search if stale
        if (target != null && runCatching { target!!.refresh() }.getOrDefault(false) == false) {
            target = null
        }
        if (target == null && !text.isNullOrBlank()) {
            target = findBestMatchingNode(root, text, matchDesc = false)
        }
        if (target == null && !contentDesc.isNullOrBlank()) {
            target = findBestMatchingNode(root, contentDesc, matchDesc = true)
        }
        if (target == null) return ExecutionResult(false, "Button not found.")

        val label = listOfNotNull(
            target.text?.toString(),
            target.contentDescription?.toString(),
            text,
            contentDesc
        ).joinToString(" ")

        if (!confirmed && SafetyGuard.isDestructiveClickLabel(label)) {
            return ExecutionResult(false, "Confirm first?")
        }

        var clickableNode: AccessibilityNodeInfo? = target
        var hops = 0
        while (clickableNode != null && !clickableNode.isClickable && hops < 5) {
            clickableNode = clickableNode.parent
            hops++
        }
        if (clickableNode == null || !clickableNode.isClickable) {
            return ExecutionResult(false, "Item not clickable.")
        }

        val ok = runCatching { clickableNode.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
        clearNodeCache()
        return if (ok) ExecutionResult(true, null, shouldRecheckScreenAfterMs = 900L)
        else ExecutionResult(false, "Tap failed.")
    }

    /** Executes TYPE_TEXT on target editable node (or first visible editable field). */
    fun typeTextInternal(nodeId: Int?, textToType: String, targetHint: String?): ExecutionResult {
        val keyguard = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (keyguard?.isKeyguardLocked == true) return ExecutionResult(false, "Unlock phone first.")
        val root = runCatching { rootInActiveWindow }.getOrNull() ?: return ExecutionResult(false, "No active screen.")
        val pkg = root.packageName?.toString().orEmpty()
        if (SafetyGuard.isSensitivePackage(pkg)) return ExecutionResult(false, "Blocked on sensitive app.")

        var target: AccessibilityNodeInfo? = synchronized(nodeCacheLock) {
            if (nodeId != null && pkg == lastPackage) lastNodes[nodeId]?.takeIf { it.isEditable } else null
        }
        if (target != null && runCatching { target!!.refresh() }.getOrDefault(false) == false) {
            target = null
        }
        if (target == null && !targetHint.isNullOrBlank()) {
            target = findNodeRecursive(root) { n ->
                n.isEditable && n.isVisibleToUser && (
                    n.text?.toString()?.contains(targetHint, true) == true ||
                        n.contentDescription?.toString()?.contains(targetHint, true) == true ||
                        n.hintText?.toString()?.contains(targetHint, true) == true
                    )
            }
        }
        if (target == null) {
            target = findNodeRecursive(root) { it.isEditable && it.isVisibleToUser }
        }
        if (target == null) return ExecutionResult(false, "No text box found.")

        runCatching { target.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
        runCatching { target.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, textToType)
        }
        val ok = runCatching { target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }.getOrDefault(false)
        clearNodeCache()
        return if (ok) ExecutionResult(true, null, shouldRecheckScreenAfterMs = 1000L)
        else ExecutionResult(false, "Couldn't type text.")
    }

    /** Executes SCROLL UP/DOWN on the first visible scrollable container. */
    fun scrollInternal(direction: String): ExecutionResult {
        val root = runCatching { rootInActiveWindow }.getOrNull() ?: return ExecutionResult(false, "No active screen.")
        val pkg = root.packageName?.toString().orEmpty()
        if (SafetyGuard.isSensitivePackage(pkg)) return ExecutionResult(false, "Blocked on sensitive app.")
        val scrollable = findNodeRecursive(root) { it.isScrollable && it.isVisibleToUser }
            ?: return ExecutionResult(false, "Nothing scrollable.")
        val action = if (direction.equals("UP", true)) {
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        } else {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        }
        val ok = runCatching { scrollable.performAction(action) }.getOrDefault(false)
        clearNodeCache()
        return if (ok) ExecutionResult(true, null, shouldRecheckScreenAfterMs = 700L)
        else ExecutionResult(false, "Scroll failed.")
    }

    override fun onInterrupt() {
        clearNodeCache()
        disarm("interrupted")
    }

    override fun onDestroy() {
        clearNodeCache()
        if (instanceRef?.get() === this) instanceRef = null
        disarm("service_destroyed")
        super.onDestroy()
    }

    private fun findBestMatchingNode(root: AccessibilityNodeInfo, query: String, matchDesc: Boolean): AccessibilityNodeInfo? {
        val q = query.trim().lowercase()
        val exact = findNodeRecursive(root) { node ->
            if (!node.isVisibleToUser) return@findNodeRecursive false
            val v = (if (matchDesc) node.contentDescription else node.text)?.toString()?.trim()?.lowercase().orEmpty()
            v == q
        }
        if (exact != null) return exact
        return findNodeRecursive(root) { node ->
            if (!node.isVisibleToUser) return@findNodeRecursive false
            val t = node.text?.toString()?.lowercase().orEmpty()
            val d = node.contentDescription?.toString()?.lowercase().orEmpty()
            t.contains(q) || d.contains(q)
        }
    }

    private fun findSendButtonResilient(root: AccessibilityNodeInfo, pkg: String): AccessibilityNodeInfo? {
        val candidates = listOf("$pkg:id/send", "com.whatsapp:id/send", "com.whatsapp.w4b:id/send")
        for (viewId in candidates.distinct()) {
            val byId = runCatching { root.findAccessibilityNodeInfosByViewId(viewId) }.getOrNull()
            val valid = byId?.firstOrNull { isSafeSendCandidate(it) }
            if (valid != null) return valid
        }
        val bySuffix = findNodeRecursive(root) { node ->
            node.viewIdResourceName.orEmpty().endsWith(":id/send", ignoreCase = true) && isSafeSendCandidate(node)
        }
        if (bySuffix != null) return bySuffix

        val byDesc = findNodeRecursive(root) { node ->
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            desc.equals("Send", ignoreCase = true) && isImageActionNode(node) && isSafeSendCandidate(node)
        }
        if (byDesc != null) return byDesc

        val byText = runCatching { root.findAccessibilityNodeInfosByText("Send") }.getOrNull()
        return byText?.firstOrNull { node ->
            node.contentDescription?.toString()?.trim().equals("Send", ignoreCase = true) && isSafeSendCandidate(node)
        }
    }

    private fun isSafeSendCandidate(node: AccessibilityNodeInfo): Boolean {
        if (!node.isVisibleToUser || !node.isClickable || !node.isEnabled) return false
        val desc = node.contentDescription?.toString()?.lowercase().orEmpty()
        return !(desc.contains("voice") || desc.contains("mic") || desc.contains("record") || desc.contains("audio"))
    }

    private fun isImageActionNode(node: AccessibilityNodeInfo): Boolean {
        val cls = node.className?.toString().orEmpty()
        return cls.contains("ImageButton", true) || cls.contains("ImageView", true) || cls.contains("Button", true)
    }

    private fun findNodeRecursive(
        node: AccessibilityNodeInfo?,
        depth: Int = 0,
        predicate: (AccessibilityNodeInfo) -> Boolean
    ): AccessibilityNodeInfo? {
        if (node == null || depth > 14) return null
        if (predicate(node)) return node
        for (i in 0 until node.childCount) {
            findNodeRecursive(runCatching { node.getChild(i) }.getOrNull(), depth + 1, predicate)?.let { return it }
        }
        return null
    }

    private fun containsSensitiveText(node: AccessibilityNodeInfo?, depth: Int = 0): Boolean {
        if (node == null || depth > 8) return false
        if (SafetyGuard.isSensitiveScreenText(node.text?.toString()) ||
            SafetyGuard.isSensitiveScreenText(node.contentDescription?.toString())
        ) {
            return true
        }
        for (i in 0 until node.childCount) {
            if (containsSensitiveText(runCatching { node.getChild(i) }.getOrNull(), depth + 1)) return true
        }
        return false
    }

    private fun disarm(reason: String, actionId: String? = pendingRequest?.actionId) {
        if (pendingRequest != null) {
            logEvent(actionId, "whatsapp_send", RiskLevel.CONFIRM_REQUIRED, reason)
            disarmAll()
        }
    }

    private fun logEvent(actionId: String?, intent: String, riskLevel: RiskLevel, status: String, detail: String = "") {
        if (::auditLogger.isInitialized) auditLogger.log(actionId, intent, riskLevel, status, detail)
    }

    data class ArmedSend(
        val actionId: String,
        val targetPackage: String,
        val expiresAtMs: Long
    )

    companion object {
        private val mainHandler = Handler(Looper.getMainLooper())
        private var timeoutRunnable: Runnable? = null

        @Volatile
        private var instanceRef: WeakReference<AssistantAccessibilityService>? = null

        @Volatile
        private var pendingRequest: ArmedSend? = null

        fun captureScreenSnapshot(maxNodes: Int = 50): ScreenSnapshot? =
            runCatching { instanceRef?.get()?.captureScreenSnapshotInternal(maxNodes) }.getOrNull()

        fun clearCachedNodes() {
            runCatching { instanceRef?.get()?.clearNodeCache() }
        }

        fun clickNode(nodeId: Int?, text: String?, contentDesc: String?, confirmed: Boolean): ExecutionResult {
            val svc = instanceRef?.get() ?: return ExecutionResult(false, "Enable Accessibility first.")
            return svc.clickNodeInternal(nodeId, text, contentDesc, confirmed)
        }

        fun typeText(nodeId: Int?, textToType: String, targetHint: String?): ExecutionResult {
            val svc = instanceRef?.get() ?: return ExecutionResult(false, "Enable Accessibility first.")
            return svc.typeTextInternal(nodeId, textToType, targetHint)
        }

        fun scroll(direction: String): ExecutionResult {
            val svc = instanceRef?.get() ?: return ExecutionResult(false, "Enable Accessibility first.")
            return svc.scrollInternal(direction)
        }

        fun armWhatsAppSend(
            actionId: String,
            targetPackage: String = "com.whatsapp",
            onTimeout: (() -> Unit)? = null
        ): Boolean {
            if (!SafetyGuard.isAccessibilityPackageAllowed(targetPackage)) return false
            disarmAll()
            val timeoutMs = SafetyGuard.ACCESSIBILITY_ARM_TIMEOUT_MS
            pendingRequest = ArmedSend(actionId, targetPackage, System.currentTimeMillis() + timeoutMs)
            val runnable = Runnable {
                val active = pendingRequest
                if (active != null && active.actionId == actionId) {
                    pendingRequest = null
                    onTimeout?.invoke()
                }
            }
            timeoutRunnable = runnable
            mainHandler.postDelayed(runnable, timeoutMs)
            return true
        }

        fun disarmAll() {
            pendingRequest = null
            timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
            timeoutRunnable = null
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
