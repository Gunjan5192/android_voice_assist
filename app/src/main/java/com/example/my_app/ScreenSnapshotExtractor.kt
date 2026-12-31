package com.example.my_app

import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import java.security.MessageDigest

/**
 * High-readability, goal-aware screen serializer producing a rich AgentScreenSnapshot (max 60 nodes).
 *
 * Readability upgrades:
 * - Captures `hint` (hintText API 26+), `focused`, `selected`/`checked`.
 * - Infers semantic `role` (`to_field`, `subject_field`, `body_field`, `search_field`, `pay_button`,
 *   `send_button`, `close`, `input`, `button`) so Gmail / forms / ride / payment screens are crystal clear.
 * - Resolves adjacent `fieldLabel` for editable fields (differentiates Gmail `To` vs `Subject` vs `Body`).
 * - Enriches unlabeled clickable containers with compact child text (search results & product cards).
 * - Flags popup/ad cross buttons via text, desc, viewId, AND icon geometry.
 */
object ScreenSnapshotExtractor {

    const val MAX_NODES = 50
    private const val MAX_COLLECT = 180
    private const val MAX_DEPTH = 20
    private const val SOFT_TIME_BUDGET_MS = 180L

    private val CLOSE_PATTERN = Regex(
        """(?:^|[^a-zA-Z0-9])(close|dismiss|skip|not\s*now|maybe\s*later|no\s*thanks|later|got\s*it|cancel\s*ad|close\s*ad|ic_close|btn_close|close_btn|iv_close|img_close|dismiss_btn|skip_btn|modal_close|popup_close|ad_close|cross)(?:[^a-zA-Z0-9]|$)|^[x✕×✖]$""",
        RegexOption.IGNORE_CASE
    )

    private val SEARCH_PATTERN = Regex(
        """\b(search|where\s+to|find|looking\s+for|destination|enter\s+drop|type\s+to\s+search)\b""",
        RegexOption.IGNORE_CASE
    )

    private val ACTION_PATTERN = Regex(
        """^(add|add\s+to\s+cart|add\s+to\s+bag|select|choose|apply|continue|done|view\s+cart|confirm|send|pay|proceed)$|\badd\s+to\s+cart\b|\bproceed\s+to\s+pay\b""",
        RegexOption.IGNORE_CASE
    )

    private val STOPWORDS = setOf(
        "open", "launch", "start", "and", "then", "the", "a", "an", "to", "in", "on", "for", "of",
        "with", "from", "into", "add", "cart", "card", "buy", "order", "book", "search", "find",
        "look", "please", "me", "my", "app", "go", "get", "it", "some", "that", "this", "is",
        "blanket", "blinkit", "blink", "zepto", "jepto", "swiggy", "zomato", "uber", "ola",
        "rapido", "amazon", "flipkart", "bookmyshow", "settings", "whatsapp", "youtube",
        "cab", "ride", "auto", "ticket", "tickets", "movie", "show", "product", "item"
    )

    data class ExtractionResult(
        val snapshot: AgentScreenSnapshot,
        val nodeMap: Map<Int, AccessibilityNodeInfo>
    )

    fun extractGoalKeywords(goal: String): List<String> {
        if (goal.isBlank()) return emptyList()
        val result = LinkedHashSet<String>()
        for (m in Regex("[a-zA-Z0-9]+").findAll(goal.lowercase())) {
            val tok = m.value
            if (tok.length >= 2 && tok !in STOPWORDS && tok.any { it.isLetter() }) {
                result.add(tok)
                if (result.size >= 8) break
            }
        }
        return result.toList()
    }

    fun isCloseButtonLabel(text: String, desc: String, viewId: String): Boolean {
        val blob = "$text $desc $viewId".trim()
        return blob.isNotEmpty() && CLOSE_PATTERN.containsMatchIn(blob)
    }

