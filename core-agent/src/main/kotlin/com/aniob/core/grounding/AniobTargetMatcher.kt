package com.aniob.core.grounding

import com.aniob.core.domain.AniobNode
import com.aniob.core.text.AniobTextFold

/**
 * Deterministic "which on-screen element did the user mean?" — tiers from strictest to loosest.
 * Precision over recall: when nothing matches, or several equally-good elements tie, it says so
 * instead of picking one. The LLM matcher ([AniobTargetMatchPrompt]) is only consulted on those two outcomes.
 */
object AniobTargetMatcher {

    enum class Tier { EXACT, PHRASE, LEET, TYPO, SYNONYM }

    sealed interface Result {
        data class Match(val node: AniobNode, val tier: Tier) : Result
        data class Ambiguous(val nodes: List<AniobNode>) : Result
        data object None : Result
    }

    /** Standard mobile-UX synonym groups, compacted/folded. Extend here, nowhere else. */
    private val SYNONYMS: List<Set<String>> = listOf(
        setOf("buy", "checkout", "purchase", "order", "placeorder", "paynow"),
        setOf("search", "find", "searchquery", "magnifier", "lookup"),
        setOf("settings", "preferences", "options", "configure", "gear"),
        setOf("download", "get", "install", "savetodevice"),
        setOf("send", "submit", "post", "reply"),
        setOf("back", "navigateup", "up", "previous"),
        setOf("close", "dismiss", "cancel", "done", "x"),
        setOf("menu", "more", "overflow", "morevertical", "hamburger"),
        setOf("share", "sendto"),
        setOf("delete", "remove", "trash", "bin"),
        setOf("signin", "login", "logon"),
        setOf("signup", "register", "createaccount", "join")
    )

    fun match(query: String, actionCategory: String, candidates: List<AniobNode>): Result {
        val q = AniobTextFold.compact(query)
        if (q.isEmpty()) return Result.None
        val eligible = candidates.filter { it.isVisibleToUser && it.isEnabled }
        val scored = eligible.mapNotNull { node -> bestTier(q, query, node)?.let { node to it } }
        if (scored.isEmpty()) return Result.None
        val best = scored.minOf { it.second.ordinal }
        var tied = scored.filter { it.second.ordinal == best }.map { it.first }
        val tier = Tier.values()[best]
        // Contextual pruning: a label that is not itself clickable only wins when nothing clickable ties with it.
        val preferred: (AniobNode) -> Boolean =
            if (AniobTextFold.compact(actionCategory) == "forminput") { n -> n.isEditable } else { n -> n.isClickable || n.isEditable }
        tied.filter(preferred).takeIf { it.isNotEmpty() }?.let { tied = it }
        // A text view and its clickable container often carry the same label at the same place: that is one target.
        tied = tied.distinctBy { it.bounds }
        return if (tied.size == 1) Result.Match(tied.first(), tier) else Result.Ambiguous(tied)
    }

    // ------------------------------------------------------------------ form fields ----

    /**
     * Source ranks for field matching, strongest first: the field's associated label (and its
     * section-qualified form) is its explicit name; its own text/description/title next; the
     * placeholder hint after that; the view-id tail (often literally `et_email`) last.
     */
    private const val RANK_ASSOCIATED = 0
    private const val RANK_OWN_LABEL = 1
    private const val RANK_HINT = 2
    private const val RANK_VIEW_ID = 3

