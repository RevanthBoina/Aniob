package com.aniob.core.execution

import com.aniob.core.domain.ActionBurst
import com.aniob.core.domain.AniobAction
import com.aniob.core.domain.AniobNode
import com.aniob.core.domain.AniobRect
import com.aniob.core.domain.AniobScreenState
import com.aniob.core.domain.SemanticTarget
import com.aniob.core.perception.ActionTargetResolver
import com.aniob.core.perception.FieldFocusPolicy
import com.aniob.core.perception.TextCommitGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The one action-level target-resolution contract: the unnamed-input sentinel resolves only for an
 * input, only when exactly one usable editable field exists; a stale resource id resolves only via
 * its declared semantic fallback, and only to a unique control.
 */
class ActionTargetResolverTest {

    private fun node(
        id: Int,
        cls: String,
        text: String = "",
        desc: String = "",
        viewId: String = "",
        click: Boolean = false,
        edit: Boolean = false,
        password: Boolean = false,
        enabled: Boolean = true,
        visible: Boolean = true,
        hint: String = "",
        assoc: String = "",
        section: String = "",
        top: Int = -1,
        bounds: AniobRect? = null
    ) = AniobNode(
        id = id,
        className = cls,
        text = text,
        contentDescription = desc,
        viewId = viewId,
        isClickable = click,
        isEditable = edit,
        isPassword = password,
        isEnabled = enabled,
        isVisibleToUser = visible,
        hintText = hint,
        associatedLabel = assoc,
        sectionLabel = section,
        bounds = bounds ?: AniobRect(0, if (top >= 0) top else id * 100, 500, (if (top >= 0) top else id * 100) + 80)
    )

    private fun screen(nodes: List<AniobNode>) = AniobScreenState(packageName = "com.example", nodes = nodes)

    private fun unnamedInput(text: String = "7:30") =
        AniobAction.InputText(SemanticTarget.SomIndex(ActionBurst.UNNAMED_TARGET), text)

    // ---------------------------------------------------------------- unnamed input sentinel ----

    @Test
    fun `unnamed input resolves to the single visible editable field`() {
        val single = screen(listOf(node(7, "android.widget.EditText", edit = true)))
        val resolved = ActionTargetResolver.resolve(unnamedInput(), single)
        assertNotNull(resolved)
        assertEquals(7, resolved!!.node.id)
    }

    @Test
    fun `unnamed input fails closed when there is no editable field`() {
        val none = screen(listOf(node(1, "android.widget.Button", text = "Save", click = true)))
        assertNull(ActionTargetResolver.resolve(unnamedInput(), none))
    }

    @Test
    fun `unnamed input fails closed when there are two editable fields`() {
        val two = screen(listOf(
            node(1, "android.widget.EditText", edit = true),
            node(2, "android.widget.EditText", edit = true)
        ))
        assertNull(ActionTargetResolver.resolve(unnamedInput(), two))
    }

    @Test
    fun `unnamed input fails closed when the only field is disabled`() {
        val disabled = screen(listOf(node(1, "android.widget.EditText", edit = true, enabled = false)))
        assertNull(ActionTargetResolver.resolve(unnamedInput(), disabled))
    }

    @Test
    fun `unnamed input never types into a password field`() {
        val secure = screen(listOf(node(1, "android.widget.EditText", edit = true, password = true)))
        assertNull(ActionTargetResolver.resolve(unnamedInput(), secure))
    }

    @Test
    fun `the sentinel is meaningless for a tap`() {
        val single = screen(listOf(node(7, "android.widget.EditText", edit = true)))
        val tap = AniobAction.Tap(SemanticTarget.SomIndex(ActionBurst.UNNAMED_TARGET))
        assertNull(ActionTargetResolver.resolve(tap, single))
    }

    @Test
    fun `executor turns the sentinel on a tap into grounding_miss, never a coordinate`() {
        val single = screen(listOf(node(7, "android.widget.EditText", edit = true)))
        val command = AniobActionExecutor.planDispatch(AniobAction.Tap(SemanticTarget.SomIndex(ActionBurst.UNNAMED_TARGET)), single)
        assertTrue(command is DispatchCommand.NoOp)
        assertTrue(command.targetDescription.startsWith("noop:grounding_miss:"))
    }

