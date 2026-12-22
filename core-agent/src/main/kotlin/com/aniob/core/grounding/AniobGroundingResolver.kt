package com.aniob.core.grounding

import com.aniob.core.domain.AniobNode
import com.aniob.core.domain.AniobScreenState
import com.aniob.core.domain.GroundingSource
import com.aniob.core.domain.SemanticTarget
import com.aniob.core.domain.matches

/**
 * Turns a [SemanticTarget] into concrete pixels against a **live** screen capture using the fused element index.
 * Records the resolving perception source (accessibility node, OCR, or visual model).
 */
object AniobGroundingResolver {

    /** A successfully grounded element plus the exact pixels and resolving source. */
    data class Resolved(
        val node: AniobNode,
        val x: Int,
        val y: Int,
        val source: GroundingSource = node.source
    )

    /**
     * Fused resolution priority:
     * 1. SoM index -> node with that id in the fused index
     * 2. resource id -> exact view-id match
     * 3. text / content description -> exact match over fused index, then fuzzy text match
     */
    fun resolve(target: SemanticTarget, liveScreen: AniobScreenState): Resolved? = when (target) {
        is SemanticTarget.SomIndex -> {
            val node = liveScreen.findNodeById(target.index)
            if (node == null || !node.isVisibleToUser || !node.isEnabled) null
            else node.toResolved()
        }

        is SemanticTarget.ResourceId -> resolveResourceId(target, liveScreen)

        is SemanticTarget.Text -> resolveText(target, liveScreen)

        is SemanticTarget.ContentDesc -> resolveContentDesc(target, liveScreen)

        is SemanticTarget.NormalizedCoordinate -> resolveNormalizedCoordinate(target, liveScreen)

        is SemanticTarget.BoundingBox -> resolveBoundingBox(target, liveScreen)
    }

    /**
     * Resource-id target: exact view-id match first (unchanged semantics, including the
     * single-clickable tie-break), then — only when the id is stale — the semantic fallback the
     * target carries. A fallback that does not land on exactly one control resolves to nothing.
     */
    private fun resolveResourceId(target: SemanticTarget.ResourceId, liveScreen: AniobScreenState): Resolved? {
        val exact = liveScreen.fusedIndex.elements.filter {
            it.isVisibleToUser && it.isEnabled && it.viewId.equals(target.id, ignoreCase = false)
        }
        if (exact.size == 1) return exact.first().toResolved()
        if (exact.size > 1) {
            val clickables = exact.filter { it.isClickable }
            if (clickables.size == 1) return clickables.first().toResolved()
            return null
        }
        return resolveResourceIdFallback(target, liveScreen)
    }

    /**
     * Fallback for a stale resource id: fold-match the visible text ([SemanticTarget.ResourceId.label])
     * or the accessibility label ([SemanticTarget.ResourceId.desc]) over the live tree. An
     * [SemanticTarget.ResourceId.expectedClass] that contradicts every candidate refuses the match —
     * a described control of the wrong type is a miss, never a neighbouring widget.
     */
    private fun resolveResourceIdFallback(target: SemanticTarget.ResourceId, screen: AniobScreenState): Resolved? {
        if (target.label.isNullOrBlank() && target.desc.isNullOrBlank()) return null
        val eligible = screen.fusedIndex.elements.filter { it.isVisibleToUser && it.isEnabled }
        val labelHits = target.label?.takeIf { it.isNotBlank() }?.let { label ->
            eligible.filter {
                com.aniob.core.text.AniobTextFold.same(it.text, label) ||
                    com.aniob.core.text.AniobTextFold.containsPhrase(it.text, label)
            }
        } ?: emptyList()
        val descHits = target.desc?.takeIf { it.isNotBlank() }?.let { desc ->
            eligible.filter {
                com.aniob.core.text.AniobTextFold.same(it.contentDescription, desc) ||
                    com.aniob.core.text.AniobTextFold.containsPhrase(it.contentDescription, desc)
            }
        } ?: emptyList()
        var candidates = (labelHits + descHits).distinctBy { it.id }
        target.expectedClass?.takeIf { it.isNotBlank() }?.let { cls ->
            val classHits = candidates.filter { it.className.contains(cls, ignoreCase = true) }
            if (classHits.isNotEmpty()) candidates = classHits
            else return null
        }
        if (candidates.size == 1) return candidates.first().toResolved()
        val clickable = candidates.filter { it.isClickable }
        return if (clickable.size == 1) clickable.first().toResolved() else null
    }

    // A coordinate is not evidence of an element. Require an actual visible node rather
    // than inventing one; unsupported canvas targets fail closed until grounded by perception.
    private fun resolveNormalizedCoordinate(target: SemanticTarget.NormalizedCoordinate, screen: AniobScreenState): Resolved? {
        val candidates = screen.nodes.filter { it.isVisibleToUser && it.isEnabled && target.matches(it) }
        val node = candidates.minByOrNull { it.bounds.area } ?: return null
        return Resolved(node, target.normX, target.normY, GroundingSource.VISUAL_MODEL)
    }

