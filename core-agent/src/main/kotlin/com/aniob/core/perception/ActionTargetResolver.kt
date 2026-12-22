package com.aniob.core.perception

import com.aniob.core.domain.ActionBurst
import com.aniob.core.domain.AniobAction
import com.aniob.core.domain.AniobNode
import com.aniob.core.domain.AniobRect
import com.aniob.core.domain.AniobScreenState
import com.aniob.core.domain.SemanticTarget
import com.aniob.core.grounding.AniobGroundingResolver
import com.aniob.core.grounding.AniobTargetMatcher
import com.aniob.core.text.AniobTextFold
import kotlin.math.abs
import kotlin.math.hypot

/**
 * The ONE action-level target-resolution contract, shared by the ordinary executor path and the
 * action-burst path.
 *
 * `SemanticTarget.SomIndex(ActionBurst.UNNAMED_TARGET)` is the intentional placeholder an `input`
 * carries when the model typed without naming a field. It is not an element id; it means "the one
 * obvious editable field on this screen". Every resolver that grounded an action by walking the
 * screen therefore needs the same two rules the burst runner already had:
 *
 *  1. the sentinel resolves only for [AniobAction.InputText];
 *  2. it resolves only when the screen has exactly one editable, visible, enabled, non-password
 *     field — anything else fails closed (the caller asks, the model never guesses).
 *
 * [resolve] is the entry point; it also enforces the dual rule for named targets (an input may
 * only land in an editable node), which the burst planner applied as [BurstPlanScope.canReceive]
 * but the ordinary executor did not.
 *
 * For inputs, [resolveForInput] adds the field-specific path the generic resolver lacked: a
 * named target that lands on a label, a container, or a tappable search entry is routed to the
 * real editor that belongs to it (descendant, associated-label, or adjacent field), several
 * equally-named fields yield an explicit ambiguity the caller surfaces for clarification, and a
 * search entry that is not yet an editor yields [FieldResolution.TapToFocus] instead of a refusal
 * or a guess. The editability gate itself is unchanged: text still only ever lands in a field.
 */
object ActionTargetResolver {

    /**
     * The single editable field on [screen], or null when there is not exactly one usable field.
     * Password fields never count as the obvious field: an unnamed input may not type into one.
     */
    fun soleEditableField(screen: AniobScreenState): AniobNode? =
        screen.nodes.filter { it.isEditable && it.isVisibleToUser && it.isEnabled && !it.isPassword }.singleOrNull()

    /**
     * Diagnostic only — never for dispatch. When there is exactly one editable, visible, enabled
     * field on [screen] but it is protected, [soleEditableField] fails closed to null and the
     * unnamed input is refused. This surfaces that protected field so the caller can say
     * "refused: protected field" (and let the user clarify) instead of a bare miss.
     */
    fun blockedSoleEditableField(screen: AniobScreenState): AniobNode? =
        screen.nodes.filter { it.isEditable && it.isVisibleToUser && it.isEnabled }
            .singleOrNull()
            ?.takeIf { it.isPassword }

    /** True when [action]'s target is the unnamed-input sentinel. */
    fun isUnnamedInput(action: AniobAction): Boolean =
        action is AniobAction.InputText &&
            (action.semanticTarget() as? SemanticTarget.SomIndex)?.index == ActionBurst.UNNAMED_TARGET

    /**
     * Grounded target for [action] on [screen], or null when the target cannot be resolved without
     * inventing a node. A null result must surface to the caller as a miss — never as a coordinate.
     * Text entry goes through [resolveForInput] so containers, labels and search entries route to
     * their editor; every non-[FieldResolution.Resolved] outcome is null here, as before.
     */
    fun resolve(action: AniobAction, screen: AniobScreenState): AniobGroundingResolver.Resolved? {
        if (action is AniobAction.InputText) {
            val resolved = (resolveForInput(action, screen) as? FieldResolution.Resolved) ?: return null
            return AniobGroundingResolver.Resolved(
                node = resolved.node,
                x = resolved.node.centerX,
                y = resolved.node.centerY,
                source = resolved.node.source
            )
        }
        val target = action.semanticTarget() ?: return null
        // The sentinel means nothing to a tap or a long press.
        if (target is SemanticTarget.SomIndex && target.index == ActionBurst.UNNAMED_TARGET) return null
        return AniobGroundingResolver.resolve(target, screen)
    }