    @Test
    fun `named input into a non-editable node is a miss`() {
        val button = screen(listOf(node(4, "android.widget.Button", text = "Save", click = true)))
        val input = AniobAction.InputText(SemanticTarget.Text("Save"), "hello")
        assertNull(ActionTargetResolver.resolve(input, button))
    }

    // ------------------------------------------------------------ resource-id semantic fallback ----

    @Test
    fun `exact resource id still wins over the label fallback`() {
        val exact = screen(listOf(
            node(1, "android.widget.Button", text = "Other", viewId = "pkg:id/confirm", click = true),
            node(2, "android.widget.Button", text = "Save", viewId = "pkg:id/legacy_save", click = true)
        ))
        val action = AniobAction.Tap(SemanticTarget.ResourceId("pkg:id/legacy_save", label = "Save"))
        val resolved = ActionTargetResolver.resolve(action, exact)
        assertNotNull(resolved)
        assertEquals(2, resolved!!.node.id)
    }

    @Test
    fun `stale resource id falls back to a unique label match`() {
        val renamed = screen(listOf(
            node(9, "android.widget.Button", text = "Save", viewId = "pkg:id/new_save", click = true)
        ))
        val action = AniobAction.Tap(SemanticTarget.ResourceId("pkg:id/old_save", label = "Save"))
        val resolved = ActionTargetResolver.resolve(action, renamed)
        assertNotNull(resolved)
        assertEquals(9, resolved!!.node.id)
    }

    @Test
    fun `stale resource id with ambiguous label matches nothing`() {
        val twice = screen(listOf(
            node(1, "android.widget.Button", text = "Save", viewId = "pkg:id/a", click = true),
            node(2, "android.widget.Button", text = "Save", viewId = "pkg:id/b", click = true)
        ))
        val action = AniobAction.Tap(SemanticTarget.ResourceId("pkg:id/gone", label = "Save"))
        assertNull(ActionTargetResolver.resolve(action, twice))
    }

    @Test
    fun `stale resource id falls back to the accessibility label`() {
        val renamed = screen(listOf(
            node(3, "android.widget.ImageButton", desc = "Send", viewId = "pkg:id/send_v2", click = true)
        ))
        val action = AniobAction.Tap(SemanticTarget.ResourceId("pkg:id/send_v1", desc = "Send"))
        val resolved = ActionTargetResolver.resolve(action, renamed)
        assertNotNull(resolved)
        assertEquals(3, resolved!!.node.id)
    }

    @Test
    fun `a contradicting expected class refuses the fallback instead of guessing`() {
        val wrongClass = screen(listOf(
            node(5, "android.widget.TextView", text = "Save", viewId = "pkg:id/x")
        ))
        val action = AniobAction.Tap(
            SemanticTarget.ResourceId("pkg:id/gone", label = "Save", expectedClass = "Button")
        )
        assertNull(ActionTargetResolver.resolve(action, wrongClass))
    }

    @Test
    fun `no label and no desc means no fallback at all`() {
        val renamed = screen(listOf(
            node(9, "android.widget.Button", text = "Save", viewId = "pkg:id/new_save", click = true)
        ))
        val action = AniobAction.Tap(SemanticTarget.ResourceId("pkg:id/old_save"))
        assertNull(ActionTargetResolver.resolve(action, renamed))
    }

    // ------------------------------------------------------- field-specific resolution ----

    private fun fieldResolution(action: AniobAction.InputText, s: AniobScreenState) =
        ActionTargetResolver.resolveForInput(action, s)

    @Test
    fun `named input by index resolves to the editable it names`() {
        val s = screen(listOf(
            node(1, "android.widget.Button", text = "Menu", click = true),
            node(3, "android.widget.EditText", edit = true)
        ))
        val resolved = fieldResolution(AniobAction.InputText(SemanticTarget.SomIndex(3), "a@b.c"), s)
        assertTrue(resolved is ActionTargetResolver.FieldResolution.Resolved)
        resolved as ActionTargetResolver.FieldResolution.Resolved
        assertEquals(3, resolved.node.id)
        assertEquals(ActionTargetResolver.Via.EXPLICIT, resolved.via)
    }

