package com.aniob.core.grounding

import com.aniob.core.domain.AniobNode
import com.aniob.core.domain.AniobRect
import com.aniob.core.domain.AniobScreenState
import com.aniob.core.domain.SemanticTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AniobGroundingResolverTest {

    private fun makeNode(
        id: Int,
        text: String = "",
        contentDesc: String = "",
        viewId: String = "",
        clickable: Boolean = true,
        enabled: Boolean = true,
        visible: Boolean = true
    ): AniobNode = AniobNode(
        id = id,
        className = "android.widget.Button",
        text = text,
        contentDescription = contentDesc,
        viewId = viewId,
        isClickable = clickable,
        isEnabled = enabled,
        isVisibleToUser = visible,
        bounds = AniobRect(10, 10, 110, 60)
    )

    @Test
    fun `resolves valid visible enabled node by som index`() {
        val screen = AniobScreenState(
            packageName = "com.test",
            nodes = listOf(makeNode(id = 5, text = "Save"))
        )
        val resolved = AniobGroundingResolver.resolve(SemanticTarget.SomIndex(5), screen)
        assertNotNull(resolved)
        assertEquals(5, resolved?.node?.id)
        assertEquals(60, resolved?.x)
        assertEquals(35, resolved?.y)
    }

    @Test
    fun `rejects invisible or disabled node by som index`() {
        val screen = AniobScreenState(
            packageName = "com.test",
            nodes = listOf(
                makeNode(id = 1, text = "Disabled", enabled = false),
                makeNode(id = 2, text = "Invisible", visible = false)
            )
        )
        assertNull(AniobGroundingResolver.resolve(SemanticTarget.SomIndex(1), screen))
        assertNull(AniobGroundingResolver.resolve(SemanticTarget.SomIndex(2), screen))
    }

    @Test
    fun `rejects invisible or disabled node by text and content desc`() {
        val screen = AniobScreenState(
            packageName = "com.test",
            nodes = listOf(
                makeNode(id = 1, text = "Submit", enabled = false),
                makeNode(id = 2, contentDesc = "Close icon", visible = false)
            )
        )
        assertNull(AniobGroundingResolver.resolve(SemanticTarget.Text("Submit"), screen))
        assertNull(AniobGroundingResolver.resolve(SemanticTarget.ContentDesc("Close icon"), screen))
    }

    @Test
    fun `rejects ambiguous text targets without clickable disambiguation`() {
        val screen = AniobScreenState(
            packageName = "com.test",
            nodes = listOf(
                makeNode(id = 1, text = "More", clickable = true),
                makeNode(id = 2, text = "More", clickable = true)
            )
        )
        // Two identical clickable "More" nodes -> ambiguous -> null
        assertNull(AniobGroundingResolver.resolve(SemanticTarget.Text("More"), screen))
    }

    @Test
    fun `disambiguates text targets when only one is clickable`() {
        val screen = AniobScreenState(
            packageName = "com.test",
            nodes = listOf(
                makeNode(id = 1, text = "Settings", clickable = false),
                makeNode(id = 2, text = "Settings", clickable = true)
            )
        )
        val resolved = AniobGroundingResolver.resolve(SemanticTarget.Text("Settings"), screen)
        assertNotNull(resolved)
        assertEquals(2, resolved?.node?.id)
    }
    @Test
    fun `coordinates without an observed node fail closed`() {
        val empty = AniobScreenState(packageName = "com.test", nodes = emptyList())
        assertNull(AniobGroundingResolver.resolve(SemanticTarget.NormalizedCoordinate(50, 50), empty))
        assertNull(AniobGroundingResolver.resolve(SemanticTarget.BoundingBox(10, 10, 20, 20), empty))
    }

    @Test
    fun `tied fuzzy labels are not guessed`() {
        val screen = AniobScreenState(packageName = "com.test", nodes = listOf(
            makeNode(1, text = "Settings", clickable = false),
            makeNode(2, text = "Settings", clickable = false)
        ))
        assertNull(AniobGroundingResolver.resolve(SemanticTarget.Text("Setting"), screen))
    }

    // ------------------------------------------------------------ tap fallback picker ----

    private fun tapNode(
        id: Int,
        text: String = "",
        desc: String = "",
        viewId: String = "",
        bounds: AniobRect = AniobRect(100, 100, 300, 180),
        click: Boolean = true,
        enabled: Boolean = true,
        scrollable: Boolean = false
    ) = AniobNode(
        id = id,
        className = "android.widget.Button",
        text = text,
        contentDescription = desc,
        viewId = viewId,
        isClickable = click,
        isEnabled = enabled,
        isScrollable = scrollable,
        bounds = bounds
    )

    private fun pick(
        x: Int,
        y: Int,
        nodes: List<AniobNode>,
        intended: AniobNode? = null,
        ime: AniobRect? = null
    ): AniobNode? = AniobGroundingResolver.pickTapFallback(x, y, 1080, 2400, nodes, intended, ime)

    @Test
    fun `fallback picks the normal button containing the point`() {
        val button = tapNode(1, text = "Save")
        assertEquals(1, pick(200, 140, listOf(button), intended = button)?.id)
    }

    @Test
    fun `fallback picks an icon-only button by its description`() {
        val icon = tapNode(1, desc = "More options", bounds = AniobRect(900, 100, 1000, 200))
        assertEquals(1, pick(950, 150, listOf(icon))?.id)
    }

    @Test
    fun `fallback picks the clickable parent around label text`() {
        val parent = tapNode(1, bounds = AniobRect(100, 100, 500, 220))
        val label = tapNode(2, text = "Open settings", click = false, bounds = AniobRect(140, 140, 460, 180))
        assertEquals(1, pick(300, 160, listOf(parent, label))?.id)
    }

    @Test
    fun `fallback picks the smallest of overlapping controls`() {
        val big = tapNode(1, text = "Open", bounds = AniobRect(100, 100, 500, 300))
        val small = tapNode(2, text = "Details", bounds = AniobRect(180, 140, 320, 200))
        assertEquals(2, pick(250, 170, listOf(big, small))?.id)
    }

    @Test
    fun `fallback refuses a point under the keyboard`() {
        val button = tapNode(1, text = "Save", bounds = AniobRect(100, 1800, 500, 1900))
        val ime = AniobRect(0, 1600, 1080, 2400)
        assertNull(pick(300, 1850, listOf(button), ime = ime))
        // A candidate whose centre sits under the keyboard is also refused.
        val straddling = tapNode(2, text = "Save", bounds = AniobRect(100, 1500, 500, 1750))
        assertNull(pick(300, 1550, listOf(straddling), ime = ime))
    }

    @Test
    fun `fallback excludes disabled and scrollable containers`() {
        val disabled = tapNode(1, text = "Save", enabled = false)
        assertNull(pick(200, 140, listOf(disabled)))
        val scroller = tapNode(2, bounds = AniobRect(0, 0, 1080, 1200), scrollable = true)
        assertNull(pick(500, 600, listOf(scroller)))
    }

    @Test
    fun `fallback refuses whole-screen-sized containers`() {
        val huge = tapNode(1, bounds = AniobRect(0, 0, 1080, 2400))
        assertNull(pick(500, 1200, listOf(huge)))
    }

    @Test
    fun `fallback never re-taps an outward or stateful control`() {
        assertTrue(AniobGroundingResolver.mayBeOutward("Send", null))
        assertTrue(AniobGroundingResolver.mayBeOutward("Pay \$12.00", null))
        assertTrue(AniobGroundingResolver.mayBeOutward("Delete photo", null))
        assertTrue(AniobGroundingResolver.mayBeOutward("Follow", null))
        assertTrue(AniobGroundingResolver.mayBeOutward(null, "com.example:id/btn_send_message"))
        assertTrue(AniobGroundingResolver.mayBeOutward(null, "com.example:id/payNowButton"))
        assertTrue(!AniobGroundingResolver.mayBeOutward("More options", null))
        assertTrue(!AniobGroundingResolver.mayBeOutward("Settings", "com.example:id/settings_row"))
        // The only control under the point is a Send button: no fallback gesture.
        val send = tapNode(1, text = "Send", bounds = AniobRect(800, 2000, 1040, 2130))
        assertNull(pick(920, 2060, listOf(send)))
    }

    @Test
    fun `fallback after a transition stays inside the intended control`() {
        val intended = tapNode(1, text = "Save", bounds = AniobRect(100, 100, 300, 200))
        // After the transition the point sits over an unrelated overlapping control only.
        val unrelated = tapNode(2, text = "Open", bounds = AniobRect(150, 150, 250, 250))
        assertNull(pick(200, 180, listOf(unrelated), intended = intended))
        // The same control re-laid-out (smaller, inside the old bounds) is a valid fallback.
        val relaidOut = tapNode(3, text = "Save", bounds = AniobRect(140, 120, 260, 180))
        assertEquals(3, pick(200, 150, listOf(relaidOut), intended = intended)?.id)
        // Its clickable ancestor containing it is valid too.
        val ancestor = tapNode(4, text = "Save", bounds = AniobRect(80, 80, 340, 220))
        assertEquals(4, pick(200, 150, listOf(ancestor), intended = intended)?.id)
    }

    @Test
    fun `fallback invents nothing when no candidate contains the point`() {
        val elsewhere = tapNode(1, text = "Save", bounds = AniobRect(600, 600, 800, 700))
        assertNull(pick(200, 140, listOf(elsewhere)))
    }

}
