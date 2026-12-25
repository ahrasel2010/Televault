package app.televault

import app.televault.core.MediaKind
import app.televault.core.RestoreDestination
import app.televault.core.RestoreLogic
import app.televault.core.RestorePhase
import app.televault.core.RestoreState
import app.televault.core.TransferLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RestoreLogicTest {

    @Test
    fun galleryIsDefaultDestination() {
        assertEquals(
            RestoreDestination.Gallery,
            RestoreState(RestorePhase.Scanning, "").destination,
        )
    }

    @Test
    fun relativeDirsKeepFolderAndSubfolder() {
        assertEquals(
            "Pictures/TeleVault/Camera",
            RestoreLogic.relativeDirFor(MediaKind.Photo, "Camera", ""),
        )
        assertEquals(
            "Movies/TeleVault/Trip/sub",
            RestoreLogic.relativeDirFor(MediaKind.Video, "Trip", "sub"),
        )
        assertEquals(
            "Download/TeleVault/Docs/a/b",
            RestoreLogic.relativeDirFor(MediaKind.File, "Docs", "a/b"),
        )
        // Path traversal in a stored relative path cannot escape.
        assertEquals(
            "Pictures/TeleVault/Camera/x",
            RestoreLogic.relativeDirFor(
                MediaKind.Photo, "Camera", "../x",
            ),
        )
    }

    @Test
    fun sanitizeKeepsRealNames() {
        assertEquals(
            "20240622_171210.jpg",
            RestoreLogic.sanitizeSegment("20240622_171210.jpg"),
        )
        assertEquals(
            "a_b_c",
            RestoreLogic.sanitizeSegment("a/b:c"),
        )
    }

    @Test
    fun mimeFallsBackToExtension() {
        assertEquals(
            "image/heic",
            RestoreLogic.mimeFor("IMG.HEIC", "application/octet-stream"),
        )
        assertEquals(
            "video/mp4",
            RestoreLogic.mimeFor("v.mp4", ""),
        )
        assertEquals(
            "image/jpeg",
            RestoreLogic.mimeFor("x.bin", "image/jpeg"),
        )
    }

    @Test
    fun offlineMembershipCoversRestoredDownloads() {
        assertTrue(RestoreLogic.isOfflineAvailable(true, null))
        assertTrue(
            RestoreLogic.isOfflineAvailable(false, "/data/x.jpg"),
        )
        assertFalse(RestoreLogic.isOfflineAvailable(false, null))
        assertFalse(RestoreLogic.isOfflineAvailable(false, ""))
    }

    @Test
    fun summaryNamesCountsAndFolders() {
        val text = RestoreLogic.summary(
            cancelled = false,
            destination = RestoreDestination.Gallery,
            total = 3063, saved = 3000, skipped = 51, failed = 12,
            scanFailures = 0,
        )
        assertTrue(text.contains("3000"))
        assertTrue(text.contains("51 already there"))
        assertTrue(text.contains("12 failed"))
        assertTrue(text.contains("Pictures/TeleVault"))
        assertTrue(text.contains("Download/TeleVault"))
        val cancelled = RestoreLogic.summary(
            cancelled = true,
            destination = RestoreDestination.AppOffline,
            total = 10, saved = 4, skipped = 1, failed = 1,
            scanFailures = 0,
        )
        assertTrue(cancelled.contains("cancelled"))
        assertTrue(cancelled.contains("Offline files"))
    }

    @Test
    fun progressFractionCountsHandled() {
        val state = RestoreState(
            phase = RestorePhase.Downloading,
            message = "",
            totalFiles = 200, doneFiles = 40,
            skippedFiles = 10, failedFiles = 0,
        )
        assertEquals(50, state.handledFiles)
        assertEquals(25, state.percent)
        assertTrue(state.isRunning)
        assertFalse(
            RestoreState(RestorePhase.Finished, "").isRunning,
        )
    }

    @Test
    fun bannerOwnershipClearsOnlyOwnJob() {
        // 1.0.13: the Restore banner stayed up after "Restore
        // complete" because no one cleared it. Each job clears
        // only its own banner, never another job's live one.
        assertEquals(
            TransferLogic.BannerOwner.Restore,
            TransferLogic.bannerOwnerOf("Restore download"),
        )
        assertEquals(
            TransferLogic.BannerOwner.OfflineSync,
            TransferLogic.bannerOwnerOf("For offline use (2 of 5)"),
        )
        assertEquals(
            TransferLogic.BannerOwner.OfflineSync,
            TransferLogic.bannerOwnerOf("For offline use"),
        )
        assertEquals(
            TransferLogic.BannerOwner.FolderOffline,
            TransferLogic.bannerOwnerOf(
                "Folder 'Camera' for offline use (1 of 9)",
            ),
        )
        assertEquals(
            TransferLogic.BannerOwner.Other,
            TransferLogic.bannerOwnerOf("Opening file"),
        )
        assertTrue(
            TransferLogic.shouldClearBanner(
                "Restore download",
                TransferLogic.BannerOwner.Restore,
            ),
        )
        assertFalse(
            TransferLogic.shouldClearBanner(
                "For offline use (2 of 5)",
                TransferLogic.BannerOwner.Restore,
            ),
        )
        assertFalse(
            TransferLogic.shouldClearBanner(
                null, TransferLogic.BannerOwner.Restore,
            ),
        )
    }
}
