package com.jarvis.assistant.agent

import com.jarvis.assistant.memory.TransliterationNormalizer

/**
 * 6-layer deterministic UI element resolver:
 * 1) viewId -> 2) exact text -> 3) contentDescription ->
 * 4) bilingual Bengali <-> English / fuzzy label -> 5) hierarchy & bounds neighborhood ->
 * 6) vision escalation (screenshot to model). Raw coordinates are NEVER clicked unconfirmed.
 */
object MultiLayerElementResolver {

    enum class MatchLayer {
        VIEW_ID,
        EXACT_TEXT,
        CONTENT_DESCRIPTION,
        BILINGUAL_OR_FUZZY_TEXT,
        HIERARCHY_POSITION,
        VISION_REQUIRED
    }

    data class CandidateNode(
        val index: Int,
        val viewId: String = "",
        val text: String = "",
        val contentDescription: String = "",
        val role: String = "button",
        val hierarchyIndex: Int = index,
        val centerX: Int = 0,
        val centerY: Int = 0,
        val isEnabled: Boolean = true,
        val isEditable: Boolean = false
    )

    data class ResolutionResult(
        val matched: CandidateNode?,
        val layer: MatchLayer,
        val confidence: Float,
        val ambiguousCandidates: List<CandidateNode> = emptyList()
    )

    private val BILINGUAL_UI_SYNONYMS: Map<String, Set<String>> = buildBilingualMap()

    fun resolve(
        targetLabel: String,
        targetViewId: String = "",
        expectedRole: String = "",
        expectedCenterX: Int? = null,
        expectedCenterY: Int? = null,
        requireEditable: Boolean = false,
        candidates: List<CandidateNode>
    ): ResolutionResult {
        val eligible = candidates.filter {
            it.isEnabled && (!requireEditable || it.isEditable || it.role == "input")
        }
        if (eligible.isEmpty()) {
            return ResolutionResult(null, MatchLayer.VISION_REQUIRED, 0f)
        }

        // Layer 1: Exact viewId or `:id/<suffix>` match
        val cleanId = targetViewId.trim().lowercase()
        if (cleanId.isNotEmpty()) {
            val idSuffix = cleanId.substringAfterLast('/')
            val idMatches = eligible.filter { c ->
                val cid = c.viewId.lowercase()
                cid == cleanId || (idSuffix.length >= 3 && cid.endsWith("/$idSuffix"))
            }
            if (idMatches.size == 1) {
                return ResolutionResult(idMatches[0], MatchLayer.VIEW_ID, 0.99f)
            } else if (idMatches.size > 1) {
                pickDisambiguated(idMatches, targetLabel, expectedCenterX, expectedCenterY)?.let {
                    return ResolutionResult(it, MatchLayer.VIEW_ID, 0.94f)
                }
            }
        }

        val cleanLabel = targetLabel.trim()
        if (cleanLabel.isEmpty() || cleanLabel.equals("(no label)", ignoreCase = true)) {
            return ResolutionResult(null, MatchLayer.VISION_REQUIRED, 0f)
        }

        // Layer 2: Exact text match
        val exactText = eligible.filter { it.text.trim().equals(cleanLabel, ignoreCase = true) }
        if (exactText.size == 1) {
            return ResolutionResult(exactText[0], MatchLayer.EXACT_TEXT, 0.98f)
        } else if (exactText.size > 1) {
            val picked = pickByPositionOnly(exactText, expectedCenterX, expectedCenterY)
            return if (picked != null) {
                ResolutionResult(picked, MatchLayer.EXACT_TEXT, 0.92f)
            } else {
                ResolutionResult(null, MatchLayer.EXACT_TEXT, 0.50f, ambiguousCandidates = exactText)
            }
        }

        // Layer 3: Exact contentDescription match
        val exactDesc = eligible.filter { it.contentDescription.trim().equals(cleanLabel, ignoreCase = true) }
        if (exactDesc.size == 1) {
            return ResolutionResult(exactDesc[0], MatchLayer.CONTENT_DESCRIPTION, 0.96f)
        } else if (exactDesc.size > 1) {
            val picked = pickByPositionOnly(exactDesc, expectedCenterX, expectedCenterY)
            return if (picked != null) {
                ResolutionResult(picked, MatchLayer.CONTENT_DESCRIPTION, 0.90f)
            } else {
                ResolutionResult(null, MatchLayer.CONTENT_DESCRIPTION, 0.50f, ambiguousCandidates = exactDesc)
            }
        }

        // Layer 4: Bilingual Bengali <-> English UI dictionary & transliterated fuzzy similarity
        val equivalents = lookupBilingualEquivalents(cleanLabel)
        val bilingualMatches = eligible.mapNotNull { cand ->
            val primary = cand.text.ifBlank { cand.contentDescription }.trim()
            if (primary.isEmpty()) return@mapNotNull null
            val lowerPrimary = primary.lowercase()
            val dictHit = equivalents.any { eq -> lowerPrimary == eq || lowerPrimary.startsWith("$eq ") }
            val sim = if (dictHit) 0.93f else TransliterationNormalizer.nameSimilarity(cleanLabel, primary)
            if (sim >= 0.85f) cand to sim else null
        }.sortedByDescending { it.second }

        if (bilingualMatches.size == 1) {
            return ResolutionResult(bilingualMatches[0].first, MatchLayer.BILINGUAL_OR_FUZZY_TEXT, bilingualMatches[0].second)
        } else if (bilingualMatches.size > 1) {
            val top = bilingualMatches[0]
            val second = bilingualMatches[1]
            if (top.second - second.second >= 0.08f) {
                return ResolutionResult(top.first, MatchLayer.BILINGUAL_OR_FUZZY_TEXT, top.second)
            }
            val posPicked = pickByPositionOnly(bilingualMatches.map { it.first }, expectedCenterX, expectedCenterY)
            if (posPicked != null) {
                return ResolutionResult(posPicked, MatchLayer.BILINGUAL_OR_FUZZY_TEXT, 0.87f)
            }
            return ResolutionResult(
                null,
                MatchLayer.BILINGUAL_OR_FUZZY_TEXT,
                0.45f,
                ambiguousCandidates = bilingualMatches.map { it.first }
            )
        }

        // Layer 5: Hierarchy & role neighborhood (only when expected position + role match tightly)
        if (expectedRole.isNotBlank() && expectedCenterX != null && expectedCenterY != null) {
            val roleNeighbors = eligible.filter { c ->
                c.role.equals(expectedRole, ignoreCase = true) &&
                    kotlin.math.abs(c.centerX - expectedCenterX) <= 48 &&
                    kotlin.math.abs(c.centerY - expectedCenterY) <= 48
            }
            if (roleNeighbors.size == 1) {
                return ResolutionResult(roleNeighbors[0], MatchLayer.HIERARCHY_POSITION, 0.80f)
            }
        }

        // Layer 6: Escalate to screenshot vision rather than guessing
        return ResolutionResult(null, MatchLayer.VISION_REQUIRED, 0f)
    }

