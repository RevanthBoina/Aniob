package com.aniob.app.ui

import com.aniob.core.auth.AniobCloudSelection
import com.aniob.core.auth.AniobCloudSource
import org.junit.Assert.assertEquals
import org.junit.Test

class CloudSelectionLabelTest {
    @Test fun labelsTheExplicitAccountSource() {
        assertEquals(
            "Account (gpt-test)",
            cloudSelectionLabel(AniobCloudSelection.Use(AniobCloudSource.ACCOUNT), "gpt-test")
        )
    }

    @Test fun labelsAnUnavailableSourceWithItsActionableReason() {
        assertEquals(
            "Cloud unavailable: Sign in again in Settings.",
            cloudSelectionLabel(
                AniobCloudSelection.Unavailable(AniobCloudSource.ACCOUNT, "Sign in again in Settings."),
                "gpt-test"
            )
        )
    }
}
