package com.example.my_app

import android.content.Context
import android.content.Intent
import org.json.JSONObject

/**
 * Caches and fuzzy/phonetically matches all launchable apps on Android 11-15
 * (requires QUERY_ALL_PACKAGES + MAIN/LAUNCHER <queries> in AndroidManifest.xml).
 *
 * Also maps common natural-language device aliases (e.g., "torch" -> flashlight,
 * "hotspot"/"wifi" -> settings, "selfie" -> front camera) so "open torch" never fails
 * with "App not found".
 */
object AppLauncherResolver {

    data class AppEntry(
        val label: String,
        val normalizedLabel: String,
        val packageName: String
    )

    data class DeviceActionAlias(
        val intent: String,
        val params: JSONObject,
        val ttsReply: String
    )

    // Well-known STT mishearings -> canonical app names/packages
    private val PHONETIC_APP_ALIASES: Map<String, List<String>> = mapOf(
        "chrome" to listOf("shrome", "krome", "crome", "grome", "chrom", "googlechrome", "browser"),
        "youtube" to listOf("utube", "youtueb", "youtub", "ytube", "yt"),
        "whatsapp" to listOf("watsap", "whatsap", "watsapp", "whatapp", "wa"),
        "instagram" to listOf("insta", "instagarm", "instgram", "istagram", "ig"),
        "spotify" to listOf("spotyfi", "spotifi", "spodify"),
        "uber" to listOf("ubar", "oober", "uberr", "ubr"),
        "maps" to listOf("googlemaps", "gmaps", "map", "navigation"),
        "gmail" to listOf("gemail", "jeemail", "email", "mail"),
        "telegram" to listOf("tele", "teligram", "telegarm"),
        "snapchat" to listOf("snap", "snapcat"),
        "flipkart" to listOf("flipcart", "flipcard"),
        "amazon" to listOf("amzon", "amazen"),
        "zomato" to listOf("zometo", "jometo", "zomoto"),
        "swiggy" to listOf("swigy", "swigi"),
        "blinkit" to listOf("blanket", "blinket", "blinkit", "blink", "grofers", "grofer"),
        "zepto" to listOf("jepto", "zapto", "zeptoapp"),
        "bigbasket" to listOf("bigbaskit", "bbnow"),
        "rapido" to listOf("rapedo", "rapdo"),
        "ola" to listOf("olacabs", "olacab"),
        "paytm" to listOf("paytem", "patym"),
        "phonepe" to listOf("phonepay", "fonpe", "phonep"),
        "gpay" to listOf("googlepay", "jipay", "gpe"),
        "netflix" to listOf("netflex", "netflx"),
        "calculator" to listOf("calc", "calculater", "calci"),
        "calendar" to listOf("calender", "cal"),
        "clock" to listOf("alarm", "timer")
    )

    @Volatile
    private var cachedApps: List<AppEntry> = emptyList()
    @Volatile
    private var lastRefreshMs: Long = 0L
    private const val CACHE_TTL_MS = 60_000L

    fun normalize(raw: String): String = PhoneticMatcher.normalizeCompact(raw)

    /** Resolves natural-language device aliases like "open torch" -> toggle_flashlight(true). */
    fun resolveDeviceAlias(query: String, enable: Boolean = true): DeviceActionAlias? {
        val norm = normalize(query)
        if (norm.isEmpty()) return null
        return when {
            norm in setOf("torch", "flashlight", "flash", "light", "tork", "torc", "flaslight", "fleshlight", "torchlight") ->
                DeviceActionAlias(
                    intent = "toggle_flashlight",
                    params = JSONObject().put("enabled", enable),
                    ttsReply = if (enable) "Flashlight on" else "Flashlight off"
                )
            norm in setOf("camera", "cam", "photo", "pic", "picture", "kemera") ->
                DeviceActionAlias(
                    intent = "open_camera",
                    params = JSONObject().put("lens", "back"),
                    ttsReply = ""
                )
            norm in setOf("selfie", "selfiecamera", "frontcamera", "frontcam") ->
                DeviceActionAlias(
                    intent = "open_camera",
                    params = JSONObject().put("lens", "front"),
                    ttsReply = ""
                )
            norm in setOf("wifi", "wifisettings", "internet", "network") ->
                DeviceActionAlias(
                    intent = "open_settings",
                    params = JSONObject().put("setting", "wifi"),
                    ttsReply = "Opening wifi"
                )
            norm in setOf("mobiledata", "cellular", "data") ->
                DeviceActionAlias(
                    intent = "open_settings",
                    params = JSONObject().put("setting", "mobile_data"),
                    ttsReply = "Opening mobile data"
                )
            norm in setOf("bluetooth", "bt", "blutooth") ->
                DeviceActionAlias(
                    intent = "open_settings",
                    params = JSONObject().put("setting", "bluetooth"),
                    ttsReply = "Opening bluetooth"
                )
            norm in setOf("display", "brightness", "screen") ->
                DeviceActionAlias(
                    intent = "open_settings",
                    params = JSONObject().put("setting", "display"),
                    ttsReply = "Opening display"
                )
            norm in setOf("sound", "audio", "ringtone", "volume") ->
                DeviceActionAlias(
                    intent = "open_settings",
                    params = JSONObject().put("setting", "sound"),
                    ttsReply = "Opening sound"
                )
            norm in setOf("settings", "setting", "systemsettings") ->
                DeviceActionAlias(
                    intent = "open_settings",
                    params = JSONObject().put("setting", "general"),
                    ttsReply = "Opening settings"
                )
            else -> null
        }
    }