    /** How an input target reached its editor. */
    enum class Via { UNNAMED, EXPLICIT, DESCENDANT, ASSOCIATED, ADJACENT, MATCHER }

    /** Outcome of field-specific input resolution. Never carries coordinates. */
    sealed interface FieldResolution {
        /** The editor to type into. */
        data class Resolved(val node: AniobNode, val via: Via) : FieldResolution

        /**
         * Several fields match the request equally. [descriptions] names them for the user
         * ("Account email", "Billing email") so the existing clarification flow can ask which
         * one — the executor must never silently pick the first.
         */
        data class Ambiguous(val nodes: List<AniobNode>, val descriptions: List<String>) : FieldResolution

        /**
         * The named node is a tappable input entry (the fake search bar on a home screen): it is
         * not an editor yet, but tapping it is expected to open one. The platform layer taps it,
         * then types only into the newly focused editor it actually observes.
         */
        data class TapToFocus(val entry: AniobNode) : FieldResolution

        /** The named node exists but is not, and does not lead to, an editable field. */
        data class NotEditable(val node: AniobNode) : FieldResolution

        /** No field can be named without guessing. */
        data object Missing : FieldResolution
    }

    /**
     * Field-specific resolution for an [AniobAction.InputText]:
     *
     * 1. the unnamed sentinel keeps its single-obvious-field rule ([soleEditableField]);
     * 2. an explicitly grounded editable node wins as-is ([Via.EXPLICIT]) — except a protected
     *    field reached only by fuzzy text, which must first pass the matcher's exact-name gate;
     * 3. a grounded non-editable node routes to its editor: the single editable inside it, an
     *    exact associated-label match, or the unique field directly below/right of the label;
     * 4. with no explicit grounding, the request text is matched over the screen's fields by
     *    [AniobTargetMatcher.matchField] (label > hint > view-id, section breaks ties);
     * 5. a tappable search entry with no editor yet yields [FieldResolution.TapToFocus];
     * 6. anything else is [FieldResolution.NotEditable] or [FieldResolution.Missing] — never a
     *    neighbouring field: when the named editor has vanished, the old node is not replaced by
     *    a guess.
     */
    fun resolveForInput(action: AniobAction.InputText, screen: AniobScreenState): FieldResolution {
        if (isUnnamedInput(action)) {
            val field = soleEditableField(screen) ?: return FieldResolution.Missing
            return FieldResolution.Resolved(field, Via.UNNAMED)
        }
        val target = action.target
        // The sentinel means nothing here either (handled above for inputs).
        if (target is SemanticTarget.SomIndex && target.index == ActionBurst.UNNAMED_TARGET) {
            return FieldResolution.Missing
        }
        val query = inputQuery(target)
        val grounded = AniobGroundingResolver.resolve(target, screen)
        if (grounded != null) {
            val node = grounded.node
            if (node.isEditable && node.isVisibleToUser && node.isEnabled) {
                if (node.isPassword && (target is SemanticTarget.Text || target is SemanticTarget.ContentDesc)) {
                    // Fuzzy text landing on a protected field is not explicit identity: only an
                    // exact field name (the matcher's gate) may select it.
                    return query?.let { matchOverFields(it, screen) } ?: FieldResolution.Missing
                }
                return FieldResolution.Resolved(node, Via.EXPLICIT)
            }
            return fromNonEditable(node, query, screen)
        }
        // No explicit grounding. A vanished SoM id must not be re-pointed at a neighbour: the
        // caller re-observes and re-plans instead. Text-like targets get the field matcher.
        if (target is SemanticTarget.SomIndex) return FieldResolution.Missing
        return query?.let { matchOverFields(it, screen) } ?: FieldResolution.Missing
    }