    /** Infers semantic role for Gmail / forms / search / checkout clarity (JVM unit-testable). */
    fun inferSemanticRole(
        text: String,
        desc: String,
        hint: String,
        fieldLabel: String,
        viewId: String,
        clsShort: String,
        editable: Boolean,
        clickable: Boolean,
        isClose: Boolean
    ): String {
        if (isClose) return "close"
        val blob = "$hint $fieldLabel $viewId $desc $text".lowercase()
        val idLow = viewId.lowercase()
        if (editable || clsShort.contains("EditText", true) || clsShort.contains("AutoComplete", true)) {
            return when {
                idLow == "to" || idLow.endsWith("_to") || idLow.contains("recipient") || idLow.contains("peoplekit") ||
                    Regex("""\b(to|recipient|add\s+recipients?)\b""").containsMatchIn("$hint $fieldLabel $desc".lowercase()) -> "to_field"
                idLow.contains("subject") || Regex("""\bsubject\b""").containsMatchIn("$hint $fieldLabel $desc".lowercase()) -> "subject_field"
                idLow == "body" || idLow.contains("compose_body") || idLow.contains("body_wrapper") ||
                    Regex("""\b(compose\s+email|message\s+body|write\s+email|email\s+body|type\s+a\s+message)\b""").containsMatchIn(blob) -> "body_field"
                idLow == "cc" || idLow.contains("cc_") || Regex("""\bcc\b""").containsMatchIn("$hint $fieldLabel".lowercase()) -> "cc_field"
                SEARCH_PATTERN.containsMatchIn(blob) -> "search_field"
                else -> "input"
            }
        }
        if (clickable) {
            return when {
                Regex("""\b(pay\s+now|proceed\s+to\s+pay|complete\s+payment|place\s+order|checkout)\b""").containsMatchIn(blob) -> "pay_button"
                Regex("""\b(send\s+email|send\s+message|^send$)\b""").containsMatchIn("$desc $text $viewId".lowercase()) -> "send_button"
                SEARCH_PATTERN.containsMatchIn(blob) -> "search_button"
                else -> ""
            }
        }
        return ""
    }

    fun isLikelyTopRightCloseIcon(
        clsShort: String,
        clickable: Boolean,
        hasLabel: Boolean,
        bounds: List<Int>,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        if (!clickable || hasLabel || bounds.size != 4 || screenWidth <= 0 || screenHeight <= 0) return false
        val isIconCls = clsShort.contains("Image", true) || clsShort.contains("Button", true) || clsShort.contains("Icon", true)
        if (!isIconCls) return false
        val w = bounds[2] - bounds[0]
        val h = bounds[3] - bounds[1]
        if (w < 32 || h < 32 || w > 180 || h > 180) return false
        val ratio = w.toFloat() / h.toFloat()
        if (ratio < 0.65f || ratio > 1.55f) return false
        val nearTopRight = bounds[2] >= (screenWidth * 0.72f) && bounds[1] <= (screenHeight * 0.36f) && bounds[1] >= (screenHeight * 0.02f)
        val nearDialogBottomCenter = bounds[0] >= (screenWidth * 0.35f) && bounds[2] <= (screenWidth * 0.65f) && bounds[1] >= (screenHeight * 0.62f) && bounds[3] <= (screenHeight * 0.90f)
        return nearTopRight || nearDialogBottomCenter
    }

    fun extract(
        root: AccessibilityNodeInfo,
        packageName: String,
        activityName: String = "",
        maxNodes: Int = MAX_NODES,
        goalHint: String = "",
        screenWidth: Int = 0,
        screenHeight: Int = 0
    ): ExtractionResult {
        val deadline = System.currentTimeMillis() + SOFT_TIME_BUDGET_MS
        val keywords = extractGoalKeywords(goalHint)
        val rawNodes = ArrayList<Pair<AgentUiNode, AccessibilityNodeInfo>>(MAX_COLLECT)
        val seenKeys = HashSet<String>(MAX_COLLECT)
        val rect = Rect()

        fun traverse(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > MAX_DEPTH || rawNodes.size >= MAX_COLLECT || System.currentTimeMillis() > deadline) return
            if (!runCatching { node.isVisibleToUser }.getOrDefault(false)) return

            var text = node.text?.toString()?.trim().orEmpty().take(72)
            val desc = node.contentDescription?.toString()?.trim().orEmpty().take(72)
            val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching { node.hintText?.toString()?.trim().orEmpty().take(48) }.getOrDefault("")
            } else ""
            val viewId = node.viewIdResourceName?.substringAfter(":id/")?.trim().orEmpty().take(40)
            val clsShort = node.className?.toString()?.substringAfterLast('.')?.trim().orEmpty()
            val clickable = node.isClickable
            val editable = node.isEditable || clsShort.contains("EditText", true) || clsShort.contains("AutoComplete", true)
            val focused = node.isFocused
            @Suppress("DEPRECATION")
            val selected = node.isSelected || node.isChecked
            val scrollable = node.isScrollable

