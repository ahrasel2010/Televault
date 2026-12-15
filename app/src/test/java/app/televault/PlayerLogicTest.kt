package app.televault

import app.televault.core.PlayerLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerLogicTest {

    @Test
    fun aspectRatioDefaultsAndRotation() {
        assertEquals(16f / 9f, PlayerLogic.aspectRatio(0, 0, 0), 0.001f)
        assertEquals(16f / 9f, PlayerLogic.aspectRatio(1920, 1080, 0), 0.001f)
        // Portrait phone video stored landscape + rotation flag.
        assertEquals(0.5625f, PlayerLogic.aspectRatio(1920, 1080, 90), 0.001f)
        // Extreme ratios are clamped so dialog buttons stay visible.
        assertEquals(2.4f, PlayerLogic.aspectRatio(4000, 500, 0), 0.001f)
        assertEquals(0.5f, PlayerLogic.aspectRatio(500, 4000, 0), 0.001f)
    }

    @Test
    fun blackScreenDetection() {
        assertFalse(PlayerLogic.isBlackScreen(false, false, 60_000))
        assertFalse(PlayerLogic.isBlackScreen(true, true, 60_000))
        assertFalse(PlayerLogic.isBlackScreen(true, false, 1_000))
        assertTrue(PlayerLogic.isBlackScreen(true, false, 20_000))
    }

    @Test
    fun codecSummaryWording() {
        assertEquals(
            "HEVC • 3840×2160 • 30 fps • 14 Mbps",
            PlayerLogic.codecSummary("video/hevc", 3840, 2160, 30f, 14_000_000),
        )
        assertEquals(
            "H.264 • 1920×1080",
            PlayerLogic.codecSummary("video/avc", 1920, 1080, -1f, -1),
        )
        assertEquals("unknown codec", PlayerLogic.codecSummary(null, 0, 0, 0f, 0))
    }
}