    /** Runs the field matcher over every usable editor on [screen] for [query]. */
    private fun matchOverFields(query: String, screen: AniobScreenState): FieldResolution {
        val usable = screen.nodes.filter { it.isEditable && it.isVisibleToUser && it.isEnabled }
        return when (val result = AniobTargetMatcher.matchField(query, usable, screen.nodes)) {
            is AniobTargetMatcher.Result.Match -> FieldResolution.Resolved(result.node, Via.MATCHER)
            is AniobTargetMatcher.Result.Ambiguous -> ambiguous(result.nodes, screen)
            is AniobTargetMatcher.Result.None -> FieldResolution.Missing
        }
    }

    /** Routes a grounded non-editable [node] (label, container, search entry) to its editor. */
    private fun fromNonEditable(node: AniobNode, query: String?, screen: AniobScreenState): FieldResolution {
        val usable = screen.nodes.filter { it.isEditable && it.isVisibleToUser && it.isEnabled }
        // 1. Editors inside the named container. A query narrows several; no query with several
        //    inside is an ambiguity to surface, never a first-pick.
        val enclosed = usable.filter { usableDescendantOf(it, node.bounds) }
        if (enclosed.isNotEmpty()) {
            if (query != null) {
                when (val result = AniobTargetMatcher.matchField(query, enclosed, screen.nodes)) {
                    is AniobTargetMatcher.Result.Match -> return FieldResolution.Resolved(result.node, Via.DESCENDANT)
                    is AniobTargetMatcher.Result.Ambiguous -> return ambiguous(result.nodes, screen)
                    is AniobTargetMatcher.Result.None -> Unit
                }
            } else {
                val open = enclosed.filter { !it.isPassword }
                if (open.size == 1) return FieldResolution.Resolved(open.single(), Via.DESCENDANT)
                if (open.size > 1) return ambiguous(open, screen)
                if (enclosed.size == 1) return FieldResolution.NotEditable(node)
            }
        }
        // 2. The field whose associated label is exactly this node's text (the label-above-field
        //    form layout, whether stamped at capture or recovered geometrically).
        val labelName = node.text.ifBlank { node.contentDescription }
        if (labelName.isNotBlank()) {
            val associated = usable.filter {
                AniobTextFold.same(AniobTargetMatcher.effectiveAssociatedLabel(it, screen.nodes), labelName)
            }
            if (associated.size == 1) return FieldResolution.Resolved(associated.single(), Via.ASSOCIATED)
            if (associated.size > 1) return ambiguous(associated, screen)
        }
        // 3. The unique field directly below (or right of) the label — the same layout when the
        //    label node itself was grounded rather than the field.
        adjacentField(node, usable)?.let { return FieldResolution.Resolved(it, Via.ADJACENT) }
        // 4. A tappable input entry: tapping it is expected to reveal and focus the real editor.
        if (looksLikeInputEntry(node)) return FieldResolution.TapToFocus(node)
        return FieldResolution.NotEditable(node)
    }

    /** True when [field] sits (nearly) wholly inside [container] and is a distinct, smaller rect. */
    private fun usableDescendantOf(field: AniobNode, container: AniobRect): Boolean {
        if (field.bounds.isEmpty || container.isEmpty) return false
        if (field.bounds == container) return false
        return container.encloses(field.bounds, tolerance = DESCENDANT_TOLERANCE_PX)
    }

