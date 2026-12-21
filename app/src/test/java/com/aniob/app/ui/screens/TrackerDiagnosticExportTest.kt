package com.aniob.app.ui.screens

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackerDiagnosticExportTest {
    @Test fun `diagnostic export masks credential-shaped text and escapes json`() {
        val json = trackerStepDiagnosticJson(
            stepIndex = 3,
            action = "tap \"Continue\"",
            success = false,
            latencyMs = 42,
            failure = "Bearer sk-test-secret-123456789\nnext"
        )

        assertTrue(json.contains("\"action\":\"tap \\\"Continue\\\"\""))
        assertTrue(json.contains("Bearer [REDACTED]\\nnext"))
        assertFalse(json.contains("sk-test-secret-123456789"))
    }
}
