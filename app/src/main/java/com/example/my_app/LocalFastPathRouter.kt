package com.example.my_app

import org.json.JSONObject

/**
 * Deterministic ultra-low-latency local router on Android.
 * Understands natural synonyms ("open torch" -> flashlight on), phonetic/Hinglish ordinals
 * ("first one", "1st one", "fast one", "pehla", "call 4th", "last"), and strips command prefixes
 * for clean app/contact fuzzy resolution.
 */
object LocalFastPathRouter {

    sealed class RouteResult {
        data object Cancel : RouteResult()
        data object Confirm : RouteResult()
        data class EditDraft(val newMessageValue: String) : RouteResult()
        data class AgentGoal(
            val targetApp: String,
            val query: String,
            val originalGoal: String
        ) : RouteResult()
        data class LocalIntent(
            val intent: String,
            val params: JSONObject,
            val riskLevel: RiskLevel,
            val ttsReply: String,
            val silentHandoff: Boolean = false
        ) : RouteResult()
    }

    private val ORDINAL_WORDS: Map<String, Int> = mapOf(
        // 1st (English + common STT mishearings + Hinglish)
        "first" to 0, "1st" to 0, "one" to 0, "1" to 0, "fast" to 0, "firs" to 0,
        "forst" to 0, "won" to 0, "pehla" to 0, "pahla" to 0, "pehle" to 0, "ek" to 0,
        // 2nd
        "second" to 1, "2nd" to 1, "two" to 1, "2" to 1, "secnd" to 1, "too" to 1,
        "tu" to 1, "dusra" to 1, "doosra" to 1, "dusre" to 1, "do" to 1,
        // 3rd
        "third" to 2, "3rd" to 2, "three" to 2, "3" to 2, "thrd" to 2, "tree" to 2,
        "tisra" to 2, "teesra" to 2, "teen" to 2,
        // 4th
        "fourth" to 3, "4th" to 3, "four" to 3, "4" to 3, "forth" to 3, "for" to 3,
        "chautha" to 3, "chotha" to 3, "chaar" to 3, "char" to 3,
        // 5th
        "fifth" to 4, "5th" to 4, "five" to 4, "5" to 4, "fith" to 4,
        "panchva" to 4, "paanchva" to 4, "panch" to 4, "paanch" to 4,
        // 6th - 10th
        "sixth" to 5, "6th" to 5, "six" to 5, "6" to 5, "chhatha" to 5,
        "seventh" to 6, "7th" to 6, "seven" to 6, "7" to 6, "saatva" to 6,
        "eighth" to 7, "8th" to 7, "eight" to 7, "8" to 7, "aathva" to 7,
        "ninth" to 8, "9th" to 8, "nine" to 8, "9" to 8,
        "tenth" to 9, "10th" to 9, "ten" to 9, "10" to 9
    )

    private val ORDINAL_FILLER_TOKENS = setOf(
        "call", "dial", "ring", "pick", "select", "choose", "message", "text", "send", "to",
        "open", "go", "with", "the", "number", "num", "no", "option", "choice", "contact",
        "person", "one", "wala", "vala", "please", "plz", "bro", "bhai", "okay", "ok",
        "yes", "yeah", "uh", "um", "hey", "is", "it"
    )

    private val ACTION_PREFIX_REGEX = Regex(
        """^\s*(?:please\s+|hey\s+|ok\s+)?(?:open|launch|start|run|call|dial|ring|whatsapp|message|msg|text|send\s+(?:a\s+)?(?:whatsapp\s+)?(?:message|msg|text)\s+to|kholo)\s+""",
        RegexOption.IGNORE_CASE
    )

    private val RE_NON_MESSAGE_FEEDBACK = Regex(
        """\b(don'?t\s+repeat|stop\s+talking|be\s+quiet|shut\s+up|repeat\s+the\s+number|read\s+the\s+number)\b""",
        RegexOption.IGNORE_CASE
    )