    private fun resolveBoundingBox(target: SemanticTarget.BoundingBox, screen: AniobScreenState): Resolved? {
        if (target.left >= target.right || target.top >= target.bottom) return null
        val candidates = screen.nodes.filter { it.isVisibleToUser && it.isEnabled && target.matches(it) }
        val node = candidates.minByOrNull { it.bounds.area } ?: return null
        return Resolved(node, (target.left + target.right) / 2, (target.top + target.bottom) / 2, GroundingSource.VISUAL_MODEL)
    }

    private fun resolveText(target: SemanticTarget.Text, screen: AniobScreenState): Resolved? {
        val eligible = screen.fusedIndex.elements.filter { it.isVisibleToUser && it.isEnabled }
        val exactHits = eligible.filter { com.aniob.core.text.AniobTextFold.same(it.text, target.text) }
        if (exactHits.size == 1) return exactHits.first().toResolved()
        if (exactHits.size > 1) {
            val clickables = exactHits.filter { it.isClickable }
            if (clickables.size == 1) return clickables.first().toResolved()
            return null
        }
        if (target.exact) return null

        val fuzzyHits = screen.fusedIndex.fuzzyTextSearch(target.text, minSimilarity = 0.70)
            .filter { it.first.isVisibleToUser && it.first.isEnabled }
        if (fuzzyHits.isNotEmpty()) {
            val topScore = fuzzyHits.first().second
            val topTied = fuzzyHits.filter { kotlin.math.abs(it.second - topScore) <= 1e-4 }.map { it.first }
            val clickableTied = topTied.filter { it.isClickable || it.isEditable }
            if (clickableTied.size == 1) return clickableTied.first().toResolved()
            return if (topTied.size == 1) topTied.first().toResolved() else null
        }
        return null
    }

    private fun resolveContentDesc(target: SemanticTarget.ContentDesc, screen: AniobScreenState): Resolved? {
        val eligible = screen.fusedIndex.elements.filter { it.isVisibleToUser && it.isEnabled }
        val exactHits = eligible.filter { com.aniob.core.text.AniobTextFold.same(it.contentDescription, target.desc) }
        if (exactHits.size == 1) return exactHits.first().toResolved()
        if (exactHits.size > 1) {
            val clickables = exactHits.filter { it.isClickable }
            if (clickables.size == 1) return clickables.first().toResolved()
            return null
        }
        if (target.exact) return null

        val partialHits = eligible.filter { com.aniob.core.text.AniobTextFold.containsPhrase(it.contentDescription, target.desc) }
        if (partialHits.size == 1) return partialHits.first().toResolved()
        if (partialHits.size > 1) {
            val clickables = partialHits.filter { it.isClickable }
            if (clickables.size == 1) return clickables.first().toResolved()
            return null
        }

        val fuzzyHits = screen.fusedIndex.fuzzyTextSearch(target.desc, minSimilarity = 0.72)
            .filter { it.first.isVisibleToUser && it.first.isEnabled && it.first.contentDescription.isNotBlank() }
        if (fuzzyHits.size == 1) {
            return fuzzyHits.first().first.toResolved()
        }
        return null
    }

    private fun AniobNode.toResolved(): Resolved = Resolved(node = this, x = centerX, y = centerY, source = source)

    // ------------------------------------------------------------- tap fallback ----

    /**
     * Words that mark a control whose activation must never be repeated through a second
     * channel: sending, paying, deleting, submitting and their kin. A fallback gesture after
     * a node action that may already have fired would duplicate the outward effect.
     */
    private val OUTWARD_WORDS = setOf(
        "send", "submit", "pay", "payment", "checkout", "delete", "remove", "confirm",
        "post", "publish", "reply", "buy", "purchase", "transfer", "withdraw", "order",
        "sendmessage", "placeorder", "paynow", "buynow", "sendnow"
    )

    /**
     * Toggle/state words: a second tap does not repeat the first, it undoes it (follow,
     * like, subscribe, mute) or re-fires a call. Same no-second-channel rule as outward words.
     */
    private val STATEFUL_WORDS = setOf(
        "follow", "following", "unfollow", "like", "liked", "favorite", "favourite",
        "subscribe", "subscribed", "mute", "muted", "bookmark", "saved"
    )

    /** Whole-label confirm words: short labels that mean "commit this". */
    private val CONFIRM_LABELS = setOf(
        "ok", "okay", "confirm", "confirmed", "done", "yes", "allow", "agree", "proceed", "continue"
    )

    private const val MAX_BUTTON_LABEL_TOKEN_LEN = 24