    @Test
    fun `label target resolves to its associated editable below it`() {
        val s = screen(listOf(
            node(1, "android.widget.TextView", text = "Email", top = 100),
            node(2, "android.widget.EditText", edit = true, assoc = "Email", top = 160)
        ))
        val resolved = fieldResolution(AniobAction.InputText(SemanticTarget.Text("Email"), "a@b.c"), s)
        assertTrue(resolved is ActionTargetResolver.FieldResolution.Resolved)
        resolved as ActionTargetResolver.FieldResolution.Resolved
        assertEquals(2, resolved.node.id)
        assertEquals(ActionTargetResolver.Via.ASSOCIATED, resolved.via)
    }

    @Test
    fun `container target resolves to the single editable inside it`() {
        val s = screen(listOf(
            node(1, "android.widget.LinearLayout", viewId = "pkg:id/form", click = true,
                bounds = AniobRect(0, 0, 1080, 800)),
            node(2, "android.widget.EditText", edit = true, bounds = AniobRect(40, 200, 1040, 300))
        ))
        val resolved = fieldResolution(
            AniobAction.InputText(SemanticTarget.ResourceId("pkg:id/form"), "Ada"), s
        )
        assertTrue(resolved is ActionTargetResolver.FieldResolution.Resolved)
        resolved as ActionTargetResolver.FieldResolution.Resolved
        assertEquals(2, resolved.node.id)
        assertEquals(ActionTargetResolver.Via.DESCENDANT, resolved.via)
    }

    @Test
    fun `fake search bar yields tap-to-focus and the executor plans the entry tap`() {
        val s = screen(listOf(
            node(1, "android.widget.LinearLayout", text = "Search", hint = "Search apps",
                click = true, viewId = "pkg:id/search_bar", bounds = AniobRect(0, 100, 1080, 220))
        ))
        val action = AniobAction.InputText(SemanticTarget.Text("Search"), "calendar")
        val resolved = fieldResolution(action, s)
        assertTrue(resolved is ActionTargetResolver.FieldResolution.TapToFocus)
        val command = AniobActionExecutor.planDispatch(action, s)
        assertTrue(command is DispatchCommand.SetText)
        command as DispatchCommand.SetText
        assertEquals(1, command.tapEntryNodeId)
        assertEquals(1, command.nodeId)
    }

    @Test
    fun `ordinary button never receives text and is not an input entry`() {
        val s = screen(listOf(
            node(4, "android.widget.Button", text = "Search", click = true)
        ))
        val resolved = fieldResolution(AniobAction.InputText(SemanticTarget.Text("Search"), "x"), s)
        assertTrue(resolved is ActionTargetResolver.FieldResolution.NotEditable)
    }

    @Test
    fun `two email fields are distinguished by section, bare email clarifies`() {
        val s = screen(listOf(
            node(1, "android.widget.EditText", edit = true, assoc = "Email", section = "Account", top = 100),
            node(2, "android.widget.EditText", edit = true, assoc = "Email", section = "Billing", top = 300)
        ))
        val billing = fieldResolution(AniobAction.InputText(SemanticTarget.Text("Billing email"), "b@x.c"), s)
        assertTrue(billing is ActionTargetResolver.FieldResolution.Resolved)
        assertEquals(2, (billing as ActionTargetResolver.FieldResolution.Resolved).node.id)

        val bareAction = AniobAction.InputText(SemanticTarget.Text("Email"), "a@b.c")
        val bare = fieldResolution(bareAction, s)
        assertTrue(bare is ActionTargetResolver.FieldResolution.Ambiguous)
        bare as ActionTargetResolver.FieldResolution.Ambiguous
        assertEquals(listOf("Account Email", "Billing Email"), bare.descriptions)
        // The executor surfaces the ambiguity instead of silently picking the first field.
        val command = AniobActionExecutor.planDispatch(bareAction, s)
        assertTrue(command is DispatchCommand.NoOp)
        val reason = (command as DispatchCommand.NoOp).reason
        assertTrue(reason.startsWith("ambiguous_field:"))
        assertTrue(reason.contains("Account Email"))
        assertTrue(reason.contains("Billing Email"))
        assertNull(ActionTargetResolver.resolve(bareAction, s))
    }

