package com.aniob.app.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AniobEgressLedgerTest {

    @Before
    fun reset() = AniobEgressLedger.clear()

    @Test
    fun categoriesAreRecordedWithoutContent() {
        AniobEgressLedger.record(
            provider = "test",
            model = "m1",
            promptChars = 100,
            completionChars = 40,
            latencyMs = 12,
            dataCategories = setOf(EgressDataCategory.USER_PROMPT, EgressDataCategory.SCREENSHOT)
        )
        // Legacy call shape (no categories) still records.
        AniobEgressLedger.record("test", "m2", 10, 5, 3)

        val events = AniobEgressLedger.events.value
        assertEquals(2, events.size)
        assertTrue(EgressDataCategory.SCREENSHOT in events[0].dataCategories)
        assertTrue(events[1].dataCategories.isEmpty())
        assertEquals(1, AniobEgressLedger.countByCategory(EgressDataCategory.SCREENSHOT))
        assertEquals(0, AniobEgressLedger.countByCategory(EgressDataCategory.FILE_CONTENT))
        assertEquals(110, AniobEgressLedger.getTotalPromptChars())
    }
}