    /**
     * Deterministic "which editable field did the user mean?" for form filling.
     *
     * Priority: explicit identity is handled by the caller before this runs; here an exact
     * associated label beats an exact hint, which beats a view-id token, and any tier on a
     * stronger source beats the same tier on a weaker one. Section context breaks the remaining
     * ties only when the query actually names a section ("Billing email" among two "Email"
     * fields); a query that names neither section stays [Result.Ambiguous] — the caller asks
     * instead of guessing the first field. A password field scores only on an exact
     * label/associated-label match: loose tiers never select a protected field.
     *
     * [allNodes] is the full screen list, used only to recover a label/section association when
     * the observation did not stamp one onto the field (legacy captures, vision nodes).
     */
    fun matchField(query: String, candidates: List<AniobNode>, allNodes: List<AniobNode> = candidates): Result {
        val q = AniobTextFold.compact(query)
        if (q.isEmpty()) return Result.None
        val eligible = candidates.filter { it.isVisibleToUser && it.isEnabled && it.isEditable }
        val scored = eligible.mapNotNull { node -> fieldScore(q, query, node, allNodes)?.let { node to it } }
        if (scored.isEmpty()) return Result.None
        val bestTierOrdinal = scored.minOf { it.second.first.ordinal }
        val tierBest = scored.filter { it.second.first.ordinal == bestTierOrdinal }
        val bestRank = tierBest.minOf { it.second.second }
        var tied = tierBest.filter { it.second.second == bestRank }.map { it.first }
        val tier = Tier.values()[bestTierOrdinal]
        // Section tie-break: only when the query names one tied candidate's section and not the
        // others'. Naming neither is a genuine tie and stays ambiguous.
        if (tied.size > 1) {
            val sectioned = tied.map { it to effectiveSectionLabel(it, allNodes) }
            val named = sectioned.filter { (_, section) ->
                section.isNotBlank() && AniobTextFold.compact(section).let { it.isNotEmpty() && q.contains(it) }
            }
            if (named.isNotEmpty() && named.size < tied.size) {
                tied = named.map { it.first }
            }
        }
        // A text view and its field often share bounds in legacy captures: one target, not two.
        tied = tied.distinctBy { it.bounds }
        return if (tied.size == 1) Result.Match(tied.first(), tier) else Result.Ambiguous(tied)
    }

    /** Best (tier, source rank) for one field, or null when no source matches the query. */
    private fun fieldScore(q: String, rawQuery: String, node: AniobNode, allNodes: List<AniobNode>): Pair<Tier, Int>? {
        val associated = effectiveAssociatedLabel(node, allNodes)
        val section = effectiveSectionLabel(node, allNodes)
        val sources = ArrayList<Pair<Int, String>>(6)
        if (associated.isNotBlank()) sources.add(RANK_ASSOCIATED to associated)
        if (associated.isNotBlank() && section.isNotBlank()) {
            sources.add(RANK_ASSOCIATED to "$section $associated")
        }
        if (node.text.isNotBlank()) sources.add(RANK_OWN_LABEL to node.text)
        if (node.contentDescription.isNotBlank()) sources.add(RANK_OWN_LABEL to node.contentDescription)
        if (node.tooltip.isNotBlank()) sources.add(RANK_OWN_LABEL to node.tooltip)
        if (node.paneTitle.isNotBlank()) sources.add(RANK_OWN_LABEL to node.paneTitle)
        if (node.hintText.isNotBlank()) sources.add(RANK_HINT to node.hintText)
        val viewIdTail = node.viewId.substringAfterLast('/').replace('_', ' ').replace('-', ' ')
        if (viewIdTail.isNotBlank()) sources.add(RANK_VIEW_ID to viewIdTail)

        var best: Pair<Tier, Int>? = null
        for ((rank, value) in sources) {
            val compactValue = AniobTextFold.compact(value)
            if (compactValue.isEmpty()) continue
            val tier = tierFor(q, rawQuery, value, compactValue) ?: continue
            // A protected field is selectable only by its exact name, never by hint, typo or
            // similarity: "password"-ish queries must not wander into it.
            if (node.isPassword && !(tier == Tier.EXACT && rank <= RANK_OWN_LABEL)) continue
            val candidate = tier to rank
            if (best == null || candidate.first.ordinal < best!!.first.ordinal ||
                (candidate.first.ordinal == best!!.first.ordinal && candidate.second < best!!.second)
            ) {
                best = candidate
            }
        }
        return best
    }

