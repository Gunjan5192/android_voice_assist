package com.example.my_app

import kotlin.math.min

/**
 * Lightweight phonetic & fuzzy matching helpers tuned for Indian-English / Hinglish STT quirks.
 * Examples:
 * - "shrome", "krome", "crome" -> match "chrome"
 * - "watsap", "whats app" -> match "whatsapp"
 * - "by 24", "why 24", "wai 24" -> normalized to "y24"
 * - "mohit yadav y24" vs "rohit yadav y23" -> strong token + initial + code scoring
 */
object PhoneticMatcher {

    private val BATCH_CODE_PREFIX_REGEX = Regex(
        """\b(?:by|why|wai|y)\s*(\d{2})\b""",
        RegexOption.IGNORE_CASE
    )
    private val B_CODE_REGEX = Regex("""\b(?:bee|b)\s*(\d{2})\b""", RegexOption.IGNORE_CASE)

    fun normalizeCompact(raw: String): String =
        normalizeBatchCodes(raw).lowercase().replace(Regex("[^a-z0-9]"), "")

    fun normalizeBatchCodes(raw: String): String {
        var s = raw.trim()
        s = BATCH_CODE_PREFIX_REGEX.replace(s) { "y${it.groupValues[1]}" }
        s = B_CODE_REGEX.replace(s) { "b${it.groupValues[1]}" }
        return s
    }

    fun tokenize(raw: String): List<String> =
        normalizeBatchCodes(raw)
            .lowercase()
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .split(Regex("\\s+"))
            .filter { it.isNotEmpty() }

    /**
     * Simplified phonetic key:
     * - Normalizes common STT consonant swaps (sh/ch/sch -> k? No: map both chrome/shrome/crome nicely)
     * - Strips weak vowels after the first character and collapses duplicates.
     */
    fun phoneticKey(raw: String): String {
        val clean = normalizeCompact(raw)
        if (clean.isEmpty()) return ""
        var s = clean
            .replace("ph", "f")
            .replace("ck", "k")
            .replace("kh", "k")
            .replace("gh", "g")
            .replace("th", "t")
            .replace("dh", "d")
            .replace("bh", "b")
            .replace("sh", "s")
            .replace("ch", "k")
            .replace("qu", "k")
            .replace("q", "k")
            .replace("w", "v")
            .replace("z", "s")
            .replace("c", "k")
            .replace("y", "i")
        // Collapse consecutive duplicate chars
        val dedup = StringBuilder()
        for (ch in s) {
            if (dedup.isEmpty() || dedup.last() != ch) dedup.append(ch)
        }
        val d = dedup.toString()
        if (d.length <= 2) return d
        // Keep first char + consonants/digits (drop interior vowels a/e/i/o/u/h)
        val out = StringBuilder().append(d[0])
        for (i in 1 until d.length) {
            val ch = d[i]
            if (ch !in "aeiouh") out.append(ch)
        }
        return out.toString()
    }

    /**
     * Computes a "rime" (suffix without leading consonant sound) so STT initial-consonant swaps
     * like "shrome" vs "chrome" or "krome" vs "chrome" score very high when the rest matches.
     */
    fun dropLeadingConsonantCluster(raw: String): String {
        val clean = normalizeCompact(raw)
        if (clean.length <= 3) return clean
        val idx = clean.indexOfFirst { it in "aeiou" }
        return if (idx in 1..3) {
            clean.substring(idx)
        } else {
            clean.drop(1)
        }
    }

    fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        val prev = IntArray(b.length + 1) { it }
        val curr = IntArray(b.length + 1)
        for (i in a.indices) {
            curr[0] = i + 1
            for (j in b.indices) {
                val cost = if (a[i] == b[j]) 0 else 1
                curr[j + 1] = min(min(curr[j] + 1, prev[j + 1] + 1), prev[j] + cost)
            }
            for (j in prev.indices) prev[j] = curr[j]
        }
        return prev[b.length]
    }

    /** Similarity ratio in [0.0, 1.0]. */
    fun similarity(a: String, b: String): Double {
        if (a.isEmpty() && b.isEmpty()) return 1.0
        val maxLen = maxOf(a.length, b.length)
        if (maxLen == 0) return 0.0
        return (1.0 - levenshtein(a, b).toDouble() / maxLen.toDouble()).coerceIn(0.0, 1.0)
    }

    /** Checks if two tokens look like an alphanumeric code/batch suffix (e.g. y24, y23, 24, b21). */
    fun isCodeToken(token: String): Boolean = token.any { it.isDigit() }
}
