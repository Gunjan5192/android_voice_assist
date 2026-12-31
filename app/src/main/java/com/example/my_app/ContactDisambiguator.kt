package com.example.my_app

/**
 * Fast-path Hinglish + English ordinal and name matcher for multi-contact disambiguation.
 * Runs locally with zero LLM latency.
 */
object ContactDisambiguator {

    private val ORDINAL_WORDS: Map<String, Int> = mapOf(
        // 1st
        "1" to 0, "one" to 0, "first" to 0, "1st" to 0,
        "pehla" to 0, "pehle" to 0, "phle" to 0, "pahla" to 0, "ek" to 0,
        "fast" to 0, "firs" to 0, "forst" to 0, "won" to 0,
        // 2nd
        "2" to 1, "two" to 1, "second" to 1, "2nd" to 1,
        "dusra" to 1, "doosra" to 1, "dusre" to 1, "doosre" to 1, "do" to 1,
        "secnd" to 1, "too" to 1, "tu" to 1,
        // 3rd
        "3" to 2, "three" to 2, "third" to 2, "3rd" to 2,
        "teesra" to 2, "tisra" to 2, "teesre" to 2, "teen" to 2,
        "thrd" to 2, "tree" to 2,
        // 4th
        "4" to 3, "four" to 3, "fourth" to 3, "4th" to 3,
        "chautha" to 3, "chotha" to 3, "chauthe" to 3, "char" to 3, "chaar" to 3,
        "forth" to 3, "for" to 3,
        // 5th
        "5" to 4, "five" to 4, "fifth" to 4, "5th" to 4,
        "panchwa" to 4, "paanchwa" to 4, "panchva" to 4, "paanchva" to 4, "panch" to 4, "paanch" to 4,
        "fith" to 4,
        // 6th - 10th
        "6" to 5, "six" to 5, "sixth" to 5, "6th" to 5, "chhatha" to 5,
        "7" to 6, "seven" to 6, "seventh" to 6, "7th" to 6, "saatva" to 6,
        "8" to 7, "eight" to 7, "eighth" to 7, "8th" to 7, "aathva" to 7,
        "9" to 8, "nine" to 8, "ninth" to 8, "9th" to 8,
        "10" to 9, "ten" to 9, "tenth" to 9, "10th" to 9
    )

    private val LAST_WORDS = setOf("last", "aakhri", "akhri", "aakhiri")

    private val FILLER_WORDS = setOf(
        "call", "dial", "ring", "pick", "select", "choose", "message", "text", "send", "to",
        "open", "go", "with", "the", "number", "num", "no", "option", "choice", "contact",
        "person", "one", "wala", "vala", "waala", "wale", "please", "plz", "bro", "bhai",
        "okay", "ok", "yes", "yeah", "uh", "um", "hey", "is", "it", "ko", "karo"
    )

    fun parseOrdinalIndex(utterance: String, total: Int): Int? {
        if (total <= 0) return null
        val tokens = utterance
            .lowercase()
            .replace("#", " ")
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .split(Regex("\\s+"))
            .filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return null

        val core = tokens.filter { it !in FILLER_WORDS }
        if (core.size == 1) {
            val tok = core[0]
            if (tok in LAST_WORDS) return total - 1
            val idx = ORDINAL_WORDS[tok]
            if (idx != null && idx in 0 until total) return idx
        }

        // Handle bare "one" / "one please"
        if (core.isEmpty() && tokens.any { it == "one" }) {
            return 0
        }

        // Handle short phrases like "phle wala call karo", "ek number", "last wala", "dusra wala"
        if (tokens.size <= 5) {
            for (tok in tokens) {
                if (tok in LAST_WORDS) return total - 1
                if (tok != "one" && tok != "to" && tok != "for") {
                    val idx = ORDINAL_WORDS[tok]
                    if (idx != null && idx in 0 until total) return idx
                }
            }
        }
        return null
    }

    /** Strips Hinglish & English command/filler tokens (e.g., "sharma wala" -> "sharma"). */
    fun cleanNameQuery(utterance: String): String {
        val stripped = LocalFastPathRouter.stripActionPrefix(utterance)
        return stripped
            .replace(Regex("""\b(?:wala|vala|waala|wale|ko\s+call\s+karo|call\s+karo|please|bro|bhai)\b""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    fun matchChoice(utterance: String, candidates: List<ContactCandidate>): ContactCandidate? {
        if (candidates.isEmpty()) return null
        // 1. Check Hinglish + English ordinals first
        parseOrdinalIndex(utterance, candidates.size)?.let { return candidates[it] }

        // 2. Clean name query ("call rahul sharma" -> "rahul sharma", "sharma wala" -> "sharma")
        val cleanedName = cleanNameQuery(utterance)
        val normQuery = PhoneticMatcher.normalizeCompact(cleanedName)
        if (normQuery.isNotEmpty()) {
            // Exact normalized full display name
            candidates.firstOrNull { PhoneticMatcher.normalizeCompact(it.displayName) == normQuery }?.let { return it }

            // Exact token match (e.g., "sharma" -> "Rahul Sharma")
            val qTokens = PhoneticMatcher.tokenize(cleanedName).filter { it.length >= 2 }
            if (qTokens.isNotEmpty()) {
                val tokenMatches = candidates.filter { c ->
                    val cTokens = PhoneticMatcher.tokenize(c.displayName)
                    qTokens.all { qt -> cTokens.any { it == qt } }
                }
                if (tokenMatches.size == 1) return tokenMatches.first()
                if (tokenMatches.isNotEmpty()) return tokenMatches.minByOrNull { it.displayName.length }
            }
        }

        // 3. Fuzzy fallback across ContactResolver scoring
        return ContactResolver.rankCandidates(candidates, listOf(cleanedName, utterance)).firstOrNull()
    }

    fun matchAcrossHypotheses(hypotheses: List<String>, candidates: List<ContactCandidate>): ContactCandidate? =
        hypotheses.firstNotNullOfOrNull { matchChoice(it, candidates) }

    fun formatPrompt(candidates: List<ContactCandidate>): String {
        val count = candidates.size
        return "Found $count contacts. Which one?"
    }
}