    @Test
    fun `billing and shipping address are distinguished by section`() {
        val s = screen(listOf(
            node(1, "android.widget.EditText", edit = true, assoc = "Address", section = "Billing address", top = 100),
            node(2, "android.widget.EditText", edit = true, assoc = "Address", section = "Shipping address", top = 300)
        ))
        val shipping = fieldResolution(AniobAction.InputText(SemanticTarget.Text("Shipping address"), "2 Oak St"), s)
        assertTrue(shipping is ActionTargetResolver.FieldResolution.Resolved)
        assertEquals(2, (shipping as ActionTargetResolver.FieldResolution.Resolved).node.id)
        val bare = fieldResolution(AniobAction.InputText(SemanticTarget.Text("Address"), "1 Main St"), s)
        assertTrue(bare is ActionTargetResolver.FieldResolution.Ambiguous)
    }

    @Test
    fun `mobile and alternate phone are distinguished by their labels`() {
        val s = screen(listOf(
            node(1, "android.widget.EditText", edit = true, assoc = "Mobile phone", top = 100),
            node(2, "android.widget.EditText", edit = true, assoc = "Alternate phone", top = 300)
        ))
        val mobile = fieldResolution(AniobAction.InputText(SemanticTarget.Text("Mobile phone"), "5550100"), s)
        assertTrue(mobile is ActionTargetResolver.FieldResolution.Resolved)
        assertEquals(1, (mobile as ActionTargetResolver.FieldResolution.Resolved).node.id)
        val bare = fieldResolution(AniobAction.InputText(SemanticTarget.Text("Phone"), "5550100"), s)
        assertTrue(bare is ActionTargetResolver.FieldResolution.Ambiguous)
    }

    @Test
    fun `date of birth and appointment date are distinguished by their labels`() {
        val s = screen(listOf(
            node(1, "android.widget.EditText", edit = true, assoc = "Date of birth", hint = "DD/MM/YYYY", top = 100),
            node(2, "android.widget.EditText", edit = true, assoc = "Appointment date", top = 300)
        ))
        val dob = fieldResolution(AniobAction.InputText(SemanticTarget.Text("Date of birth"), "01/01/1990"), s)
        assertTrue(dob is ActionTargetResolver.FieldResolution.Resolved)
        assertEquals(1, (dob as ActionTargetResolver.FieldResolution.Resolved).node.id)
        val appt = fieldResolution(AniobAction.InputText(SemanticTarget.Text("Appointment date"), "02/02/2026"), s)
        assertTrue(appt is ActionTargetResolver.FieldResolution.Resolved)
        assertEquals(2, (appt as ActionTargetResolver.FieldResolution.Resolved).node.id)
        val bare = fieldResolution(AniobAction.InputText(SemanticTarget.Text("Date"), "x"), s)
        assertTrue(bare is ActionTargetResolver.FieldResolution.Ambiguous)
    }

    @Test
    fun `unresolvable duplicate fields are ambiguous, never first-picked`() {
        val s = screen(listOf(
            node(1, "android.widget.EditText", edit = true, assoc = "Email", top = 100),
            node(2, "android.widget.EditText", edit = true, assoc = "Email", top = 300)
        ))
        val action = AniobAction.InputText(SemanticTarget.Text("Email"), "a@b.c")
        assertTrue(fieldResolution(action, s) is ActionTargetResolver.FieldResolution.Ambiguous)
        val command = AniobActionExecutor.planDispatch(action, s)
        assertTrue(command is DispatchCommand.NoOp)
        assertTrue((command as DispatchCommand.NoOp).reason.startsWith("ambiguous_field:"))
    }

    @Test
    fun `disabled or hidden named field does not resolve`() {
        val disabled = screen(listOf(
            node(1, "android.widget.EditText", edit = true, assoc = "Email", enabled = false)
        ))
        assertTrue(
            fieldResolution(AniobAction.InputText(SemanticTarget.Text("Email"), "x"), disabled)
                is ActionTargetResolver.FieldResolution.Missing
        )
        val hidden = screen(listOf(
            node(1, "android.widget.EditText", edit = true, assoc = "Email", visible = false)
        ))
        assertTrue(
            fieldResolution(AniobAction.InputText(SemanticTarget.Text("Email"), "x"), hidden)
                is ActionTargetResolver.FieldResolution.Missing
        )
    }