            // For editable inputs, infer adjacent sibling/parent label ("To", "Subject", "Compose email")
            val fieldLabel = if (editable && hint.isEmpty() && desc.isEmpty()) {
                findAdjacentLabel(node)
            } else {
                ""
            }

            // Enrich unlabeled clickable cards/rows with compact child text (search results & product cards)
            if (clickable && text.isEmpty() && desc.isEmpty() && !editable) {
                val childText = collectCompactChildText(node, maxDepth = 2, maxLen = 68)
                if (childText.isNotEmpty()) text = childText
            }

            val hasLabel = text.isNotEmpty() || desc.isNotEmpty() || hint.isNotEmpty() || fieldLabel.isNotEmpty()
            val meaningful = editable || clickable || hasLabel || focused || selected || (scrollable && viewId.isNotEmpty())
            if (meaningful) {
                runCatching { node.getBoundsInScreen(rect) }
                val bounds = if (!rect.isEmpty && rect.right > rect.left && rect.bottom > rect.top) {
                    listOf(rect.left, rect.top, rect.right, rect.bottom)
                } else {
                    emptyList()
                }
                // Skip non-interactive system status-bar clutter (clock "9:41", battery %, signal icons)
                val inStatusBar = screenHeight > 0 && bounds.size == 4 && bounds[3] <= (screenHeight * 0.038f)
                if (inStatusBar && !clickable && !editable) {
                    return
                }
                val isClose = isCloseButtonLabel(text, desc, viewId) ||
                    isLikelyTopRightCloseIcon(clsShort, clickable, hasLabel, bounds, screenWidth, screenHeight)
                val role = inferSemanticRole(text, desc, hint, fieldLabel, viewId, clsShort, editable, clickable, isClose)

                // Deduplicate identical nodes (preserve distinct editable fields!)
                val dedupeKey = if (editable) {
                    "E|$viewId|$hint|$fieldLabel|${bounds.joinToString(",")}"
                } else if (bounds.size == 4) {
                    "$text|$desc|$hint|${bounds[0] / 8},${bounds[1] / 8},${bounds[2] / 8},${bounds[3] / 8}"
                } else {
                    "$text|$desc|$hint|$viewId"
                }
                if (seenKeys.add(dedupeKey)) {
                    rawNodes.add(
                        AgentUiNode(
                            id = rawNodes.size,
                            text = text,
                            desc = desc,
                            hint = hint,
                            fieldLabel = fieldLabel,
                            role = role,
                            viewId = viewId,
                            cls = clsShort,
                            clickable = clickable,
                            editable = editable,
                            focused = focused,
                            selected = selected,
                            scrollable = scrollable,
                            isCloseButton = isClose,
                            bounds = bounds
                        ) to node
                    )
                }
            }

