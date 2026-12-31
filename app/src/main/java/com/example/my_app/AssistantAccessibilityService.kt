package com.example.my_app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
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
    @Volatile
    private var lastActivityName: String = ""

    override fun onServiceConnected() {
        super.onServiceConnected()
        auditLogger = AuditLogger(this)
        instanceRef = WeakReference(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString()
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && !event.className.isNullOrBlank()) {
            lastActivityName = event.className.toString()
        }

        // 1. Check armed YouTube auto-play (clicks first real video result, skipping ads/Shorts/chips)
        val ytArm = pendingYouTubePlay
        if (ytArm != null) {
            if (System.currentTimeMillis() >= ytArm.expiresAtMs) {
                pendingYouTubePlay = null
                logEvent(null, "PLAY_MEDIA", RiskLevel.SAFE, "youtube_autoplay_timeout", ytArm.query)
            } else if (pkg == "com.google.android.youtube") {
                val root = runCatching { rootInActiveWindow }.getOrNull()
                if (root != null) {
                    try {
                        val videoNode = findFirstYouTubeVideoResult(root)
                        if (videoNode != null && tapNodeWithGestureOrClick(videoNode)) {
                            pendingYouTubePlay = null
                            logEvent(null, "PLAY_MEDIA", RiskLevel.SAFE, "youtube_autoplayed", ytArm.query)
                            return
                        }
                    } finally {
                        @Suppress("DEPRECATION")
                        runCatching { root.recycle() }
                    }
                }
            }
        }

        // 2. Check armed WhatsApp audio/video call fallback (taps Voice call / Video call in chat top bar)
        val waCallArm = pendingWhatsAppCall
        if (waCallArm != null) {
            if (System.currentTimeMillis() >= waCallArm.expiresAtMs) {
                pendingWhatsAppCall = null
                logEvent(waCallArm.actionId, if (waCallArm.isVideo) "WHATSAPP_VIDEO_CALL" else "WHATSAPP_AUDIO_CALL", RiskLevel.CONFIRM_REQUIRED, "whatsapp_call_timeout")
            } else if (SafetyGuard.isAccessibilityPackageAllowed(pkg)) {
                val root = runCatching { rootInActiveWindow }.getOrNull()
                if (root != null) {
                    try {
                        if (!containsSensitiveText(root)) {
                            // If WhatsApp shows a "Start voice/video call?" confirmation dialog, tap "Call"
                            if (waCallArm.tappedTopBar) {
                                val confirmBtn = findWhatsAppCallConfirmButton(root)
                                if (confirmBtn != null && tapNodeWithGestureOrClick(confirmBtn)) {
                                    pendingWhatsAppCall = null
                                    logEvent(waCallArm.actionId, if (waCallArm.isVideo) "WHATSAPP_VIDEO_CALL" else "WHATSAPP_AUDIO_CALL", RiskLevel.CONFIRM_REQUIRED, "whatsapp_call_confirmed")
                                    return
                                }
                            } else {
                                val btn = findWhatsAppCallButton(root, waCallArm.isVideo)
                                if (btn != null && tapNodeWithGestureOrClick(btn)) {
                                    pendingWhatsAppCall = waCallArm.copy(
                                        tappedTopBar = true,
                                        expiresAtMs = System.currentTimeMillis() + 2500L
                                    )
                                    logEvent(waCallArm.actionId, if (waCallArm.isVideo) "WHATSAPP_VIDEO_CALL" else "WHATSAPP_AUDIO_CALL", RiskLevel.CONFIRM_REQUIRED, "whatsapp_call_tapped")
                                    return
                                }
                            }
                        }
                    } finally {
                        @Suppress("DEPRECATION")
                        runCatching { root.recycle() }
                    }
                }
            }
        }

        // 3. Check armed WhatsApp message send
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

    /**
     * Captures a full closed-loop AgentScreenSnapshot (max 50 goal-prioritized nodes + bounds + SHA-256 screen_hash).
     * Falls back to iterating service.windows (TYPE_APPLICATION) if rootInActiveWindow is null or empty.
     */
    fun captureAgentSnapshotInternal(
        maxNodes: Int = ScreenSnapshotExtractor.MAX_NODES,
        goalHint: String = ""
    ): AgentScreenSnapshot? {
        val keyguard = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (keyguard?.isKeyguardLocked == true) return null
        val dm = resources.displayMetrics
        val sw = dm.widthPixels
        val sh = dm.heightPixels

        // Primary: rootInActiveWindow
        val primaryRoot = runCatching { rootInActiveWindow }.getOrNull()
        val primaryPkg = primaryRoot?.packageName?.toString().orEmpty()
        if (primaryRoot != null && primaryPkg.isNotBlank() && primaryPkg != packageName && !SafetyGuard.isSensitivePackage(primaryPkg)) {
            val extracted = ScreenSnapshotExtractor.extract(primaryRoot, primaryPkg, lastActivityName, maxNodes, goalHint, sw, sh)
            if (extracted.snapshot.nodes.isNotEmpty()) {
                synchronized(nodeCacheLock) {
                    lastNodes = extracted.nodeMap
                    lastPackage = primaryPkg
                }
                return extracted.snapshot
            }
        }

        // Fallback: iterate interactive windows (TYPE_APPLICATION) when rootInActiveWindow is null/0-node/overlay
        val appWindows = runCatching { windows }.getOrDefault(emptyList())
            .filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
            .sortedByDescending { (if (it.isActive) 100 else 0) + (if (it.isFocused) 50 else 0) + it.layer }

        for (win in appWindows) {
            val winRoot = runCatching { win.root }.getOrNull() ?: continue
            val winPkg = winRoot.packageName?.toString().orEmpty()
            if (winPkg.isBlank() || winPkg == packageName || SafetyGuard.isSensitivePackage(winPkg)) continue
            val extracted = ScreenSnapshotExtractor.extract(winRoot, winPkg, lastActivityName, maxNodes, goalHint, sw, sh)
            if (extracted.snapshot.nodes.isNotEmpty()) {
                synchronized(nodeCacheLock) {
                    lastNodes = extracted.nodeMap
                    lastPackage = winPkg
                }
                return extracted.snapshot
            }
        }

        clearNodeCache()
        return null
    }

    /** Executes an atomic AgentAction and returns status code: SUCCESS, NODE_NOT_FOUND, or GESTURE_FAILED. */
    fun performAgentActionInternal(action: AgentAction): String {
        val keyguard = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (keyguard?.isKeyguardLocked == true) return "GESTURE_FAILED"

        val appRoot = getActiveAppRoot()
        return when (action.type.uppercase()) {
            "PRESS_BACK" -> if (performGlobalAction(GLOBAL_ACTION_BACK)) "SUCCESS" else "GESTURE_FAILED"
            "PRESS_HOME" -> if (performGlobalAction(GLOBAL_ACTION_HOME)) "SUCCESS" else "GESTURE_FAILED"
            "WAIT" -> "SUCCESS"
            "DISMISS_POPUP" -> {
                val root = appRoot ?: return "NO_POPUP"
                val pkg = root.packageName?.toString().orEmpty()
                if (pkg.isBlank() || pkg == packageName || SafetyGuard.isSensitivePackage(pkg)) return "NO_POPUP"
                val dm = resources.displayMetrics
                val extracted = ScreenSnapshotExtractor.extract(root, pkg, lastActivityName, maxNodes = 60, goalHint = "", screenWidth = dm.widthPixels, screenHeight = dm.heightPixels)
                val closeNode = extracted.snapshot.nodes.firstOrNull { it.isCloseButton } ?: return "NO_POPUP"
                val rawNode = extracted.nodeMap[closeNode.id]
                val ok = if (rawNode != null) {
                    val clickable = resolveClickableTarget(rawNode)
                    val clicked = clickable != null && runCatching { clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
                    if (clicked) true else tapNodeWithGestureOrClick(rawNode)
                } else {
                    false
                }
                val tapped = if (ok) true else (closeNode.bounds.size == 4 && dispatchTapAt((closeNode.bounds[0] + closeNode.bounds[2]) / 2f, (closeNode.bounds[1] + closeNode.bounds[3]) / 2f))
                clearNodeCache()
                if (tapped) "SUCCESS" else "NO_POPUP"
            }
            "CLICK_TEXT" -> {
                val root = appRoot ?: return "NODE_NOT_FOUND"
                val pkg = root.packageName?.toString().orEmpty()
                if (SafetyGuard.isSensitivePackage(pkg)) return "GESTURE_FAILED"
                val candidates = action.text?.split("||")?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
                var target: AccessibilityNodeInfo? = null
                for (q in candidates) {
                    target = findBestMatchingNode(root, q, matchDesc = false)
                        ?: findBestMatchingNode(root, q, matchDesc = true)
                    if (target != null) break
                }
                if (target == null) return "NODE_NOT_FOUND"
                val clickable = resolveClickableTarget(target)
                val clicked = clickable != null && runCatching { clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
                val ok = if (clicked) true else tapNodeWithGestureOrClick(target)
                clearNodeCache()
                if (ok) "SUCCESS" else "GESTURE_FAILED"
            }
            "PRESS_ENTER" -> {
                val root = appRoot ?: return "NODE_NOT_FOUND"
                val pkg = root.packageName?.toString().orEmpty()
                if (SafetyGuard.isSensitivePackage(pkg)) return "GESTURE_FAILED"
                val editable = runCatching { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
                    ?: findNodeRecursive(root) { it.isEditable && it.isVisibleToUser }
                    ?: return "NODE_NOT_FOUND"
                val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    runCatching { editable.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) }.getOrDefault(false)
                } else {
                    false
                }
                clearNodeCache()
                if (ok) "SUCCESS" else "GESTURE_FAILED"
            }
            "TAP_COORDS" -> {
                val b = action.bounds
                if (b == null || b.size != 4) "GESTURE_FAILED"
                else if (dispatchTapAt((b[0] + b[2]) / 2f, (b[1] + b[3]) / 2f)) "SUCCESS" else "GESTURE_FAILED"
            }
            "CLICK_NODE" -> {
                val root = appRoot ?: return "NODE_NOT_FOUND"
                val pkg = root.packageName?.toString().orEmpty()
                if (SafetyGuard.isSensitivePackage(pkg)) return "GESTURE_FAILED"
                var target = synchronized(nodeCacheLock) {
                    if (action.targetNodeId != null && pkg == lastPackage) lastNodes[action.targetNodeId] else null
                }
                if (target != null && !runCatching { target!!.refresh() }.getOrDefault(false)) target = null
                // Verify-before-tap: if LLM specified an expected label and the cached node no longer matches it,
                // abort safely and tell the agent SCREEN_DRIFTED instead of blindly tapping the wrong element!
                val expectedLabel = action.text?.trim().orEmpty()
                if (target != null && expectedLabel.length >= 2) {
                    val actualBlob = buildString {
                        append(target!!.text?.toString().orEmpty()).append(' ')
                        append(target!!.contentDescription?.toString().orEmpty())
                    }.trim()
                    if (actualBlob.isNotEmpty()) {
                        val expNorm = expectedLabel.lowercase()
                        val actNorm = actualBlob.lowercase()
                        val expTokens = expNorm.split(Regex("[^a-z0-9]+")).filter { it.length >= 2 }
                        val matches = actNorm.contains(expNorm) || expNorm.contains(actNorm) ||
                            (expTokens.isNotEmpty() && expTokens.any { actNorm.contains(it) })
                        if (!matches) {
                            clearNodeCache()
                            return "SCREEN_DRIFTED"
                        }
                    }
                }
                if (target == null && expectedLabel.isNotEmpty()) {
                    target = findBestMatchingNode(root, expectedLabel, matchDesc = false)
                        ?: findBestMatchingNode(root, expectedLabel, matchDesc = true)
                }
                val clicked = if (target != null) {
                    val clickable = resolveClickableTarget(target)
                    val ok = clickable != null && runCatching { clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
                    if (ok) true else tapNodeWithGestureOrClick(target)
                } else {
                    false
                }
                clearNodeCache()
                if (clicked) "SUCCESS"
                else {
                    val b = action.bounds
                    if (b != null && b.size == 4 && dispatchTapAt((b[0] + b[2]) / 2f, (b[1] + b[3]) / 2f)) "SUCCESS"
                    else if (target == null) "NODE_NOT_FOUND" else "GESTURE_FAILED"
                }
            }
            "TYPE_TEXT" -> {
                val value = action.text ?: return "NODE_NOT_FOUND"
                val root = appRoot ?: return "NODE_NOT_FOUND"
                val pkg = root.packageName?.toString().orEmpty()
                if (SafetyGuard.isSensitivePackage(pkg)) return "GESTURE_FAILED"
                var rawTarget = synchronized(nodeCacheLock) {
                    if (action.targetNodeId != null && pkg == lastPackage) lastNodes[action.targetNodeId] else null
                }
                if (rawTarget != null && !runCatching { rawTarget!!.refresh() }.getOrDefault(false)) rawTarget = null
                var target = findBestEditableNode(root, rawTarget, targetHint = null)
                if (target == null && action.bounds != null && action.bounds.size == 4) {
                    dispatchTapAt((action.bounds[0] + action.bounds[2]) / 2f, (action.bounds[1] + action.bounds[3]) / 2f)
                    runCatching { Thread.sleep(260L) }
                    val refreshedRoot = getActiveAppRoot() ?: root
                    target = findBestEditableNode(refreshedRoot, null, targetHint = null)
                }
                if (target == null) return "NODE_NOT_FOUND"
                val ok = injectTextIntoNode(target, value)
                clearNodeCache()
                if (ok) "SUCCESS" else "GESTURE_FAILED"
            }
            "SCROLL" -> {
                val up = action.direction.equals("UP", ignoreCase = true)
                val root = appRoot ?: return "NODE_NOT_FOUND"
                val pkg = root.packageName?.toString().orEmpty()
                if (SafetyGuard.isSensitivePackage(pkg)) return "GESTURE_FAILED"
                val scrollable = findNodeRecursive(root) { it.isScrollable && it.isVisibleToUser }
                val ok = if (scrollable != null) {
                    runCatching {
                        scrollable.performAction(
                            if (up) AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD else AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                        )
                    }.getOrDefault(false)
                } else false
                clearNodeCache()
                if (ok) "SUCCESS"
                else if (dispatchScrollGesture(up)) "SUCCESS" else "GESTURE_FAILED"
            }
            else -> "NODE_NOT_FOUND"
        }
    }

    private fun getActiveAppRoot(): AccessibilityNodeInfo? {
        val primary = runCatching { rootInActiveWindow }.getOrNull()
        val primaryPkg = primary?.packageName?.toString().orEmpty()
        if (primary != null && primaryPkg.isNotBlank() && primaryPkg != packageName) {
            return primary
        }
        val appWindows = runCatching { windows }.getOrDefault(emptyList())
            .filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
            .sortedByDescending { (if (it.isActive) 100 else 0) + (if (it.isFocused) 50 else 0) + it.layer }
        for (win in appWindows) {
            val winRoot = runCatching { win.root }.getOrNull() ?: continue
            val winPkg = winRoot.packageName?.toString().orEmpty()
            if (winPkg.isNotBlank() && winPkg != packageName) {
                return winRoot
            }
        }
        return primary
    }

    private fun dispatchTapAt(x: Float, y: Float): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || x <= 0f || y <= 0f) return false
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 60L))
            .build()
        return runCatching { dispatchGesture(gesture, null, null) }.getOrDefault(false)
    }

    private fun dispatchScrollGesture(scrollUp: Boolean): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        val dm = resources.displayMetrics
        val cx = dm.widthPixels / 2f
        val startY = if (scrollUp) dm.heightPixels * 0.30f else dm.heightPixels * 0.72f
        val endY = if (scrollUp) dm.heightPixels * 0.72f else dm.heightPixels * 0.30f
        val path = Path().apply {
            moveTo(cx, startY)
            lineTo(cx, endY)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 280L))
            .build()
        return runCatching { dispatchGesture(gesture, null, null) }.getOrDefault(false)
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

    /** Executes TYPE_TEXT on target editable node (supports Compose, WebViews, EditText, AutoComplete, focused input). */
    fun typeTextInternal(nodeId: Int?, textToType: String, targetHint: String?): ExecutionResult {
        val keyguard = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (keyguard?.isKeyguardLocked == true) return ExecutionResult(false, "Unlock phone first.")
        val root = getActiveAppRoot() ?: return ExecutionResult(false, "No active screen.")
        val pkg = root.packageName?.toString().orEmpty()
        if (SafetyGuard.isSensitivePackage(pkg)) return ExecutionResult(false, "Blocked on sensitive app.")

        var rawTarget: AccessibilityNodeInfo? = synchronized(nodeCacheLock) {
            if (nodeId != null && pkg == lastPackage) lastNodes[nodeId] else null
        }
        if (rawTarget != null && !runCatching { rawTarget!!.refresh() }.getOrDefault(false)) {
            rawTarget = null
        }
        val target = findBestEditableNode(root, rawTarget, targetHint)
            ?: return ExecutionResult(false, "No text box found.")

        val ok = injectTextIntoNode(target, textToType)
        clearNodeCache()
        return if (ok) ExecutionResult(true, null, shouldRecheckScreenAfterMs = 1000L)
        else ExecutionResult(false, "Couldn't type text.")
    }

    private fun isEditableLike(node: AccessibilityNodeInfo): Boolean {
        if (node.isEditable) return true
        val cls = node.className?.toString().orEmpty()
        return cls.contains("EditText", true) ||
            cls.contains("AutoComplete", true) ||
            cls.contains("SearchView", true) ||
            cls.contains("TextInput", true)
    }

    private fun findBestEditableNode(
        root: AccessibilityNodeInfo,
        rawTarget: AccessibilityNodeInfo?,
        targetHint: String?
    ): AccessibilityNodeInfo? {
        if (rawTarget != null) {
            if (isEditableLike(rawTarget) && rawTarget.isVisibleToUser) return rawTarget
            findNodeRecursive(rawTarget, depth = 0, maxDepth = 4) { isEditableLike(it) && it.isVisibleToUser }?.let { return it }
            rawTarget.parent?.takeIf { isEditableLike(it) && it.isVisibleToUser }?.let { return it }
        }
        if (!targetHint.isNullOrBlank()) {
            findNodeRecursive(root, maxDepth = 20) { n ->
                isEditableLike(n) && n.isVisibleToUser && (
                    n.text?.toString()?.contains(targetHint, true) == true ||
                        n.contentDescription?.toString()?.contains(targetHint, true) == true ||
                        n.viewIdResourceName?.contains(targetHint, true) == true ||
                        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && n.hintText?.toString()?.contains(targetHint, true) == true)
                    )
            }?.let { return it }
        }
        runCatching { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
            ?.takeIf { isEditableLike(it) && it.isVisibleToUser }
            ?.let { return it }
        findNodeRecursive(root, maxDepth = 20) { isEditableLike(it) && it.isVisibleToUser }?.let { return it }
        return runCatching { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
            ?.takeIf { it.isVisibleToUser }
    }

    private fun injectTextIntoNode(target: AccessibilityNodeInfo, value: String): Boolean {
        runCatching { target.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
        runCatching { target.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }
        if (runCatching { target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }.getOrDefault(false)) {
            return true
        }
        val cb = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        cb.setPrimaryClip(ClipData.newPlainText("agent_input", value))
        return runCatching { target.performAction(AccessibilityNodeInfo.ACTION_PASTE) }.getOrDefault(false)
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

    private fun findFirstWhatsAppVideoPlayButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val voiceTokens = listOf("voice note", "voice message", "ptt", "audio", "play voice", "microphone", "record")
        val durationRegex = Regex("""\b\d{1,2}:\d{2}(?::\d{2})?\b""")

        // Tier 1: WhatsApp explicit video control / play button IDs
        val idCandidates = listOf(
            "com.whatsapp:id/control_btn",
            "com.whatsapp.w4b:id/control_btn",
            "com.whatsapp:id/video_overlay",
            "com.whatsapp.w4b:id/video_overlay"
        )
        for (viewId in idCandidates) {
            val found = runCatching { root.findAccessibilityNodeInfosByViewId(viewId) }.getOrNull()
            val candidate = found?.firstOrNull { node ->
                if (!node.isVisibleToUser || !node.isEnabled) return@firstOrNull false
                val desc = node.contentDescription?.toString()?.lowercase().orEmpty()
                if (voiceTokens.any { desc.contains(it) }) return@firstOrNull false
                // Confirm it's not a voice message row by inspecting parent text/desc
                val parentDesc = collectBriefText(node.parent, maxDepth = 2).lowercase()
                !voiceTokens.any { parentDesc.contains(it) }
            }
            if (candidate != null) return resolveClickableTarget(candidate)
        }

        // Tier 2: contentDescription explicitly saying "Play video" / "Play" (excluding voice notes)
        val byDesc = findNodeRecursive(root) { node ->
            if (!node.isVisibleToUser || !node.isEnabled) return@findNodeRecursive false
            val desc = node.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
            val isPlay = desc.contains("play video") || desc == "play" || desc.contains("watch video")
            if (!isPlay || voiceTokens.any { desc.contains(it) }) return@findNodeRecursive false
            val parentDesc = collectBriefText(node.parent, maxDepth = 2).lowercase()
            !voiceTokens.any { parentDesc.contains(it) }
        }
        if (byDesc != null) return resolveClickableTarget(byDesc)

        // Tier 3: First clickable video thumbnail container with a duration badge (non-voice)
        val byThumb = findNodeRecursive(root) { node ->
            if (!node.isVisibleToUser || !node.isClickable || !node.isEnabled) return@findNodeRecursive false
            val idName = node.viewIdResourceName?.lowercase().orEmpty()
            val cls = node.className?.toString().orEmpty()
            val isMediaContainer = idName.contains("thumb") || idName.contains("video") || idName.contains("media") ||
                cls.contains("FrameLayout", true) || cls.contains("ImageView", true)
            if (!isMediaContainer) return@findNodeRecursive false
            val combined = collectBriefText(node, maxDepth = 3).lowercase()
            durationRegex.containsMatchIn(combined) && voiceTokens.none { combined.contains(it) }
        }
        return byThumb
    }

    /**
     * Real screen-coordinate tap via dispatchGesture (works on YouTube Litho/Compose views where
     * ACTION_CLICK silently fails). Falls back to ACTION_CLICK if gesture dispatch is unavailable.
     */
    private fun tapNodeWithGestureOrClick(node: AccessibilityNodeInfo): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val rect = Rect()
            runCatching { node.getBoundsInScreen(rect) }
            if (!rect.isEmpty && rect.centerX() > 0 && rect.centerY() > 0) {
                val path = Path().apply { moveTo(rect.centerX().toFloat(), rect.centerY().toFloat()) }
                val gesture = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0L, 60L))
                    .build()
                val dispatched = runCatching { dispatchGesture(gesture, null, null) }.getOrDefault(false)
                if (dispatched) return true
            }
        }
        return runCatching { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
    }

    private fun resolveClickableTarget(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = node
        var hops = 0
        while (cur != null && !cur.isClickable && hops < 4) {
            cur = cur.parent
            hops++
        }
        return cur?.takeIf { it.isClickable && it.isEnabled }
    }

    fun playFirstWhatsAppVideoInternal(): ExecutionResult {
        val keyguard = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (keyguard?.isKeyguardLocked == true) return ExecutionResult(false, "Unlock phone first.")
        val root = runCatching { rootInActiveWindow }.getOrNull() ?: return ExecutionResult(false, "No active screen.")
        try {
            val pkg = root.packageName?.toString().orEmpty()
            if (pkg == "com.google.android.youtube") {
                val ytVideo = findFirstYouTubeVideoResult(root) ?: return ExecutionResult(false, "No video found.")
                val ok = runCatching { ytVideo.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
                return if (ok) ExecutionResult(true, "Playing video") else ExecutionResult(false, "Couldn't play video.")
            }
            if (!SafetyGuard.isAccessibilityPackageAllowed(pkg)) {
                return ExecutionResult(false, "Open WhatsApp video chat first.")
            }
            if (containsSensitiveText(root)) return ExecutionResult(false, "Blocked on sensitive screen.")
            val playNode = findFirstWhatsAppVideoPlayButton(root) ?: return ExecutionResult(false, "No video found on screen.")
            val ok = runCatching { playNode.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
            return if (ok) ExecutionResult(true, "Playing video") else ExecutionResult(false, "Couldn't start video.")
        } finally {
            @Suppress("DEPRECATION")
            runCatching { root.recycle() }
        }
    }

    private fun findFirstYouTubeVideoResult(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val durationRegex = Regex("""\b\d{1,2}:\d{2}(?::\d{2})?\b""")
        val skipTokens = listOf("sponsored", "ad ·", "ad •", "visit site", "install now", "shorts", "reels", "mix -", "playlist", "filter")
        val chipLabels = setOf("all", "shorts", "videos", "unwatched", "watched", "recently uploaded", "live", "channels", "playlists", "music", "podcasts")

        // Prefer searching inside the first visible RecyclerView
        val resultsList = findNodeRecursive(root) { n ->
            val cls = n.className?.toString().orEmpty()
            n.isVisibleToUser && cls.contains("RecyclerView", ignoreCase = true)
        } ?: root

        var bestNode: AccessibilityNodeInfo? = null
        fun scan(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || bestNode != null || depth > 10) return
            if (!runCatching { node.isVisibleToUser }.getOrDefault(false)) return
            val cls = node.className?.toString().orEmpty()
            // Skip horizontal filter-chip bars and Shorts shelves
            if (cls.contains("HorizontalScrollView", ignoreCase = true)) return

            if (node.isClickable && node.isEnabled) {
                val combinedText = collectBriefText(node, maxDepth = 4).lowercase()
                val isChip = chipLabels.contains(combinedText.trim())
                val isAdOrShort = skipTokens.any { combinedText.contains(it) }
                val hasDuration = durationRegex.containsMatchIn(combinedText)
                val looksLikeVideoRow = cls.contains("ViewGroup", true) || cls.contains("FrameLayout", true) || cls.contains("LinearLayout", true)
                if (!isChip && !isAdOrShort && combinedText.length >= 6 && (hasDuration || (looksLikeVideoRow && combinedText.contains("views")))) {
                    bestNode = node
                    return
                }
            }
            for (i in 0 until node.childCount) {
                if (bestNode != null) return
                scan(runCatching { node.getChild(i) }.getOrNull(), depth + 1)
            }
        }
        scan(resultsList, 0)
        return bestNode
    }

    private fun collectBriefText(node: AccessibilityNodeInfo?, maxDepth: Int, depth: Int = 0): String {
        if (node == null || depth > maxDepth) return ""
        val parts = mutableListOf<String>()
        node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { parts.add(it) }
        node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { parts.add(it) }
        for (i in 0 until minOf(node.childCount, 8)) {
            val childTxt = collectBriefText(runCatching { node.getChild(i) }.getOrNull(), maxDepth, depth + 1)
            if (childTxt.isNotEmpty()) parts.add(childTxt)
        }
        return parts.joinToString(" ")
    }

    private fun findWhatsAppCallButton(root: AccessibilityNodeInfo, isVideo: Boolean): AccessibilityNodeInfo? {
        val targetDescs = if (isVideo) listOf("video call", "start video call") else listOf("voice call", "audio call", "call")
        val targetIds = if (isVideo) listOf("video_call", "menuitem_video_call", "call_video") else listOf("voice_call", "audio_call", "menuitem_voice_call", "call_audio")
        return findNodeRecursive(root) { node ->
            if (!node.isVisibleToUser || !node.isClickable || !node.isEnabled) return@findNodeRecursive false
            val desc = node.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
            val viewId = node.viewIdResourceName?.substringAfter(":id/")?.lowercase().orEmpty()
            val descMatch = targetDescs.any { desc == it || desc.contains(it) }
            val idMatch = targetIds.any { viewId.contains(it) }
            // Avoid accidentally matching "call" inside message bubbles
            val isNotMessageRow = !desc.contains("missed") && !desc.contains("minute") && !desc.contains("second") && !desc.contains("ended")
            (descMatch || idMatch) && isNotMessageRow
        }
    }

    private fun findWhatsAppCallConfirmButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        return findNodeRecursive(root) { node ->
            if (!node.isVisibleToUser || !node.isClickable || !node.isEnabled) return@findNodeRecursive false
            val txt = node.text?.toString()?.trim()?.lowercase().orEmpty()
            val cls = node.className?.toString().orEmpty()
            (txt == "call" || txt == "start call" || txt == "call now") &&
                (cls.contains("Button", true) || node.viewIdResourceName?.contains("button1") == true)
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
        maxDepth: Int = 18,
        predicate: (AccessibilityNodeInfo) -> Boolean
    ): AccessibilityNodeInfo? {
        if (node == null || depth > maxDepth) return null
        if (predicate(node)) return node
        for (i in 0 until node.childCount) {
            findNodeRecursive(runCatching { node.getChild(i) }.getOrNull(), depth + 1, maxDepth, predicate)?.let { return it }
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

    data class ArmedYouTubePlay(
        val query: String,
        val expiresAtMs: Long
    )

    data class ArmedWhatsAppCall(
        val actionId: String,
        val targetPackage: String,
        val isVideo: Boolean,
        val expiresAtMs: Long,
        val tappedTopBar: Boolean = false
    )

    companion object {
        private val mainHandler = Handler(Looper.getMainLooper())
        private var timeoutRunnable: Runnable? = null

        @Volatile
        private var instanceRef: WeakReference<AssistantAccessibilityService>? = null

        @Volatile
        private var pendingRequest: ArmedSend? = null

        @Volatile
        private var pendingYouTubePlay: ArmedYouTubePlay? = null

        @Volatile
        private var pendingWhatsAppCall: ArmedWhatsAppCall? = null

        fun armYouTubeAutoPlay(query: String): Boolean {
            pendingYouTubePlay = ArmedYouTubePlay(
                query = query,
                expiresAtMs = System.currentTimeMillis() + SafetyGuard.YOUTUBE_AUTOPLAY_TIMEOUT_MS
            )
            // Poll proactively every 500ms in case YouTube doesn't emit a fresh window event
            val pollRunnable = object : Runnable {
                override fun run() {
                    val arm = pendingYouTubePlay ?: return
                    if (System.currentTimeMillis() >= arm.expiresAtMs) {
                        pendingYouTubePlay = null
                        return
                    }
                    val svc = instanceRef?.get()
                    if (svc != null) {
                        val root = runCatching { svc.rootInActiveWindow }.getOrNull()
                        if (root != null && root.packageName?.toString() == "com.google.android.youtube") {
                            val video = runCatching { svc.findFirstYouTubeVideoResult(root) }.getOrNull()
                            if (video != null && svc.tapNodeWithGestureOrClick(video)) {
                                pendingYouTubePlay = null
                                svc.logEvent(null, "PLAY_MEDIA", RiskLevel.SAFE, "youtube_autoplayed", arm.query)
                                return
                            }
                        }
                    }
                    mainHandler.postDelayed(this, 500L)
                }
            }
            mainHandler.postDelayed(pollRunnable, 900L)
            return true
        }

        fun armWhatsAppCall(actionId: String, targetPackage: String, isVideo: Boolean): Boolean {
            if (!SafetyGuard.isAccessibilityPackageAllowed(targetPackage)) return false
            pendingWhatsAppCall = ArmedWhatsAppCall(
                actionId = actionId,
                targetPackage = targetPackage,
                isVideo = isVideo,
                expiresAtMs = System.currentTimeMillis() + 3500L
            )
            // Poll proactively every 400ms up to 3.5s in case WhatsApp doesn't fire a new window event
            val pollRunnable = object : Runnable {
                override fun run() {
                    val arm = pendingWhatsAppCall ?: return
                    if (System.currentTimeMillis() >= arm.expiresAtMs) {
                        pendingWhatsAppCall = null
                        return
                    }
                    val svc = instanceRef?.get()
                    if (svc != null) {
                        val root = svc.getActiveAppRoot()
                        val pkg = root?.packageName?.toString().orEmpty()
                        if (root != null && SafetyGuard.isAccessibilityPackageAllowed(pkg) && !svc.containsSensitiveText(root)) {
                            if (arm.tappedTopBar) {
                                val confirmBtn = runCatching { svc.findWhatsAppCallConfirmButton(root) }.getOrNull()
                                if (confirmBtn != null && svc.tapNodeWithGestureOrClick(confirmBtn)) {
                                    pendingWhatsAppCall = null
                                    svc.logEvent(arm.actionId, if (arm.isVideo) "WHATSAPP_VIDEO_CALL" else "WHATSAPP_AUDIO_CALL", RiskLevel.CONFIRM_REQUIRED, "whatsapp_call_confirmed")
                                    return
                                }
                            } else {
                                val btn = runCatching { svc.findWhatsAppCallButton(root, arm.isVideo) }.getOrNull()
                                if (btn != null && svc.tapNodeWithGestureOrClick(btn)) {
                                    pendingWhatsAppCall = arm.copy(
                                        tappedTopBar = true,
                                        expiresAtMs = System.currentTimeMillis() + 2500L
                                    )
                                    svc.logEvent(arm.actionId, if (arm.isVideo) "WHATSAPP_VIDEO_CALL" else "WHATSAPP_AUDIO_CALL", RiskLevel.CONFIRM_REQUIRED, "whatsapp_call_tapped")
                                }
                            }
                        }
                    }
                    mainHandler.postDelayed(this, 400L)
                }
            }
            mainHandler.postDelayed(pollRunnable, 600L)
            return true
        }

        fun captureScreenSnapshot(maxNodes: Int = 50): ScreenSnapshot? =
            runCatching { instanceRef?.get()?.captureScreenSnapshotInternal(maxNodes) }.getOrNull()

        fun captureAgentScreen(maxNodes: Int = ScreenSnapshotExtractor.MAX_NODES, goalHint: String = ""): AgentScreenSnapshot? =
            runCatching { instanceRef?.get()?.captureAgentSnapshotInternal(maxNodes, goalHint) }.getOrNull()

        fun performAgentAction(action: AgentAction): String {
            val svc = instanceRef?.get() ?: return "NODE_NOT_FOUND"
            return svc.performAgentActionInternal(action)
        }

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

        fun playFirstWhatsAppVideo(): ExecutionResult {
            val svc = instanceRef?.get() ?: return ExecutionResult(false, "Enable Accessibility first.")
            return svc.playFirstWhatsAppVideoInternal()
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
            pendingYouTubePlay = null
            pendingWhatsAppCall = null
            timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
            timeoutRunnable = null
        }

        fun isConnected(): Boolean = instanceRef?.get() != null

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
