package com.aniob.core.verifier

import com.aniob.core.domain.AniobAction
import com.aniob.core.domain.AniobNode
import com.aniob.core.domain.AniobRect
import com.aniob.core.domain.AniobScreenState
import com.aniob.core.domain.SemanticTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tap verification honesty: a gesture that changed nothing (no focus, no state change, no
 * matching interaction event, no screen transition) must not verify. The positive controls pin
 * the signals that DO count, so the no-op case fails closed rather than by accident.
 */
class TapEvidenceTest {

    private fun button(text: String = "Save", focused: Boolean = false, checked: Boolean = false) = AniobNode(
        id = 1,
        className = "android.widget.Button",
        text = text,
        viewId = "pkg:id/save",
        isClickable = true,
        isChecked = checked,
        isFocused = focused,
        bounds = AniobRect(100, 100, 300, 180)
    )

    private fun screen(node: AniobNode, hash: String = "h1") = AniobScreenState(
        packageName = "com.example",
        nodes = listOf(node),
        screenHash = hash,
        timestamp = 1L
    )

    @Test
    fun `unchanged screen after a tap produces no interaction evidence`() {
        val before = screen(button())
        val after = screen(button())
        assertNull(TapEvidence.interaction(before, after, before.nodes.single(), after.nodes.single()))
    }

    @Test
    fun `no-op tap does not verify on dispatch alone`() {
        val target = button()
        val before = screen(target)
        val after = screen(button())
        val result = DeterministicVerifier.verify(
            AniobAction.Tap(SemanticTarget.SomIndex(1)), before, after, resolvedNode = target
        )
        // Dispatched but unevidenced: UNCONFIRMED (never a pass), so the loop rechecks the
        // screen instead of declaring the tap done.
        assertEquals(DeterministicVerifier.Status.UNCONFIRMED, result.status)
        assertTrue(!result.isExpected)
    }

    @Test
    fun `target gaining focus is interaction evidence`() {
        val target = button()
        val before = screen(target)
        val afterNode = button(focused = true)
        val after = screen(afterNode)
        val signal = TapEvidence.interaction(before, after, target, afterNode)
        assertTrue(signal?.category == DeterministicVerifier.EvidenceCategory.INPUT_FOCUS)
    }

    @Test
    fun `target state change is interaction evidence`() {
        val target = button(checked = false)
        val before = screen(target)
        val afterNode = button(checked = true)
        val signal = TapEvidence.interaction(before, screen(afterNode), target, afterNode)
        assertTrue(signal?.category == DeterministicVerifier.EvidenceCategory.TARGET_STATE)
    }

    @Test
    fun `disabled or hidden target is not actionable`() {
        val s = screen(button())
        assertTrue(TapEvidence.isActionable(button(), s))
        assertTrue(!TapEvidence.isActionable(button().copy(isEnabled = false), s))
        assertTrue(!TapEvidence.isActionable(button().copy(isVisibleToUser = false), s))
    }
}