    @Test
    fun `password field needs its exact name, a typo query goes elsewhere`() {
        val s = screen(listOf(
            node(1, "android.widget.EditText", edit = true, assoc = "Password", password = true, top = 100),
            node(2, "android.widget.EditText", edit = true, assoc = "City", hint = "Password", top = 300)
        ))
        // A loose (typo-tier) query must not wander into the protected field.
        val typo = fieldResolution(AniobAction.InputText(SemanticTarget.Text("passwrod"), "x"), s)
        assertTrue(typo is ActionTargetResolver.FieldResolution.Resolved)
        assertEquals(2, (typo as ActionTargetResolver.FieldResolution.Resolved).node.id)
        // Naming the protected field exactly is an explicit request and resolves to it.
        val exact = fieldResolution(AniobAction.InputText(SemanticTarget.Text("Password"), "x"), s)
        assertTrue(exact is ActionTargetResolver.FieldResolution.Resolved)
        assertEquals(1, (exact as ActionTargetResolver.FieldResolution.Resolved).node.id)
    }

    @Test
    fun `sameField tolerates a keyboard shift but not a neighbouring field`() {
        val original = node(1, "android.widget.EditText", edit = true, viewId = "pkg:id/email",
            bounds = AniobRect(100, 500, 980, 620))
        // Keyboard opens, the page shifts up 150px: still the same field (tol = 15% of 1080).
        val shifted = original.copy(id = 9, bounds = AniobRect(100, 350, 980, 470))
        assertTrue(ActionTargetResolver.sameField(original, shifted, 1080))
        // The field below it: different view id, farther centre. Never the same field.
        val neighbour = node(2, "android.widget.EditText", edit = true, viewId = "pkg:id/phone",
            bounds = AniobRect(100, 650, 980, 770))
        assertTrue(!ActionTargetResolver.sameField(original, neighbour, 1080))
        // Same id but moved across the screen: not the same field.
        val movedFar = original.copy(bounds = AniobRect(100, 1200, 980, 1320))
        assertTrue(!ActionTargetResolver.sameField(original, movedFar, 1080))
        // Same id and place but a much taller box (a different widget reused the id): not same.
        val resized = original.copy(bounds = AniobRect(100, 500, 980, 820))
        assertTrue(!ActionTargetResolver.sameField(original, resized, 1080))
        // Different widget class: not same.
        val otherClass = original.copy(className = "android.widget.AutoCompleteTextView")
        assertTrue(!ActionTargetResolver.sameField(original, otherClass, 1080))
    }

    @Test
    fun `focus policy commits only when the intended field holds focus`() {
        val original = node(1, "android.widget.EditText", edit = true, viewId = "pkg:id/email",
            bounds = AniobRect(100, 500, 980, 620))
        assertEquals(
            FieldFocusPolicy.Verdict.WAIT,
            FieldFocusPolicy.decide(original, null, 1080)
        )
        val recreated = original.copy(id = 7, bounds = AniobRect(100, 420, 980, 540))
        assertEquals(
            FieldFocusPolicy.Verdict.COMMIT,
            FieldFocusPolicy.decide(original, recreated, 1080)
        )
        val neighbour = node(2, "android.widget.EditText", edit = true, viewId = "pkg:id/phone",
            bounds = AniobRect(100, 650, 980, 770))
        assertEquals(
            FieldFocusPolicy.Verdict.ABORT_WRONG_FIELD,
            FieldFocusPolicy.decide(original, neighbour, 1080)
        )
    }

    @Test
    fun `commit guard allows exactly one attempt and blocks retries after uncertainty`() {
        val guard = TextCommitGuard()
        assertTrue(guard.canAttempt)
        assertTrue(guard.tryBegin())
        assertTrue(!guard.tryBegin())
        guard.markUncertain()
        assertTrue(!guard.canAttempt)
        assertEquals(TextCommitGuard.State.UNCERTAIN, guard.state)

        val done = TextCommitGuard()
        assertTrue(done.tryBegin())
        done.markDone()
        assertTrue(!done.canAttempt)
        assertEquals(TextCommitGuard.State.DONE, done.state)
    }
}