    /**
     * The one usable field directly below [label], else directly right of it. "Unique" means a
     * strictly nearest gap: two fields at the same distance stay unresolved rather than guessed.
     */
    private fun adjacentField(label: AniobNode, usable: List<AniobNode>): AniobNode? {
        val below = usable
            .filter { !it.isPassword }
            .mapNotNull { field ->
                val gap = field.bounds.top - label.bounds.bottom
                val limit = maxOf(label.height * 2, field.height * 2, 48)
                if (gap in -4..limit &&
                    label.bounds.horizontalOverlap(field.bounds) >= minOf(label.width, field.width) * 3 / 10
                ) gap to field else null
            }
            .sortedBy { it.first }
        below.firstOrNull()?.let { (gap, field) ->
            val runnerUp = below.getOrNull(1)
            if (runnerUp == null || runnerUp.first > gap + ADJACENT_TIE_PX) return field
            return null
        }
        val right = usable
            .filter { !it.isPassword }
            .mapNotNull { field ->
                val gap = field.bounds.left - label.bounds.right
                val limit = maxOf(label.width, field.width, 48)
                if (gap in -4..limit &&
                    label.bounds.verticalOverlap(field.bounds) >= minOf(label.height, field.height) * 3 / 10
                ) gap to field else null
            }
            .sortedBy { it.first }
        val (gap, field) = right.firstOrNull() ?: return null
        val runnerUp = right.getOrNull(1)
        return if (runnerUp == null || runnerUp.first > gap + ADJACENT_TIE_PX) field else null
    }

    /**
     * True when [node] looks like a tappable input entry rather than a control to act on: clickable,
     * enabled and visible, not a button class, not checkable/scrollable, and carrying an input
     * signal — a hint, a search-like view id, or a label naming a search. This gates the
     * tap-to-focus path: an ordinary button ("Save") never qualifies, so text is never committed
     * by tapping arbitrary labels.
     */
    fun looksLikeInputEntry(node: AniobNode): Boolean {
        if (!node.isClickable || !node.isEnabled || !node.isVisibleToUser) return false
        if (node.isCheckable || node.isScrollable || node.isPassword) return false
        if (node.className.endsWith("Button")) return false
        if (node.hintText.isNotBlank()) return true
        val viewIdTail = node.viewId.substringAfterLast('/').lowercase()
        if (SEARCH_VIEW_ID_HINTS.any { it in viewIdTail }) return true
        val label = node.text.ifBlank { node.contentDescription }
        if (label.isBlank()) return false
        return AniobTextFold.tokens(label).any { it in SEARCH_LABEL_WORDS }
    }

    /**
     * True when [candidate] is plausibly the same editor as [original] after a transition
     * (focus raise, keyboard opening, list recycling): same class and view id, nearly the same
     * size, centre moved by at most [MOVE_TOLERANCE] of the screen's short side. A neighbouring
     * field fails this by construction — different view id or a centre far enough away — so a
     * replaced editor is never quietly swapped for its neighbour.
     */
    fun sameField(original: AniobNode, candidate: AniobNode, screenShortSidePx: Int): Boolean {
        if (original.className != candidate.className) return false
        if (original.viewId != candidate.viewId) return false
        if (candidate.bounds.isEmpty) return false
        val shortSide = screenShortSidePx.coerceAtLeast(1)
        val sizeTol = (shortSide * SIZE_TOLERANCE).toInt().coerceAtLeast(2)
        if (abs(original.width - candidate.width) > sizeTol) return false
        if (abs(original.height - candidate.height) > sizeTol) return false
        val moveTol = shortSide * MOVE_TOLERANCE
        val dx = (candidate.centerX - original.centerX).toDouble()
        val dy = (candidate.centerY - original.centerY).toDouble()
        return hypot(dx, dy) <= moveTol
    }

    /**
     * A short, honest name for a field, for clarification prompts and logs: section-qualified
     * associated label first ("Billing email"), then hint, then label text, then the view-id
     * tail. A protected field is described only by its label-side names, never by anything
     * typed into it (its text/hint contents stay out of prompts and logs).
     */
    fun describeField(node: AniobNode): String {
        val section = node.sectionLabel.trim()
        val associated = node.associatedLabel.trim()
        val named = when {
            section.isNotBlank() && associated.isNotBlank() &&
                !associated.contains(section, ignoreCase = true) -> "$section $associated"
            associated.isNotBlank() -> associated
            section.isNotBlank() -> section
            !node.isPassword && node.hintText.isNotBlank() -> node.hintText.trim()
            node.text.isNotBlank() -> node.text.trim()
            node.contentDescription.isNotBlank() -> node.contentDescription.trim()
            else -> node.viewId.substringAfterLast('/').replace('_', ' ').trim()
        }
        return named.ifBlank { "unnamed field" }.take(MAX_FIELD_DESCRIPTION_CHARS)
    }