    /**
     * The label that names [node]: its stamped association when present, else the nearest
     * label-like node directly above or left of it on the same screen. Geometry only — the
     * association is a proximity claim, used for matching, never for dispatch identity.
     */
    internal fun effectiveAssociatedLabel(node: AniobNode, allNodes: List<AniobNode>): String {
        if (node.associatedLabel.isNotBlank()) return node.associatedLabel
        var bestAbove: Pair<Int, String>? = null
        var bestLeft: Pair<Int, String>? = null
        for (candidate in allNodes) {
            if (candidate === node || candidate.isEditable || candidate.isScrollable) continue
            val label = candidate.text.ifBlank { candidate.contentDescription }
            if (label.isBlank() || candidate.bounds.isEmpty) continue
            val gapAbove = node.bounds.top - candidate.bounds.bottom
            if (gapAbove in -4..maxOf(node.height * 2, 48) &&
                candidate.bounds.horizontalOverlap(node.bounds) >=
                minOf(candidate.width, node.width) * 3 / 10
            ) {
                if (bestAbove == null || gapAbove < bestAbove!!.first) bestAbove = gapAbove to label
            }
            val gapLeft = node.bounds.left - candidate.bounds.right
            if (gapLeft in -4..maxOf(node.width, 48) &&
                candidate.bounds.verticalOverlap(node.bounds) >=
                minOf(candidate.height, node.height) * 3 / 10
            ) {
                if (bestLeft == null || gapLeft < bestLeft!!.first) bestLeft = gapLeft to label
            }
        }
        return bestAbove?.second ?: bestLeft?.second ?: ""
    }

    /**
     * The section heading governing [node]: its stamped section when present, else the nearest
     * heading above it on the same screen (bounded so a stray title far away is not a section).
     */
    internal fun effectiveSectionLabel(node: AniobNode, allNodes: List<AniobNode>): String {
        if (node.sectionLabel.isNotBlank()) return node.sectionLabel
        var best: Pair<Int, String>? = null
        for (candidate in allNodes) {
            if (!candidate.isHeading) continue
            val label = candidate.text.ifBlank { candidate.contentDescription }
            if (label.isBlank()) continue
            val gap = node.bounds.top - candidate.bounds.bottom
            if (gap < -4 || gap > MAX_SECTION_GAP_PX) continue
            val overlaps = candidate.bounds.horizontalOverlap(node.bounds) >=
                minOf(candidate.width, node.width) / 5
            val aligned = kotlin.math.abs(candidate.bounds.left - node.bounds.left) <= MAX_SECTION_ALIGN_PX
            if (!overlaps && !aligned) continue
            if (best == null || gap < best!!.first) best = gap to label
        }
        return best?.second ?: ""
    }

    /** How far above a field its section heading may sit in the geometry fallback. */
    private const val MAX_SECTION_GAP_PX = 1600

    /** Left-edge alignment tolerance for the section-heading geometry fallback. */
    private const val MAX_SECTION_ALIGN_PX = 120

    private fun bestTier(q: String, rawQuery: String, node: AniobNode): Tier? {
        val labels = listOf(node.text, node.contentDescription, node.tooltip, node.paneTitle).filter { it.isNotBlank() }
        var best: Tier? = null
        for (label in labels) {
            val l = AniobTextFold.compact(label)
            if (l.isEmpty()) continue
            val t = tierFor(q, rawQuery, label, l) ?: continue
            if (best == null || t.ordinal < best.ordinal) best = t
        }
        return best
    }

    private fun tierFor(q: String, rawQuery: String, rawLabel: String, l: String): Tier? {
        if (l == q) return Tier.EXACT
        // Very short queries ("on", "ok", "x") only ever match exactly: substring/typo matching them is guessing.
        if (q.length < 3) return null
        if (AniobTextFold.containsPhrase(rawLabel, rawQuery)) return Tier.PHRASE
        if (AniobTextFold.leetVariants(q).any { it == l } || AniobTextFold.leetVariants(l).any { it == q }) return Tier.LEET
        val budget = AniobTextFold.typoBudget(maxOf(q.length, l.length)).coerceAtMost(AniobTextFold.typoBudget(minOf(q.length, l.length) + 1))
        if (budget > 0 && AniobTextFold.editDistance(q, l, budget) <= budget) return Tier.TYPO
        // single-word query vs one word of a longer label ("dwnload" vs "Download now")
        if (AniobTextFold.tokens(rawQuery).size == 1) {
            val qb = AniobTextFold.typoBudget(q.length)
            if (qb > 0 && AniobTextFold.tokens(rawLabel).any { AniobTextFold.editDistance(q, it, qb) <= qb }) return Tier.TYPO
        }
        val group = SYNONYMS.firstOrNull { q in it }
        if (group != null && (l in group || AniobTextFold.tokens(rawLabel).any { it in group })) return Tier.SYNONYM
        return null
    }
}
