package com.aniob.core.grounding

import com.aniob.core.domain.AniobNode
import com.aniob.core.domain.AniobRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Deterministic multi-field selection: exact associated label beats hint beats view-id token;
 * section context distinguishes identically-labelled fields only when the query names a section;
 * any remaining tie is Ambiguous (the caller clarifies), never a first-pick. A protected field
 * is selectable only by its exact name.
 */
class AniobTargetMatcherFieldTest {

    private fun field(
        id: Int,
        top: Int,
        assoc: String = "",
        section: String = "",
        hint: String = "",
        viewId: String = "",
        password: Boolean = false,
        text: String = ""
    ) = AniobNode(
        id = id,
        className = "android.widget.EditText",
        text = text,
        viewId = viewId,
        isEditable = true,
        isPassword = password,
        hintText = hint,
        associatedLabel = assoc,
        sectionLabel = section,
        bounds = AniobRect(0, top, 500, top + 80)
    )

    private fun matchId(query: String, fields: List<AniobNode>): Int? =
        (AniobTargetMatcher.matchField(query, fields) as? AniobTargetMatcher.Result.Match)?.node?.id

    @Test
    fun `exact associated label beats exact hint`() {
        val fields = listOf(
            field(1, 100, assoc = "City", hint = "Email"),
            field(2, 300, assoc = "Email")
        )
        assertEquals(2, matchId("Email", fields))
    }

    @Test
    fun `hint beats view-id token when the label is silent`() {
        val fields = listOf(
            field(1, 100, viewId = "pkg:id/et_email"),
            field(2, 300, hint = "Email address")
        )
        // Field 2: hint phrase (rank 2). Field 1: view-id token phrase (rank 3). Same tier,
        // stronger source wins.
        assertEquals(2, matchId("Email", fields))
    }

    @Test
    fun `view-id token selects when nothing else names the field`() {
        val fields = listOf(
            field(1, 100, viewId = "pkg:id/et_email"),
            field(2, 300, assoc = "Name")
        )
        assertEquals(1, matchId("Email", fields))
    }

    @Test
    fun `section in the query selects the field in that section`() {
        val fields = listOf(
            field(1, 100, assoc = "Email", section = "Account"),
            field(2, 300, assoc = "Email", section = "Billing")
        )
        assertEquals(2, matchId("Billing email", fields))
        assertEquals(1, matchId("Account email", fields))
    }

    @Test
    fun `a query naming neither section stays ambiguous`() {
        val fields = listOf(
            field(1, 100, assoc = "Email", section = "Account"),
            field(2, 300, assoc = "Email", section = "Billing")
        )
        val result = AniobTargetMatcher.matchField("Email", fields)
        assertTrue(result is AniobTargetMatcher.Result.Ambiguous)
        assertEquals(listOf(1, 2), (result as AniobTargetMatcher.Result.Ambiguous).nodes.map { it.id })
    }

    @Test
    fun `identical duplicates with no context stay ambiguous`() {
        val fields = listOf(
            field(1, 100, assoc = "Email"),
            field(2, 300, assoc = "Email")
        )
        assertTrue(AniobTargetMatcher.matchField("Email", fields) is AniobTargetMatcher.Result.Ambiguous)
    }

    @Test
    fun `billing versus shipping address by section-qualified name`() {
        val fields = listOf(
            field(1, 100, assoc = "Address", section = "Billing address"),
            field(2, 300, assoc = "Address", section = "Shipping address")
        )
        assertEquals(1, matchId("Billing address", fields))
        assertEquals(2, matchId("Shipping address", fields))
    }

    @Test
    fun `password field is invisible to loose tiers`() {
        val fields = listOf(
            field(1, 100, assoc = "Password", password = true),
            field(2, 300, assoc = "Hint", hint = "Password")
        )
        // Typo-tier on the protected field's name must not select it.
        assertEquals(2, matchId("passwrod", fields))
        // The exact name may.
        assertEquals(1, matchId("Password", fields))
    }

    @Test
    fun `geometry recovers an unstamped label above the field`() {
        val label = AniobNode(
            id = 9, className = "android.widget.TextView", text = "Email",
            bounds = AniobRect(0, 100, 200, 140)
        )
        val unnamed = field(2, 150)
        val other = field(3, 400, assoc = "Phone")
        val result = AniobTargetMatcher.matchField("Email", listOf(unnamed, other), listOf(label, unnamed, other))
        assertTrue(result is AniobTargetMatcher.Result.Match)
        assertEquals(2, (result as AniobTargetMatcher.Result.Match).node.id)
    }

    @Test
    fun `no field matches an unrelated query`() {
        val fields = listOf(field(1, 100, assoc = "Email"), field(2, 300, assoc = "Name"))
        assertTrue(AniobTargetMatcher.matchField("Zebra", fields) is AniobTargetMatcher.Result.None)
    }

    @Test
    fun `disabled and hidden fields are not candidates`() {
        val disabled = field(1, 100, assoc = "Email").copy(isEnabled = false)
        val hidden = field(2, 300, assoc = "Email").copy(isVisibleToUser = false)
        assertTrue(
            AniobTargetMatcher.matchField("Email", listOf(disabled, hidden)) is AniobTargetMatcher.Result.None
        )
    }
}