    private val RE_WA_VIDEO_CALL = Regex(
        """^\s*(?:please\s+)?(?:make\s+a\s+)?(?:(?:video\s+call|whatsapp\s+video\s+call|vc)\s+(?:to\s+)?(.+?)(?:\s+(?:on|in|via|from)\s+whatsapp)?|call\s+(?:to\s+)?(.+?)\s+(?:on|in|via|from)\s+whatsapp\s+video)\s*[.!?]*\s*$""",
        RegexOption.IGNORE_CASE
    )
    private val RE_WA_AUDIO_CALL = Regex(
        """^\s*(?:please\s+)?(?:make\s+a\s+)?(?:(?:audio\s+call|voice\s+call|call)\s+(?:to\s+)?(.+?)\s+(?:on|in|via|from)\s+whatsapp(?:\s+audio|\s+voice)?|whatsapp\s+(?:audio\s+|voice\s+)?call\s+(?:to\s+)?(.+?))\s*[.!?]*\s*$""",
        RegexOption.IGNORE_CASE
    )
    private val RE_IN_APP_ACTION = Regex(
        """^\s*(?:please\s+)?(?:search(?:\s+for)?|ask(?:\s+about)?|find|look\s+up|check|browse)\s+(.+?)\s+(?:on|in|inside)\s+([a-zA-Z0-9][a-zA-Z0-9\s.'-]{1,28})\s*[.!?]*\s*$""",
        RegexOption.IGNORE_CASE
    )
    private val WEB_PLATFORM_NAMES = setOf("google", "chrome", "browser", "web", "internet", "online")
    private val RE_CALL = Regex("""^\s*(?:please\s+)?(?:call|ring|phone)\s+(?:to\s+)?(.+?)\s*[.!?]*\s*$""", RegexOption.IGNORE_CASE)
    private val RE_DIAL = Regex("""^\s*(?:please\s+)?dial\s+(.+?)\s*[.!?]*\s*$""", RegexOption.IGNORE_CASE)
    private val RE_PLAY_THIS_VIDEO = Regex(
        """^\s*(?:please\s+)?(?:play|start|open|watch)\s+(?:this|the|that|first|1st|latest|last)?\s*video(?:\s+(?:on|in)\s+whatsapp)?\s*[.!?]*\s*$""",
        RegexOption.IGNORE_CASE
    )
    private val RE_PLAY_MEDIA = Regex("""^\s*(?:please\s+)?play\s+(.+?)(?:\s+on\s+youtube)?\s*[.!?]*\s*$""", RegexOption.IGNORE_CASE)

    // Natural-language flashlight/torch (MUST run BEFORE RE_OPEN_APP so "open torch" turns on flashlight!)
    private val RE_FLASHLIGHT_ON = Regex(
        """^\s*(?:please\s+)?(?:(?:open|turn\s+on|switch\s+on|put\s+on|enable|start|activate)\s+(?:the\s+|my\s+)?(?:flashlight|torch|flash|torch\s*light|light)|(?:flashlight|torch|flash|torch\s*light)\s+(?:on|chalu(?:\s+karo)?|start|open))\s*[.!?]*\s*$""",
        RegexOption.IGNORE_CASE
    )
    private val RE_FLASHLIGHT_OFF = Regex(
        """^\s*(?:please\s+)?(?:(?:close|turn\s+off|switch\s+off|put\s+off|disable|stop|shut\s+off|deactivate)\s+(?:the\s+|my\s+)?(?:flashlight|torch|flash|torch\s*light|light)|(?:flashlight|torch|flash|torch\s*light)\s+(?:off|band(?:\s+karo)?|stop|close))\s*[.!?]*\s*$""",
        RegexOption.IGNORE_CASE
    )