    fun getLaunchableApps(context: Context, forceRefresh: Boolean = false): List<AppEntry> {
        val now = System.currentTimeMillis()
        val existing = cachedApps
        if (!forceRefresh && existing.isNotEmpty() && (now - lastRefreshMs) < CACHE_TTL_MS) {
            return existing
        }
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching { pm.queryIntentActivities(intent, 0) }.getOrDefault(emptyList())
        val uniqueByPkg = LinkedHashMap<String, AppEntry>()
        for (info in resolved) {
            val pkg = info.activityInfo?.packageName ?: continue
            val label = runCatching { info.loadLabel(pm).toString().trim() }.getOrDefault("").ifBlank { pkg }
            uniqueByPkg.putIfAbsent(pkg, AppEntry(label, normalize(label), pkg))
        }
        val sorted = uniqueByPkg.values.sortedBy { it.label.lowercase() }
        cachedApps = sorted
        lastRefreshMs = now
        return sorted
    }

    fun resolveBestApp(context: Context, query: String, hypotheses: List<String> = emptyList()): AppEntry? {
        val apps = getLaunchableApps(context)
        if (apps.isEmpty()) return null
        val cleaned = (listOf(query) + hypotheses.map { LocalFastPathRouter.stripActionPrefix(it) })
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
        return findBestMatch(apps, cleaned)
    }

    /**
     * Pure matcher (JVM unit-testable):
     * 1. Exact normalized match
     * 2. Known phonetic alias expansion ("shrome" -> "chrome", "watsap" -> "whatsapp")
     * 3. StartsWith / Contains / Reverse-contains
     * 4. Composite Levenshtein + phonetic key + rime similarity (handles initial-consonant mishearings)
     */
    fun findBestMatch(apps: List<AppEntry>, queries: List<String>): AppEntry? {
        if (apps.isEmpty() || queries.isEmpty()) return null

        val expanded = mutableListOf<String>()
        for (raw in queries) {
            val norm = normalize(raw)
            if (norm.isEmpty()) continue
            if (norm !in expanded) expanded.add(norm)
            for ((canonical, mishearings) in PHONETIC_APP_ALIASES) {
                if (norm == canonical || mishearings.contains(norm) ||
                    mishearings.any { it.length >= 4 && PhoneticMatcher.levenshtein(norm, it) <= 1 }
                ) {
                    if (canonical !in expanded) expanded.add(canonical)
                }
            }
        }
        if (expanded.isEmpty()) return null

        // 1. Exact normalized match
        for (q in expanded) {
            apps.firstOrNull { it.normalizedLabel == q }?.let { return it }
        }
        // 2. StartsWith
        for (q in expanded) {
            if (q.length >= 2) {
                apps.filter { it.normalizedLabel.startsWith(q) }
                    .minByOrNull { it.normalizedLabel.length }
                    ?.let { return it }
            }
        }
        // 3. Contains (shortest matching label)
        for (q in expanded) {
            if (q.length >= 3) {
                apps.filter { it.normalizedLabel.contains(q) }
                    .minByOrNull { it.normalizedLabel.length }
                    ?.let { return it }
            }
        }
        // 4. Reverse contains ("uberapp" -> "uber")
        for (q in expanded) {
            apps.filter { it.normalizedLabel.length >= 3 && q.contains(it.normalizedLabel) }
                .maxByOrNull { it.normalizedLabel.length }
                ?.let { return it }
        }
        // 5. Phonetic + Levenshtein + rime scoring (catches "shrome" -> "chrome", "krome" -> "chrome", etc.)
        var bestEntry: AppEntry? = null
        var bestScore = 0.0
        for (q in expanded) {
            val qKey = PhoneticMatcher.phoneticKey(q)
            val qRime = PhoneticMatcher.dropLeadingConsonantCluster(q)
            for (app in apps) {
                val a = app.normalizedLabel
                if (a.length < 2) continue
                val aKey = PhoneticMatcher.phoneticKey(a)
                val aRime = PhoneticMatcher.dropLeadingConsonantCluster(a)

                val editSim = PhoneticMatcher.similarity(q, a)
                val keySim = PhoneticMatcher.similarity(qKey, aKey)
                val rimeBonus = if (qRime.length >= 3 && qRime == aRime) 0.25 else 0.0
                val dist = PhoneticMatcher.levenshtein(q, a)
                val maxAllowedDist = when {
                    q.length <= 3 -> 1
                    q.length <= 6 -> 2
                    else -> 3
                }

                // Exact phonetic key match or high edit/rime similarity
                val exactKeyMatch = (qKey.length >= 3 && qKey == aKey)
                val score = maxOf(editSim, keySim * 0.92) + rimeBonus + (if (exactKeyMatch) 0.2 else 0.0)

                val passes = exactKeyMatch ||
                    dist <= maxAllowedDist ||
                    (qRime.length >= 4 && qRime == aRime && editSim >= 0.6)

                if (passes && score >= 0.62 && score > bestScore) {
                    bestScore = score
                    bestEntry = app
                }
            }
        }
        return bestEntry
    }

    fun clearCache() {
        cachedApps = emptyList()
        lastRefreshMs = 0L
    }
}
