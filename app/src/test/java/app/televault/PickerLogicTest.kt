package app.televault

import app.televault.core.EXTERNAL_FLOW_FAILURE_GRACE_MS
import app.televault.core.documentPickerMimeTypes
import app.televault.core.externalGraceAfterFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PickerLogicTest {
    @Test
    fun `document picker passes no mime types so HyperOS opens it`() {
        val types = documentPickerMimeTypes()
        // Empty = contract sets type */* without EXTRA_MIME_TYPES.
        // "*/*" inside the array made HyperOS DocumentsUI throw
        // IllegalArgumentException and the picker never opened.
        assertTrue(types.isEmpty())
        assertFalse(types.contains("*/*"))
    }

    @Test
    fun `failed external launch keeps a short grace`() {
        val now = 1_000_000L
        val expiry = externalGraceAfterFailure(now)
        assertEquals(now + EXTERNAL_FLOW_FAILURE_GRACE_MS, expiry)
        // Long enough to cover the stray backgrounding after the
        // failure, far shorter than the picker grace.
        assertTrue(EXTERNAL_FLOW_FAILURE_GRACE_MS in 5_000L..60_000L)
    }
}
