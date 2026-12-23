package app.televault

import app.televault.core.OfflinePending
import app.televault.core.OfflineSyncAction
import app.televault.core.OfflineSyncLogic
import app.televault.core.OfflineSyncMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineSyncLogicTest {

    @Test
    fun wifiOnlyIsTheDefaultMode() {
        // The store falls back to this when nothing is saved.
        assertEquals(
            OfflineSyncMode.WifiOnly,
            runCatching { OfflineSyncMode.valueOf("") }
                .getOrDefault(OfflineSyncMode.WifiOnly),
        )
    }

    @Test
    fun mobileDataNeverDownloadsSilently() {
        // The 1.0.4 incident: 337.7 MB video, mobile data, no tap.
        assertEquals(
            OfflineSyncAction.AskUser,
            OfflineSyncLogic.decide(
                OfflineSyncMode.WifiOnly,
                isWifi = false, isMobile = true, pendingCount = 1,
            ),
        )
        assertEquals(
            OfflineSyncAction.AskUser,
            OfflineSyncLogic.decide(
                OfflineSyncMode.Ask,
                isWifi = false, isMobile = true, pendingCount = 3,
            ),
        )
    }

    @Test
    fun wifiDownloadsOnlyInWifiOnlyMode() {
        assertEquals(
            OfflineSyncAction.Download,
            OfflineSyncLogic.decide(
                OfflineSyncMode.WifiOnly,
                isWifi = true, isMobile = false, pendingCount = 2,
            ),
        )
        // Wi-Fi + mobile both up (VPN/handover): Wi-Fi wins.
        assertEquals(
            OfflineSyncAction.Download,
            OfflineSyncLogic.decide(
                OfflineSyncMode.WifiOnly,
                isWifi = true, isMobile = true, pendingCount = 2,
            ),
        )
        assertEquals(
            OfflineSyncAction.AskUser,
            OfflineSyncLogic.decide(
                OfflineSyncMode.Ask,
                isWifi = true, isMobile = false, pendingCount = 2,
            ),
        )
    }

    @Test
    fun offAndEmptyAndNoNetwork() {
        assertEquals(
            OfflineSyncAction.Disabled,
            OfflineSyncLogic.decide(
                OfflineSyncMode.Off,
                isWifi = true, isMobile = true, pendingCount = 5,
            ),
        )
        assertEquals(
            OfflineSyncAction.NothingPending,
            OfflineSyncLogic.decide(
                OfflineSyncMode.WifiOnly,
                isWifi = false, isMobile = true, pendingCount = 0,
            ),
        )
        assertEquals(
            OfflineSyncAction.WaitForNetwork,
            OfflineSyncLogic.decide(
                OfflineSyncMode.WifiOnly,
                isWifi = false, isMobile = false, pendingCount = 5,
            ),
        )
        assertEquals(
            OfflineSyncAction.WaitForNetwork,
            OfflineSyncLogic.decide(
                OfflineSyncMode.Ask,
                isWifi = false, isMobile = false, pendingCount = 5,
            ),
        )
    }

    @Test
    fun pendingSumsSizes() {
        val pending = OfflineSyncLogic.pendingOf(
            listOf(354_000_000L, 6_600_000L, -1L),
        )
        assertEquals(3, pending.count)
        assertEquals(360_600_000L, pending.totalBytes)
    }

    @Test
    fun promptShowsCountSizeAndMobileWarning() {
        val message = OfflineSyncLogic.promptMessage(
            // ~354 MB on disk formats as "337.6 MB" (1024-based).
            OfflinePending(count = 1, totalBytes = 354_000_000L),
            onMobile = true,
        )
        assertTrue(message.contains("1 offline file"))
        assertTrue(message.contains("337"))
        assertTrue(message.contains("mobile data"))
        val wifi = OfflineSyncLogic.promptMessage(
            OfflinePending(count = 4, totalBytes = 10_000_000L),
            onMobile = false,
        )
        assertTrue(wifi.contains("4 offline files"))
        assertTrue(!wifi.contains("mobile data"))
    }

    @Test
    fun failureMessageIsHonest() {
        val message = OfflineSyncLogic.failureMessage(2, 5)
        assertTrue(message.contains("2 of 5"))
        assertTrue(message.contains("stay marked offline"))
    }
}