    /**
     * True when [label] or [resourceId] names a control that must never receive a second,
     * fallback tap: an outward action (send/pay/delete/submit…), a short confirm label, a
     * toggle that a repeat tap would undo, or a resource id whose tail contains such a word
     * (`…/btn_send_message`, `…/payNow`). Precision over recall: when in doubt, true.
     */
    fun mayBeOutward(label: String?, resourceId: String?): Boolean {
        val trimmed = label?.trim().orEmpty()
        if (trimmed.isNotEmpty()) {
            val compact = com.aniob.core.text.AniobTextFold.compact(trimmed)
            if (compact in CONFIRM_LABELS) return true
            val words = com.aniob.core.text.AniobTextFold.tokens(trimmed)
            if (words.any { it in OUTWARD_WORDS }) return true
            // Stateful words only convict short labels: a paragraph mentioning "like" is prose.
            if (trimmed.length <= MAX_BUTTON_LABEL_TOKEN_LEN && words.any { it in STATEFUL_WORDS }) return true
        }
        if (!resourceId.isNullOrBlank()) {
            val tail = resourceId.substringAfterLast('/')
            val words = tail.split(Regex("(?<=[a-z0-9])(?=[A-Z])|[^A-Za-z0-9]+"))
                .map { it.lowercase() }
                .filter { it.isNotEmpty() }
            if (words.any { it in OUTWARD_WORDS || it in STATEFUL_WORDS }) return true
        }
        return false
    }

    /**
     * Coordinate-fallback re-grounding: the smallest actionable node on the CURRENT screen that
     * contains ([x], [y]) and is safe to tap as a fallback — visible, enabled, not a scrollable
     * container, not covering a large share of the screen, not under the keyboard, and not an
     * outward/stateful control (see [mayBeOutward]). Ties break toward the centre nearest the
     * point. When [intended] is given (the originally grounded target), the pick must still be
     * that control, inside it, or containing it — never a coincidental neighbour that merely
     * happens to sit under the point after a transition. Returns null when nothing qualifies:
     * the caller reports failure rather than gesturing blind.
     */
    fun pickTapFallback(
        x: Int,
        y: Int,
        screenWidth: Int,
        screenHeight: Int,
        nodes: List<AniobNode>,
        intended: AniobNode? = null,
        imeRect: com.aniob.core.domain.AniobRect? = null
    ): AniobNode? {
        if (screenWidth <= 0 || screenHeight <= 0) return null
        if (imeRect != null && imeRect.contains(x, y)) return null
        val maxArea = (screenWidth.toLong() * screenHeight * 0.35).toLong()
        val maxHeight = (screenHeight * 0.50).toInt()
        val candidates = nodes.filter { node ->
            node.isVisibleToUser && node.isEnabled && !node.isScrollable &&
                (node.isClickable || node.isEditable || node.isCheckable) &&
                node.width > 0 && node.height in 1..maxHeight &&
                node.bounds.area.toLong() in 1..maxArea &&
                node.bounds.contains(x, y) &&
                (imeRect == null || !imeRect.contains(node.centerX, node.centerY)) &&
                !mayBeOutward(
                    node.associatedLabel.ifBlank { node.text.ifBlank { node.contentDescription } },
                    node.viewId
                )
        }
        val picked = candidates.minWithOrNull(
            compareBy<AniobNode> { it.bounds.area }
                .thenBy { kotlin.math.hypot((it.centerX - x).toDouble(), (it.centerY - y).toDouble()) }
        ) ?: return null
        if (intended != null && !isSameControlArea(picked, intended)) return null
        return picked
    }

    /** True when [picked] is [intended], inside it, or the clickable ancestor containing it. */
    private fun isSameControlArea(picked: AniobNode, intended: AniobNode): Boolean {
        // Identity by view id is only evidence when the id is actually present: two blank-id
        // buttons of the same class that merely overlap are different controls.
        if (intended.viewId.isNotBlank() && picked.className == intended.className &&
            picked.viewId == intended.viewId && !picked.bounds.intersect(intended.bounds).isEmpty
        ) return true
        return picked.bounds.encloses(intended.bounds) || intended.bounds.encloses(picked.bounds)
    }

    fun resolveContainer(target: SemanticTarget?, liveScreen: AniobScreenState): AniobNode? {
        val scrollables = liveScreen.nodes.filter { it.isScrollable }
        if (scrollables.isEmpty()) return null
        val anchor = target?.let { resolve(it, liveScreen) }?.node ?: return scrollables.maxByOrNull { it.bounds.area }
        return scrollables.firstOrNull { contains(it, anchor) } ?: scrollables.maxByOrNull { it.bounds.area }
    }

    private fun contains(container: AniobNode, child: AniobNode): Boolean =
        container.bounds.left <= child.bounds.left && container.bounds.top <= child.bounds.top &&
            container.bounds.right >= child.bounds.right && container.bounds.bottom >= child.bounds.bottom
}