    private fun ambiguous(nodes: List<AniobNode>, screen: AniobScreenState): FieldResolution.Ambiguous {
        // Descriptions prefer the matcher-recovered association/section over stamped blanks.
        val descriptions = nodes.map { node ->
            val dressed = node.copy(
                associatedLabel = node.associatedLabel.ifBlank {
                    AniobTargetMatcher.effectiveAssociatedLabel(node, screen.nodes)
                },
                sectionLabel = node.sectionLabel.ifBlank {
                    AniobTargetMatcher.effectiveSectionLabel(node, screen.nodes)
                }
            )
            describeField(dressed)
        }
        return FieldResolution.Ambiguous(nodes, descriptions)
    }

    /** The request text an input target carries, when it carries one at all. */
    private fun inputQuery(target: SemanticTarget): String? = when (target) {
        is SemanticTarget.Text -> target.text
        is SemanticTarget.ContentDesc -> target.desc
        is SemanticTarget.ResourceId -> target.label ?: target.desc
        else -> null
    }

    /** Slack allowed when deciding a field sits inside its container. */
    private const val DESCENDANT_TOLERANCE_PX = 4

    /** Gap margin below which two adjacent fields are a tie, not a winner. */
    private const val ADJACENT_TIE_PX = 8

    /** Same-field size tolerance, as a fraction of the screen's short side. */
    private const val SIZE_TOLERANCE = 0.03

    /** Same-field centre-move tolerance, as a fraction of the screen's short side. */
    private const val MOVE_TOLERANCE = 0.15

    private const val MAX_FIELD_DESCRIPTION_CHARS = 60

    private val SEARCH_VIEW_ID_HINTS = listOf("search", "query", "lookup")

    private val SEARCH_LABEL_WORDS = setOf("search", "find", "lookup", "query", "ask")
}

/**
 * The commit gate for one text dispatch: exactly one write may be attempted, and once a write's
 * delivery is uncertain (the platform reported failure, but the text may still have landed) no
 * further write may follow — the caller reports honestly and lets the next observation judge.
 * A retry is only ever legitimate from [State.NOT_STARTED], i.e. definitely-not-sent.
 */
class TextCommitGuard {
    enum class State { NOT_STARTED, IN_FLIGHT, DONE, UNCERTAIN }

    var state: State = State.NOT_STARTED
        private set

    val canAttempt: Boolean get() = state == State.NOT_STARTED

    /** Claims the single write slot; false when a write was already attempted or is unresolved. */
    fun tryBegin(): Boolean {
        if (state != State.NOT_STARTED) return false
        state = State.IN_FLIGHT
        return true
    }

    /** The platform accepted the write. */
    fun markDone() {
        if (state == State.IN_FLIGHT) state = State.DONE
    }

    /** The write may or may not have landed; repeating it could double-type or overwrite. */
    fun markUncertain() {
        state = State.UNCERTAIN
    }
}

/**
 * Pure focus verdict for one text dispatch, shared by the platform layer's polling loop:
 * commit only on [Verdict.COMMIT] (the intended field itself holds input focus); keep waiting
 * on [Verdict.WAIT] (bounded by the caller); abort without writing on
 * [Verdict.ABORT_WRONG_FIELD] (a different field holds focus) or [Verdict.ABORT_LOST] (the
 * intended field is gone). Keyboard visibility is never a verdict input.
 */
object FieldFocusPolicy {
    enum class Verdict { COMMIT, WAIT, ABORT_WRONG_FIELD, ABORT_LOST }

    fun decide(original: AniobNode, focusedNow: AniobNode?, screenShortSidePx: Int): Verdict = when {
        focusedNow == null -> Verdict.WAIT
        ActionTargetResolver.sameField(original, focusedNow, screenShortSidePx) -> Verdict.COMMIT
        else -> Verdict.ABORT_WRONG_FIELD
    }
}