    private fun pickDisambiguated(
        nodes: List<CandidateNode>,
        label: String,
        expectedX: Int?,
        expectedY: Int?
    ): CandidateNode? {
        val byLabel = nodes.filter {
            it.text.equals(label, ignoreCase = true) || it.contentDescription.equals(label, ignoreCase = true)
        }
        if (byLabel.size == 1) return byLabel[0]
        return pickByPositionOnly(byLabel.ifEmpty { nodes }, expectedX, expectedY)
    }

    private fun pickByPositionOnly(
        nodes: List<CandidateNode>,
        expectedX: Int?,
        expectedY: Int?
    ): CandidateNode? {
        if (expectedX == null || expectedY == null) return null
        val sorted = nodes.sortedBy {
            kotlin.math.abs(it.centerX - expectedX) + kotlin.math.abs(it.centerY - expectedY)
        }
        if (sorted.size < 2) return sorted.firstOrNull()
        val d0 = kotlin.math.abs(sorted[0].centerX - expectedX) + kotlin.math.abs(sorted[0].centerY - expectedY)
        val d1 = kotlin.math.abs(sorted[1].centerX - expectedX) + kotlin.math.abs(sorted[1].centerY - expectedY)
        return if (d1 - d0 >= 40) sorted[0] else null
    }

    private fun lookupBilingualEquivalents(raw: String): Set<String> {
        val key = raw.trim().lowercase()
        return BILINGUAL_UI_SYNONYMS[key] ?: emptySet()
    }

    private fun buildBilingualMap(): Map<String, Set<String>> {
        val groups = listOf(
            setOf("send", "send message", "send prompt", "পাঠান", "পাঠাও", "প্রেরণ", "সেন্ড"),
            setOf("search", "find", "অনুসন্ধান", "খুঁজুন", "খোঁজো", "সার্চ"),
            setOf("attach", "attachment", "attach file", "সংযুক্ত", "সংযুক্তি", "ফাইল যুক্ত করুন"),
            setOf("cancel", "বাতিল", "বাতিল করুন"),
            setOf("ok", "okay", "ঠিক আছে", "ওকে"),
            setOf("back", "navigate up", "পিছনে", "ফিরে যান"),
            setOf("next", "forward", "পরবর্তী", "সামনে"),
            setOf("save", "সংরক্ষণ", "সেভ", "সংরক্ষণ করুন"),
            setOf("download", "ডাউনলোড", "নামান"),
            setOf("share", "শেয়ার", "শেয়ার"),
            setOf("settings", "সেটিংস"),
            setOf("more options", "more", "আরও বিকল্প", "আরও")
        )
        val map = HashMap<String, Set<String>>()
        for (g in groups) {
            for (term in g) {
                map[term.lowercase()] = g
            }
        }
        return map
    }
}