            val count = node.childCount
            for (i in 0 until count) {
                if (rawNodes.size >= MAX_COLLECT || System.currentTimeMillis() > deadline) break
                val child = runCatching { node.getChild(i) }.getOrNull()
                if (child != null) traverse(child, depth + 1)
            }
        }

        traverse(root, 0)

        // 1. Pick the top MAX_NODES most important nodes (strongly boosting TOP search bars!)
        val topSelected = rawNodes
            .sortedByDescending { (n, _) -> nodePriority(n, keywords, screenHeight) }
            .take(maxNodes)

        // 2. Re-sort selected nodes in natural VISUAL READING ORDER (top-to-bottom, left-to-right)
        //    so the LLM immediately sees top search bars first and bottom nav tabs last!
        val visuallyOrdered = topSelected.sortedWith(
            compareBy<Pair<AgentUiNode, AccessibilityNodeInfo>>(
                { (n, _) -> if (n.bounds.size == 4) n.bounds[1] / 40 else Int.MAX_VALUE },
                { (n, _) -> if (n.bounds.size == 4) n.bounds[0] else Int.MAX_VALUE }
            )
        )

        val finalNodes = ArrayList<AgentUiNode>(visuallyOrdered.size)
        val nodeMap = LinkedHashMap<Int, AccessibilityNodeInfo>(visuallyOrdered.size)
        visuallyOrdered.forEachIndexed { idx, (node, raw) ->
            finalNodes.add(node.copy(id = idx))
            nodeMap[idx] = raw
        }

        val hash = computeScreenHash(packageName, finalNodes)
        return ExtractionResult(
            snapshot = AgentScreenSnapshot(
                packageName = packageName,
                activityName = activityName,
                screenHash = hash,
                nodes = finalNodes
            ),
            nodeMap = nodeMap
        )
    }

    /** Finds short label sibling/parent text (e.g. "To", "Cc", "Subject") for an unlabeled EditText. */
    private fun findAdjacentLabel(node: AccessibilityNodeInfo): String {
        val parent = runCatching { node.parent }.getOrNull() ?: return ""
        val count = minOf(parent.childCount, 6)
        for (i in 0 until count) {
            val sibling = runCatching { parent.getChild(i) }.getOrNull() ?: continue
            if (sibling == node) continue
            val t = sibling.text?.toString()?.trim().orEmpty()
            if (t.length in 2..24) return t
            val cd = sibling.contentDescription?.toString()?.trim().orEmpty()
            if (cd.length in 2..24) return cd
        }
        return ""
    }

    private fun collectCompactChildText(node: AccessibilityNodeInfo?, maxDepth: Int, maxLen: Int, depth: Int = 0): String {
        if (node == null || depth > maxDepth) return ""
        val parts = ArrayList<String>(4)
        var total = 0
        fun walk(n: AccessibilityNodeInfo?, d: Int) {
            if (n == null || d > maxDepth || total >= maxLen) return
            if (d > 0) {
                val t = n.text?.toString()?.trim().orEmpty()
                if (t.isNotEmpty() && t !in parts) {
                    parts.add(t)
                    total += t.length + 1
                } else {
                    val cd = n.contentDescription?.toString()?.trim().orEmpty()
                    if (cd.isNotEmpty() && cd !in parts) {
                        parts.add(cd)
                        total += cd.length + 1
                    }
                }
            }
            for (i in 0 until minOf(n.childCount, 6)) {
                if (total >= maxLen) break
                walk(runCatching { n.getChild(i) }.getOrNull(), d + 1)
            }
        }
        walk(node, 0)
        return parts.joinToString(" | ").take(maxLen)
    }

    fun nodePriority(n: AgentUiNode, goalKeywords: List<String> = emptyList(), screenHeight: Int = 0): Int {
        var p = 0
        if (n.isCloseButton) p += 150
        if (n.editable || n.role in setOf("to_field", "subject_field", "body_field", "search_field", "input")) p += 145
        if (n.focused) p += 40
        val blob = "${n.text} ${n.desc} ${n.hint} ${n.fieldLabel} ${n.viewId}".lowercase()
        val isSearchLike = SEARCH_PATTERN.containsMatchIn(blob)
        val isTopArea = screenHeight > 0 && n.bounds.size == 4 && n.bounds[1] < (screenHeight * 0.28f)
        val isBottomNav = screenHeight > 0 && n.bounds.size == 4 && n.bounds[1] > (screenHeight * 0.82f)
        if (isSearchLike) {
            p += if (isTopArea) 180 else if (isBottomNav) 60 else 125
        } else if (isTopArea && n.clickable) {
            p += 35
        }
        if (goalKeywords.isNotEmpty() && !n.editable && goalKeywords.any { blob.contains(it) }) p += 115
        if (n.text.isNotEmpty() && ACTION_PATTERN.containsMatchIn(n.text.trim())) p += 95
        if (n.selected) p += 30
        if (n.clickable) p += 50
        if (n.scrollable) p += 10
        if (n.text.isNotEmpty()) p += 20
        if (n.desc.isNotEmpty() || n.hint.isNotEmpty() || n.fieldLabel.isNotEmpty()) p += 20
        if (n.viewId.isNotEmpty()) p += 5
        return p
    }

    /** Pure deterministic SHA-256 screen hash (JVM unit-testable). */
    fun computeScreenHash(packageName: String, nodes: List<AgentUiNode>): String {
        val sb = StringBuilder(packageName)
        for (n in nodes) {
            sb.append('|').append(n.text).append(':').append(n.desc).append(':').append(n.hint)
            if (n.focused) sb.append('F')
            if (n.selected) sb.append('S')
            if (n.bounds.size == 4) {
                // Round to 16px grid so tiny 1–2px animation jitter doesn't distort hash
                sb.append('@').append(n.bounds[0] / 16).append(',').append(n.bounds[1] / 16)
                    .append(',').append(n.bounds[2] / 16).append(',').append(n.bounds[3] / 16)
            }
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(sb.toString().toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(16)
    }
}