    private val RE_OPEN_SETTINGS = Regex(
        """^\s*(?:open|show|go\s+to|turn\s+on|enable)\s+(?:the\s+|my\s+)?([a-zA-Z_\s-]+?)\s*(?:settings?)?\s*[.!?]*\s*$""",
        RegexOption.IGNORE_CASE
    )
    private val RE_OPEN_APP = Regex(
        """^\s*(?:please\s+)?(?:open|launch|start|run)\s+(?:the\s+)?(.+?)\s*(?:app)?\s*[.!?]*\s*$""",
        RegexOption.IGNORE_CASE
    )
    private val RE_OPEN_APP_HINGLISH = Regex(
        """^\s*(.+?)\s+(?:kholo|khol\s+do|chalu\s+karo|open\s+karo)\s*[.!?]*\s*$""",
        RegexOption.IGNORE_CASE
    )
    private val RE_VOLUME_SET = Regex("""^\s*(?:set|keep)\s+(?:the\s+)?(?:volume|sound)\s+(?:to|at)\s+(\d{1,3})\s*%?\s*[.!?]*\s*$""", RegexOption.IGNORE_CASE)
    private val RE_VOLUME_DIR = Regex(
        """^\s*(?:(?:turn\s+|make\s+)?(?:volume|sound)\s+(up|down|louder|quieter|higher|lower)|(?:increase|raise|boost)\s+(?:the\s+)?(?:volume|sound)|(?:decrease|lower|reduce)\s+(?:the\s+)?(?:volume|sound)|louder|quieter|(mute|unmute)(?:\s+(?:volume|phone|audio|sound))?)\s*[.!?]*\s*$""",
        RegexOption.IGNORE_CASE
    )
    private val RE_MEDIA = Regex(
        """^\s*(play|pause|resume|next|previous|skip)\s*(?:music|song|track|audio|video)?\s*[.!?]*\s*$""",
        RegexOption.IGNORE_CASE
    )
    private val RE_CAMERA = Regex(
        """^\s*(?:open\s+(?:the\s+)?(front|back|rear|selfie)?\s*camera|take\s+a\s+(selfie|photo|picture|pic)|click\s+(?:a\s+)?(?:the\s+)?(photo|picture|pic|selfie))\s*[.!?]*\s*$""",
        RegexOption.IGNORE_CASE
    )
    private val RE_WA_FULL = Regex(
        """^\s*(?:send\s+(?:a\s+)?(?:whatsapp\s+)?(?:message|msg|text)\s+to|whatsapp|message|msg)\s+([a-zA-Z0-9\s.'-]{1,40}?)\s+(?:on\s+whatsapp\s+)?(?:saying|that|say|:)\s+(.+?)\s*$""",
        RegexOption.IGNORE_CASE
    )

    private val SETTINGS_ALIAS_MAP = mapOf(
        "wi-fi" to "wifi", "wi fi" to "wifi", "wifi" to "wifi",
        "mobile data" to "mobile_data", "internet" to "mobile_data", "data" to "mobile_data",
        "bluetooth" to "bluetooth", "bt" to "bluetooth",
        "display" to "display", "brightness" to "display", "screen" to "display",
        "sound" to "sound", "audio" to "sound", "volume" to "sound",
        "general" to "general"
    )

    fun stripActionPrefix(raw: String): String {
        var s = raw.trim()
        s = ACTION_PREFIX_REGEX.replaceFirst(s, "")
        s = s.replace(Regex("""\s+(?:app|kholo|please|bro|bhai)$""", RegexOption.IGNORE_CASE), "")
        return s.trim()
    }

    fun isMetaFeedback(text: String): Boolean = RE_NON_MESSAGE_FEEDBACK.containsMatchIn(text)

    /** Builds a concise spoken prompt with zero phone numbers. */
    fun formatDisambiguationPrompt(candidates: List<ContactCandidate>): String =
        ContactDisambiguator.formatPrompt(candidates)

    fun parseOrdinalIndex(utterance: String, total: Int): Int? =
        ContactDisambiguator.parseOrdinalIndex(utterance, total)

    fun matchDisambiguationChoice(utterance: String, candidates: List<ContactCandidate>): ContactCandidate? =
        ContactDisambiguator.matchChoice(utterance, candidates)

    fun levenshteinDistance(a: String, b: String): Int = PhoneticMatcher.levenshtein(a, b)

