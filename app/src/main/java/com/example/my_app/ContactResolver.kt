package com.example.my_app

import android.content.Context
import android.provider.ContactsContract
import java.util.Locale

/**
 * Resolves contact names from ContactsContract with deduplication and token-weighted fuzzy ranking.
 *
 * Key fixes:
 * - Strips action prefixes ("call", "dial", "message") from speech hypotheses before matching.
 * - Normalizes Indian-accent STT batch codes ("by 24" / "why 24" -> "y24").
 * - Heavily weights the first distinguishing token (so "Mohit Yadav Y24" clearly beats "Rohit Yadav Y23")
 *   and penalizes batch/year code mismatches (y24 vs y23).
 * - Picks a single winner automatically when there is a clear score margin, and only triggers
 *   disambiguation when multiple contacts genuinely tie or match closely.
 */
object ContactResolver {

    sealed class Result {
        data object NotFound : Result()
        data class Single(val candidate: ContactCandidate) : Result()
        data class Multiple(val candidates: List<ContactCandidate>) : Result()
        data object PermissionMissing : Result()
    }

    data class ScoredCandidate(
        val candidate: ContactCandidate,
        val score: Int
    )

    fun resolve(
        context: Context,
        queryName: String,
        hypotheses: List<String> = emptyList(),
        countryIso: String = Locale.getDefault().country
    ): Result {
        val cleanedQueries = (listOf(queryName) + hypotheses.map { LocalFastPathRouter.stripActionPrefix(it) })
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
        if (cleanedQueries.isEmpty()) return Result.NotFound

        val allEntries = LinkedHashMap<String, ContactCandidate>()
        val cursor = try {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                ),
                null,
                null,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC"
            )
        } catch (_: SecurityException) {
            return Result.PermissionMissing
        } catch (_: Exception) {
            return Result.NotFound
        }

        cursor?.use { c ->
            while (c.moveToNext()) {
                val displayName = c.getString(0)?.trim().orEmpty()
                val rawNumber = c.getString(1)?.trim().orEmpty()
                if (displayName.isBlank()) continue
                val normalized = PhoneNumberNormalizer.normalize(rawNumber, countryIso) ?: continue
                val dedupKey = "${displayName.lowercase()}|${normalized.e164}"
                allEntries.putIfAbsent(
                    dedupKey,
                    ContactCandidate(
                        displayName = displayName,
                        rawNumber = rawNumber,
                        e164Number = normalized.e164,
                        whatsappDigits = normalized.whatsappDigits
                    )
                )
            }
        }

        val scored = rankCandidatesWithScores(allEntries.values.toList(), cleanedQueries)
        if (scored.isEmpty()) return Result.NotFound
        if (scored.size == 1) return Result.Single(scored.first().candidate)

        val top = scored[0]
        val second = scored[1]
        // Clear winner by score margin -> execute directly without confusing user with unrelated names
        val clearMargin = (top.score >= 85 && (top.score - second.score) >= 20) ||
            (top.score >= 180 && second.score < 160)
        if (clearMargin) {
            return Result.Single(top.candidate)
        }

        // Only keep close competitors within reasonable margin of top score
        val closeMatches = scored.filter { it.score >= top.score - 25 }.take(8).map { it.candidate }
        return if (closeMatches.size == 1) {
            Result.Single(closeMatches.first())
        } else {
            Result.Multiple(closeMatches)
        }
    }

    /** Pure fuzzy ranker returning candidates sorted best-first (JVM unit-testable). */
    fun rankCandidates(all: List<ContactCandidate>, queries: List<String>): List<ContactCandidate> =
        rankCandidatesWithScores(all, queries).map { it.candidate }

    fun rankCandidatesWithScores(all: List<ContactCandidate>, queries: List<String>): List<ScoredCandidate> {
        if (all.isEmpty() || queries.isEmpty()) return emptyList()

        val bestByNumber = LinkedHashMap<String, ScoredCandidate>()

        for (candidate in all) {
            val cNorm = PhoneticMatcher.normalizeCompact(candidate.displayName)
            val cTokens = PhoneticMatcher.tokenize(candidate.displayName)
            if (cNorm.isEmpty() || cTokens.isEmpty()) continue

            var bestScore = 0
            for (rawQ in queries) {
                val qNorm = PhoneticMatcher.normalizeCompact(rawQ)
                val qTokens = PhoneticMatcher.tokenize(rawQ)
                if (qNorm.isEmpty() || qTokens.isEmpty()) continue

                val score = scorePair(qNorm, qTokens, cNorm, cTokens)
                if (score > bestScore) bestScore = score
            }

            if (bestScore >= 55) {
                val existing = bestByNumber[candidate.e164Number]
                if (existing == null || bestScore > existing.score) {
                    bestByNumber[candidate.e164Number] = ScoredCandidate(candidate, bestScore)
                }
            }
        }

        return bestByNumber.values.sortedByDescending { it.score }
    }

    private fun scorePair(
        qNorm: String,
        qTokens: List<String>,
        cNorm: String,
        cTokens: List<String>
    ): Int {
        // 1. Exact full normalized match (e.g., "mohit yadav y24" or "mohit yadav by 24" -> "mohityadavy24")
        if (qNorm == cNorm) return 220

        var score = 0
        val qFirst = qTokens.first()
        val cFirst = cTokens.first()

        // 2. First distinguishing token scoring (critical for Mohit vs Rohit!)
        val firstExact = (qFirst == cFirst)
        val firstStartsWith = !firstExact && (cFirst.startsWith(qFirst) || qFirst.startsWith(cFirst)) && qFirst.length >= 3
        val firstPhonetic = !firstExact && PhoneticMatcher.phoneticKey(qFirst) == PhoneticMatcher.phoneticKey(cFirst)
        val firstDist = PhoneticMatcher.levenshtein(qFirst, cFirst)

        when {
            firstExact -> score += 80
            firstStartsWith -> score += 55
            firstPhonetic -> score += 50
            firstDist == 1 && qFirst.length >= 4 -> score += 22 // Penalized heavily vs exact!
            else -> {
                // Check if query's first token matches another contact token (e.g. searching by surname "Yadav")
                val anyExactOther = cTokens.any { it == qFirst }
                if (anyExactOther) score += 45 else score -= 25
            }
        }

        // 3. Multi-token matching & batch/code scoring (y24 vs y23, 24 vs 23)
        val qCodes = qTokens.filter { PhoneticMatcher.isCodeToken(it) }
        val cCodes = cTokens.filter { PhoneticMatcher.isCodeToken(it) }
        if (qCodes.isNotEmpty()) {
            val matchedCodes = qCodes.count { qc ->
                cCodes.any { cc ->
                    cc == qc || cc.endsWith(qc) || qc.endsWith(cc)
                }
            }
            if (matchedCodes > 0) {
                score += matchedCodes * 55
            } else if (cCodes.isNotEmpty()) {
                // Explicit batch code mismatch (e.g. user said y24, contact has y23)!
                score -= 60
            } else {
                score -= 20
            }
        }

        // 4. Remaining non-code tokens
        val remainingQuery = qTokens.drop(1).filter { !PhoneticMatcher.isCodeToken(it) }
        var matchedRemaining = 0
        for (qt in remainingQuery) {
            when {
                cTokens.any { it == qt } -> {
                    score += 35
                    matchedRemaining++
                }
                cTokens.any { it.startsWith(qt) && qt.length >= 3 } -> {
                    score += 22
                    matchedRemaining++
                }
                cTokens.any { PhoneticMatcher.phoneticKey(it) == PhoneticMatcher.phoneticKey(qt) && qt.length >= 3 } -> {
                    score += 20
                    matchedRemaining++
                }
                cTokens.any { PhoneticMatcher.levenshtein(qt, it) <= 1 && qt.length >= 4 } -> {
                    score += 12
                }
            }
        }

        // Bonus when every token in the query matched a token in the contact
        if (qTokens.size >= 2 && firstExact && matchedRemaining == remainingQuery.size &&
            (qCodes.isEmpty() || qCodes.all { qc -> cCodes.any { cc -> cc == qc || cc.endsWith(qc) } })
        ) {
            score += 45
        }

        // 5. Fallback substring / full similarity bonus
        if (qNorm.length >= 3 && cNorm.contains(qNorm) && score < 70) {
            score = maxOf(score, 68)
        }
        val fullSim = PhoneticMatcher.similarity(qNorm, cNorm)
        if (fullSim >= 0.78 && firstExact) {
            score += (fullSim * 20).toInt()
        }

        return score
    }
}