    fun route(
        rawText: String,
        hasPendingConfirmation: Boolean,
        hasActiveDraft: Boolean,
        offlineFallback: Boolean = false,
        hasScreenContext: Boolean = false,
        isOnLauncherHome: Boolean = false
    ): RouteResult? {
        val text = rawText.trim()
        if (text.isEmpty()) return null

        if (SafetyGuard.isCancelPhrase(text)) return RouteResult.Cancel
        if (hasPendingConfirmation && SafetyGuard.isConfirmPhrase(text)) return RouteResult.Confirm

        if (hasPendingConfirmation || hasActiveDraft) {
            val editVal = SafetyGuard.extractEditValue(text)
            if (!editVal.isNullOrBlank()) return RouteResult.EditDraft(editVal)
        }

        // 1. Flashlight / Torch synonyms FIRST (fixes "open torch" -> "app not found")
        if (RE_FLASHLIGHT_ON.matches(text)) {
            return RouteResult.LocalIntent(
                "toggle_flashlight",
                JSONObject().put("enabled", true),
                RiskLevel.SAFE,
                "Flashlight on",
                silentHandoff = true
            )
        }
        if (RE_FLASHLIGHT_OFF.matches(text)) {
            return RouteResult.LocalIntent(
                "toggle_flashlight",
                JSONObject().put("enabled", false),
                RiskLevel.SAFE,
                "Flashlight off",
                silentHandoff = true
            )
        }

        // Never hijack compound multi-step goals ("Open Uber and search airport") into a single open_app/call
        val isCompoundTask = Regex("""\b(?:and|then)\b|,""", RegexOption.IGNORE_CASE).containsMatchIn(text)

        // 2. WhatsApp Audio/Video Call & Regular Call / Dial
        if (!isCompoundTask) RE_WA_VIDEO_CALL.matchEntire(text)?.let { match ->
            val target = (match.groupValues[1].ifBlank { match.groupValues[2] })
                .replace(Regex("""\s+(?:on|in|via|from)\s+whatsapp$""", RegexOption.IGNORE_CASE), "")
                .trim()
            if (target.isNotEmpty() && target.length <= 45) {
                val digits = target.replace(Regex("[^0-9+]"), "")
                val params = JSONObject()
                if (digits.length >= 7 && !target.any { it.isLetter() }) params.put("phone", digits)
                else params.put("contact_name", PhoneticMatcher.normalizeBatchCodes(target))
                return RouteResult.LocalIntent("WHATSAPP_VIDEO_CALL", params, RiskLevel.CONFIRM_REQUIRED, "Video calling $target on WhatsApp?", silentHandoff = false)
            }
        }

        if (!isCompoundTask) RE_WA_AUDIO_CALL.matchEntire(text)?.let { match ->
            val target = (match.groupValues[1].ifBlank { match.groupValues[2] })
                .replace(Regex("""\s+(?:on|in|via|from)\s+whatsapp(?:\s+audio|\s+voice)?$""", RegexOption.IGNORE_CASE), "")
                .trim()
            if (target.isNotEmpty() && target.length <= 45) {
                val digits = target.replace(Regex("[^0-9+]"), "")
                val params = JSONObject()
                if (digits.length >= 7 && !target.any { it.isLetter() }) params.put("phone", digits)
                else params.put("contact_name", PhoneticMatcher.normalizeBatchCodes(target))
                return RouteResult.LocalIntent("WHATSAPP_AUDIO_CALL", params, RiskLevel.CONFIRM_REQUIRED, "Calling $target on WhatsApp?", silentHandoff = false)
            }
        }

        // Never let a WhatsApp/video call command fall into the normal phone dialer fast-path!
        if (!isCompoundTask) RE_CALL.matchEntire(text)?.let { match ->
            val target = match.groupValues[1].trim()
            val lowerTarget = target.lowercase()
            val mentionsOtherPlatform = lowerTarget.contains("whatsapp") || lowerTarget.contains("video call") ||
                lowerTarget.contains(" on ") || lowerTarget.contains(" via ")
            if (!mentionsOtherPlatform && target.isNotEmpty() && target.length <= 45) {
                val digits = target.replace(Regex("[^0-9+]"), "")
                val params = JSONObject()
                if (digits.length >= 7 && !target.any { it.isLetter() }) {
                    params.put("phone_number", digits)
                } else {
                    params.put("contact_name", PhoneticMatcher.normalizeBatchCodes(target))
                }
                return RouteResult.LocalIntent(
                    intent = "call_contact",
                    params = params,
                    riskLevel = RiskLevel.CONFIRM_REQUIRED,
                    ttsReply = "Calling $target?",
                    silentHandoff = false
                )
            }
        }

        // 2b. Generalized in-app search/action: "<action> <query> on/in <AppName>"
        //     Routes to OPEN_APP(AppName) + AgentLoopRunner instead of generic Google Search!
        if (!isCompoundTask) RE_IN_APP_ACTION.matchEntire(text)?.let { match ->
            val query = match.groupValues[1].trim()
            val rawApp = match.groupValues[2].trim()
            val appLower = rawApp.lowercase()
            if (query.isNotEmpty() && rawApp.isNotEmpty()) {
                when {
                    appLower in WEB_PLATFORM_NAMES -> {
                        return RouteResult.LocalIntent(
                            "web_search",
                            JSONObject().put("query", query),
                            RiskLevel.SAFE,
                            "Searching $query",
                            silentHandoff = true
                        )
                    }
                    appLower == "youtube" || appLower == "yt" || appLower == "utube" -> {
                        return null // Let online backend resolve YouTube or LLM handle search
                    }
                    appLower == "maps" || appLower == "google maps" -> {
                        return RouteResult.LocalIntent(
                            "maps_search",
                            JSONObject().put("query", query),
                            RiskLevel.SAFE,
                            "Searching $query",
                            silentHandoff = true
                        )
                    }
                    else -> {
                        return RouteResult.AgentGoal(
                            targetApp = rawApp,
                            query = query,
                            originalGoal = text
                        )
                    }
                }
            }
        }

        if (!isCompoundTask) RE_DIAL.matchEntire(text)?.let { match ->
            val target = match.groupValues[1].trim()
            if (target.isNotEmpty() && target.length <= 45) {
                val digits = target.replace(Regex("[^0-9+]"), "")
                val params = JSONObject()
                if (digits.length >= 7 && !target.any { it.isLetter() }) {
                    params.put("phone_number", digits)
                } else {
                    params.put("contact_name", PhoneticMatcher.normalizeBatchCodes(target))
                }
                return RouteResult.LocalIntent(
                    intent = "dial_contact",
                    params = params,
                    riskLevel = RiskLevel.SAFE,
                    ttsReply = "Dialing $target",
                    silentHandoff = true
                )
            }
        }

        // 3. Camera / Selfie
        RE_CAMERA.matchEntire(text)?.let { match ->
            val rawLens = (match.groupValues[1].ifBlank { match.groupValues[2] }.ifBlank { match.groupValues[3] }).lowercase()
            val lens = if (rawLens == "front" || rawLens == "selfie") "front" else "back"
            return RouteResult.LocalIntent("open_camera", JSONObject().put("lens", lens), RiskLevel.SAFE, "", silentHandoff = true)
        }

        // 4. Volume / Media
        RE_VOLUME_SET.matchEntire(text)?.let { match ->
            val level = match.groupValues[1].toIntOrNull()?.coerceIn(0, 100) ?: 50
            return RouteResult.LocalIntent(
                "adjust_volume",
                JSONObject().put("direction", "set").put("level", level).put("stream", "media"),
                RiskLevel.SAFE,
                "Volume $level%",
                silentHandoff = true
            )
        }

        RE_VOLUME_DIR.matchEntire(text)?.let {
            val lower = text.lowercase()
            val dir = when {
                lower.contains("unmute") -> "unmute"
                lower.contains("mute") -> "mute"
                lower.contains("down") || lower.contains("decrease") || lower.contains("lower") ||
                    lower.contains("quiet") || lower.contains("reduce") -> "down"
                else -> "up"
            }
            return RouteResult.LocalIntent(
                "adjust_volume",
                JSONObject().put("direction", dir).put("stream", "media"),
                RiskLevel.SAFE,
                "Volume $dir",
                silentHandoff = true
            )
        }

        // 4a. "play this video" / "play first video" / "play video" MUST run before generic RE_MEDIA!
        if (!isCompoundTask && RE_PLAY_THIS_VIDEO.matches(text)) {
            return RouteResult.LocalIntent(
                intent = "WHATSAPP_PLAY_VIDEO",
                params = JSONObject(),
                riskLevel = RiskLevel.SAFE,
                ttsReply = "Playing video",
                silentHandoff = true
            )
        }

        RE_MEDIA.matchEntire(text)?.let { match ->
            var cmd = match.groupValues[1].lowercase()
            if (cmd == "resume") cmd = "play"
            if (cmd == "skip") cmd = "next"
            return RouteResult.LocalIntent("media_control", JSONObject().put("command", cmd), RiskLevel.SAFE, "", silentHandoff = true)
        }

        // 4b. Auto-play YouTube song/video: only handle locally during OFFLINE fallback so online
        //     requests hit the backend to resolve a direct `video_id` (interrupts active YouTube playback!).
        if (offlineFallback && !isCompoundTask) RE_PLAY_MEDIA.matchEntire(text)?.let { match ->
            val song = match.groupValues[1].trim()
            val lowerSong = song.lowercase()
            val isGenericMedia = lowerSong in setOf("music", "song", "track", "audio", "video", "this video", "the video", "first video", "that video")
            if (song.isNotEmpty() && !isGenericMedia) {
                return RouteResult.LocalIntent(
                    intent = "PLAY_MEDIA",
                    params = JSONObject().put("query", song).put("platform", "youtube"),
                    riskLevel = RiskLevel.SAFE,
                    ttsReply = "Playing $song",
                    silentHandoff = true
                )
            }
        }

        // 5. Settings aliases ("open wifi", "open bluetooth", "turn on wifi", "open security settings")
        RE_OPEN_SETTINGS.matchEntire(text)?.let { match ->
            val rawSetting = match.groupValues[1].trim().lowercase()
            if (text.lowercase().contains("setting") &&
                (SafetyGuard.isBlockedSetting(rawSetting) || SafetyGuard.isBlockedSetting(rawSetting.replace(" ", "_")))
            ) {
                return RouteResult.LocalIntent("blocked", JSONObject().put("setting", rawSetting), RiskLevel.BLOCKED, "Blocked")
            }
            val mapped = SETTINGS_ALIAS_MAP[rawSetting]
            if (mapped != null) {
                return RouteResult.LocalIntent(
                    "open_settings",
                    JSONObject().put("setting", mapped),
                    RiskLevel.SAFE,
                    "Opening ${mapped.replace('_', ' ')}",
                    silentHandoff = true
                )
            }
        }

        // 6. Open App (also allowed on launcher home screen! Check device aliases first; skip compound tasks.)
        val allowOpenAppFastPath = !isCompoundTask && (!hasScreenContext || isOnLauncherHome)
        if (allowOpenAppFastPath) {
            val matchedAppName = RE_OPEN_APP.matchEntire(text)?.groupValues?.get(1)?.trim()
                ?: RE_OPEN_APP_HINGLISH.matchEntire(text)?.groupValues?.get(1)?.trim()
            if (!matchedAppName.isNullOrBlank() && matchedAppName.length <= 32) {
                val deviceAlias = AppLauncherResolver.resolveDeviceAlias(matchedAppName, enable = true)
                if (deviceAlias != null) {
                    return RouteResult.LocalIntent(
                        deviceAlias.intent,
                        deviceAlias.params,
                        RiskLevel.SAFE,
                        deviceAlias.ttsReply,
                        silentHandoff = true
                    )
                }
                return RouteResult.LocalIntent(
                    "open_app",
                    JSONObject().put("app_name", matchedAppName),
                    RiskLevel.SAFE,
                    "Opening $matchedAppName",
                    silentHandoff = true
                )
            }
        }

        if (offlineFallback) {
            RE_WA_FULL.matchEntire(text)?.let { match ->
                val recipient = match.groupValues[1].trim().replace(Regex("""\s+on\s+whatsapp$""", RegexOption.IGNORE_CASE), "")
                val msg = match.groupValues[2].trim().trim('\'', '"')
                if (recipient.isNotBlank() && msg.isNotBlank()) {
                    return RouteResult.LocalIntent(
                        intent = "whatsapp_send",
                        params = JSONObject().put("contact_name", recipient).put("message", msg),
                        riskLevel = RiskLevel.CONFIRM_REQUIRED,
                        ttsReply = "Send to $recipient?",
                        silentHandoff = false
                    )
                }
            }
        }

        return null
    }
}
