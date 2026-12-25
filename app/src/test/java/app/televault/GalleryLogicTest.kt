package app.televault

import app.televault.core.FileMeta
import app.televault.core.GalleryLogic
import app.televault.core.MediaKind
import app.televault.core.mediaKindOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 0.2.1 phone test: a new video showed "Uploaded and sent" but never
 * appeared in Videos, even after rescan, and the old video vanished
 * until rescan. These tests pin the classification, caption
 * round-trip, gallery filter and scan-replace rules behind the fix.
 */
class VideoClassificationTest {

    @Test
    fun mp4WithVideoMimeIsVideo() {
        assertEquals(
            MediaKind.Video,
            mediaKindOf("video/mp4", "VID-20261215-WA0357.mp4"),
        )
    }

    @Test
    fun mp4WithGenericMimeIsStillVideo() {
        assertEquals(
            MediaKind.Video,
            mediaKindOf("application/octet-stream", "VID-20261215-WA0357.mp4"),
        )
        assertEquals(MediaKind.Video, mediaKindOf("", "movie.MKV"))
        assertEquals(MediaKind.Video, mediaKindOf("", "clip.m4v"))
    }

    @Test
    fun photosAndFilesStaySeparate() {
        assertEquals(MediaKind.Photo, mediaKindOf("image/jpeg", "a.bin"))
        assertEquals(MediaKind.Photo, mediaKindOf("", "IMG_0001.JPG"))
        assertEquals(MediaKind.File, mediaKindOf("application/pdf", "doc.pdf"))
        assertEquals(MediaKind.File, mediaKindOf("", "archive.zip"))
    }
}

class VideoCaptionRoundTripTest {

    @Test
    fun videoCaptionWithDurationRoundTrips() {
        val meta = FileMeta(
            name = "VID-20261215-WA0357.mp4",
            sizeBytes = 1_258_291L,
            sha256 = "c".repeat(64),
            epochSeconds = 1_767_000_000L,
            mimeType = "video/mp4",
            durationSeconds = 37,
        )
        val decoded = FileMeta.decodeCaption(meta.encodeCaption())
        assertEquals(meta, decoded)
        assertEquals(
            MediaKind.Video,
            mediaKindOf(decoded!!.mimeType, decoded.name),
        )
    }

    @Test
    fun videoCaptionWithRelativePathRoundTrips() {
        val meta = FileMeta(
            name = "VID-20261215-WA0357.mp4",
            sizeBytes = 68_400_000L,
            sha256 = "d".repeat(64),
            epochSeconds = 1_767_000_000L,
            mimeType = "video/mp4",
            durationSeconds = 125,
            relativePath = "WhatsApp Business/Video",
        )
        assertEquals(meta, FileMeta.decodeCaption(meta.encodeCaption()))
    }
}

class GalleryFilterTest {

    private data class Item(val chatId: Long, val name: String, val mime: String)

    private val items = listOf(
        Item(1, "VID-20261215-WA0357.mp4", "video/mp4"),
        Item(2, "20240622_164234.mp4", "application/octet-stream"),
        Item(1, "photo.jpg", "image/jpeg"),
        Item(2, "doc.pdf", "application/pdf"),
    )

    private fun visible(folder: Long?, kind: MediaKind) = GalleryLogic.visible(
        items, folder, kind,
        chatIdOf = { it.chatId },
        nameOf = { it.name },
        mimeOf = { it.mime },
    )

    @Test
    fun allFoldersVideosShowsEveryVideo() {
        val videos = visible(null, MediaKind.Video)
        assertEquals(2, videos.size)
        assertTrue(videos.any { it.name == "VID-20261215-WA0357.mp4" })
        assertTrue(videos.any { it.name == "20240622_164234.mp4" })
    }

    @Test
    fun folderFilterNarrowsToThatFolder() {
        val videos = visible(1, MediaKind.Video)
        assertEquals(listOf("VID-20261215-WA0357.mp4"), videos.map { it.name })
    }

    @Test
    fun kindsNeverMix() {
        assertEquals(1, visible(null, MediaKind.Photo).size)
        assertEquals(1, visible(null, MediaKind.File).size)
    }
}

class ScanReplaceGuardTest {

    @Test
    fun emptyScanNeverWipesExistingIndex() {
        assertFalse(GalleryLogic.shouldReplaceIndex(existingCount = 5, foundCount = 0))
        assertFalse(GalleryLogic.shouldReplaceIndex(existingCount = 1, foundCount = 0))
    }

    @Test
    fun scanNeverShrinksExistingIndex() {
        // 0.5.8: history can return incomplete (1 file per folder
        // while thousands exist); scans merge, never replace a
        // non-empty index — not even with a larger found set,
        // which could still be missing older rows.
        assertFalse(GalleryLogic.shouldReplaceIndex(existingCount = 5, foundCount = 5))
        assertFalse(GalleryLogic.shouldReplaceIndex(existingCount = 186, foundCount = 1))
        assertFalse(GalleryLogic.shouldReplaceIndex(existingCount = 5, foundCount = 300))
        assertTrue(GalleryLogic.shouldReplaceIndex(existingCount = 0, foundCount = 0))
        assertTrue(GalleryLogic.shouldReplaceIndex(existingCount = 0, foundCount = 2))
    }
}

class FolderPickerLogicTest {

    @Test
    fun hiddenFoldersAreHidden() {
        assertTrue(GalleryLogic.isHiddenFolder(".thumbnails"))
        assertTrue(GalleryLogic.isHiddenFolder(".android_secure"))
        assertFalse(GalleryLogic.isHiddenFolder("DCIM"))
    }

    @Test
    fun knownFoldersComeFirstHiddenExcluded() {
        val root = File("/storage/emulated/0")
        val dirs = listOf(
            File(root, "Zeta"),
            File(root, ".hidden"),
            File(root, "Download"),
            File(root, "Android"),
            File(root, "DCIM"),
            File(root, "Pictures"),
            File(root, "Movies"),
        )
        val sorted = GalleryLogic.sortPickerFolders(dirs).map { it.name }
        assertEquals(
            listOf("DCIM", "Pictures", "Movies", "Download", "Android", "Zeta"),
            sorted,
        )
    }

    @Test
    fun storageRootIsDetected() {
        val root = File("/storage/emulated/0")
        assertTrue(GalleryLogic.isStorageRoot(File("/storage/emulated/0"), root))
        assertFalse(GalleryLogic.isStorageRoot(File(root, "DCIM"), root))
    }

    @Test
    fun largeFolderNeedsConfirmation() {
        assertFalse(GalleryLogic.needsLargeFolderConfirmation(200))
        assertTrue(GalleryLogic.needsLargeFolderConfirmation(201))
        assertTrue(GalleryLogic.needsLargeFolderConfirmation(10_017))
    }
}

class KnownFolderOptInTest {

    @Test
    fun newFolderStaysOffUntilTicked() {
        val known = setOf("ext|1|Photo")
        // Brand-new folder not in known list: not selected.
        assertFalse(
            app.televault.core.BackupLogic.isSourceFolderSelected(
                "ext|2|Photo", emptySet(), known,
            ),
        )
        // Known and not excluded: selected.
        assertTrue(
            app.televault.core.BackupLogic.isSourceFolderSelected(
                "ext|1|Photo", emptySet(), known,
            ),
        )
        // Known but unticked: not selected.
        assertFalse(
            app.televault.core.BackupLogic.isSourceFolderSelected(
                "ext|1|Photo", setOf("ext|1|Photo"), known,
            ),
        )
        // Before initialisation (null): everything selected.
        assertTrue(
            app.televault.core.BackupLogic.isSourceFolderSelected(
                "ext|9|Video", emptySet(), null,
            ),
        )
    }

    @Test
    fun userFoldersWithResourceLikeNamesStillBackUp() {
        fun photo(path: String, bucket: String) =
            app.televault.core.BackupLogic.shouldBackUp(
                path, bucket, MediaKind.Photo, 50_000,
            )
        // Real user folders that merely start with a resource name.
        assertTrue(photo("Pictures/raw-photos-2024/", "raw-photos-2024"))
        assertTrue(photo("Pictures/layout-ideas/", "layout-ideas"))
        // Leaked Android resource dirs stay excluded.
        assertFalse(photo("Pictures/drawable-hdpi-v4/", "drawable-hdpi-v4"))
        assertFalse(photo("res/values-v21/", "values-v21"))
        assertFalse(photo("res/layout-land/", "layout-land"))
        assertFalse(photo("res/raw/", "raw"))
    }
}

class CaptionLimitRegressionTest {
    @Test
    fun deepRelativePathCaptionStillFits() {
        val meta = FileMeta(
            name = "ভিডিও ফাইল.mp4",
            sizeBytes = 123L,
            sha256 = "e".repeat(64),
            epochSeconds = 1_767_000_000L,
            mimeType = "video/mp4",
            durationSeconds = 10,
            relativePath = "খুব/গভীর/ফোল্ডার/".repeat(60),
        )
        val caption = meta.encodeCaption()
        assertTrue(caption.length <= FileMeta.CAPTION_LIMIT)
        val decoded = FileMeta.decodeCaption(caption)
        assertEquals(meta.sha256, decoded?.sha256)
        assertEquals(meta.sizeBytes, decoded?.sizeBytes)
    }

    @Test
    fun registryDecodeSkipsCorruptEntries() {
        val text = "TVREG1 {\"folders\":[" +
            "{\"chatId\":0,\"name\":\"bad\",\"createdAt\":1}," +
            "{\"chatId\":-1001,\"name\":\"Camera\",\"createdAt\":2}," +
            "{\"chatId\":-1001,\"name\":\"Camera again\",\"createdAt\":3}," +
            "{\"chatId\":-1002,\"name\":\"\",\"createdAt\":4}]}"
        val folders = app.televault.core.Registry.decode(text)
        assertEquals(1, folders?.size)
        assertEquals("Camera", folders?.first()?.name)
    }
}

class AutoRefreshLogicTest {
    private fun decide(
        nowMs: Long = 1_000_000L,
        lastMs: Long = 0L,
        fresh: Boolean = true,
        running: Boolean = false,
    ) = GalleryLogic.shouldAutoRefresh(nowMs, lastMs, fresh, running)

    @Test
    fun firstForegroundRefreshes() {
        assertTrue(decide())
    }

    @Test
    fun staleIndexRetriesSooner() {
        // Offline login / failed scan: retry after the short stale
        // gap so the index heals, but not on every resume — a
        // permanently failing folder must not rescan constantly.
        assertFalse(decide(lastMs = 999_000L, fresh = false))
        assertTrue(
            decide(
                lastMs = 1_000_000L -
                    GalleryLogic.AUTO_REFRESH_STALE_RETRY_MS,
                fresh = false,
            ),
        )
    }

    @Test
    fun freshIndexThrottled() {
        // Picker / permission-dialog resumes must not rescan.
        assertFalse(decide(lastMs = 999_000L))
        assertFalse(
            decide(
                lastMs = 1_000_000L -
                    GalleryLogic.AUTO_REFRESH_MIN_INTERVAL_MS + 1,
            ),
        )
        assertTrue(
            decide(
                lastMs = 1_000_000L -
                    GalleryLogic.AUTO_REFRESH_MIN_INTERVAL_MS,
            ),
        )
    }

    @Test
    fun neverDuplicates() {
        assertFalse(decide(running = true))
        assertFalse(decide(fresh = false, running = true))
    }

    @Test
    fun forcedForegroundAlwaysRefreshes() {
        // 0.5.7: cold start / real return from background /
        // login force the scan even inside the throttle window
        // with a fresh-flagged index — the silent throttle skip
        // is what made auto refresh look dead for three builds.
        assertTrue(
            GalleryLogic.shouldAutoRefresh(
                nowMs = 1_000_000L,
                lastAutoRefreshMs = 999_999L,
                indexFresh = true,
                alreadyRunning = false,
                force = true,
            ),
        )
        // Force never duplicates a running scan.
        assertFalse(
            GalleryLogic.shouldAutoRefresh(
                nowMs = 1_000_000L,
                lastAutoRefreshMs = 999_999L,
                indexFresh = true,
                alreadyRunning = true,
                force = true,
            ),
        )
    }

    @Test
    fun autoScanIsIncrementalWhenIndexed() {
        // 1.0.1: cold start must not re-walk 3000 files of
        // history; only the tail newer than the index is read.
        assertEquals(
            GalleryLogic.FolderScanMode.INCREMENTAL,
            GalleryLogic.folderScanMode(
                manualFull = false,
                knownNewestMessageId = 5000L,
                indexedFiles = 3064,
            ),
        )
        // First scan / empty index / manual rescan stay full.
        assertEquals(
            GalleryLogic.FolderScanMode.FULL,
            GalleryLogic.folderScanMode(false, 0L, 0),
        )
        assertEquals(
            GalleryLogic.FolderScanMode.FULL,
            GalleryLogic.folderScanMode(false, 5000L, 0),
        )
        assertEquals(
            GalleryLogic.FolderScanMode.FULL,
            GalleryLogic.folderScanMode(true, 5000L, 3064),
        )
    }

    @Test
    fun incrementalWalkStopsAtKnownBoundary() {
        assertTrue(
            GalleryLogic.incrementalBoundaryReached(
                listOf(5010L, 5005L, 5000L), 5000L,
            ),
        )
        assertFalse(
            GalleryLogic.incrementalBoundaryReached(
                listOf(5010L, 5005L), 5000L,
            ),
        )
        assertFalse(
            GalleryLogic.incrementalBoundaryReached(
                listOf(10L), 0L,
            ),
        )
    }

    @Test
    fun firstOpenNeverThrottled() {
        // 0.5.4: first open in a process (no scan yet) always
        // refreshes, fresh flag or not; busy transfer/backup is
        // handled by the pending queue, not by dropping here.
        assertTrue(decide(lastMs = 0L, fresh = true))
        assertTrue(decide(lastMs = 0L, fresh = false))
    }

    @Test
    fun refreshDefersWhileBackupOrTransferRuns() {
        // Screenshot case: manual backup uploading, index 4416.
        assertTrue(
            GalleryLogic.refreshDeferredForTransfer(
                backupRunning = true, backupPaused = false,
                transferActive = true,
            ),
        )
        assertTrue(
            GalleryLogic.refreshDeferredForTransfer(
                backupRunning = false, backupPaused = false,
                transferActive = true,
            ),
        )
        // Paused work must not block refresh for days.
        assertFalse(
            GalleryLogic.refreshDeferredForTransfer(
                backupRunning = true, backupPaused = true,
                transferActive = false,
            ),
        )
        assertFalse(
            GalleryLogic.refreshDeferredForTransfer(
                backupRunning = false, backupPaused = false,
                transferActive = false,
            ),
        )
        assertTrue(
            GalleryLogic.REFRESH_DEFERRED_STATUS
                .startsWith("Refresh queued"),
        )
    }

    @Test
    fun refreshIncompleteNamesReasonAndRetry() {
        val timedOut = GalleryLogic.refreshIncompleteStatus("timed out")
        assertTrue(timedOut.startsWith("Refresh incomplete (timed out)"))
        assertTrue(timedOut.contains("Tap to retry"))
        val plain = GalleryLogic.refreshIncompleteStatus(null)
        assertTrue(plain.startsWith("Refresh incomplete"))
        assertTrue(plain.contains("Tap to retry"))
    }
}

/** 1.0.9: Offline files All/Images/Videos/Documents sections. */
class OfflineSectionLogicTest {

    private data class Item(val name: String, val mime: String)

    private val items = listOf(
        Item("a.jpg", "image/jpeg"),
        Item("b.mp4", "video/mp4"),
        Item("c.pdf", "application/pdf"),
        Item("d.png", ""),
        Item("e.mkv", "application/octet-stream"),
        Item("f.docx", ""),
    )

    @Test
    fun sectionsKeepKindsApartAndAllMixes() {
        fun names(section: GalleryLogic.OfflineSection) =
            GalleryLogic.offlineSection(
                items, section, { it.name }, { it.mime },
            ).map { it.name }
        assertEquals(
            listOf("a.jpg", "b.mp4", "c.pdf", "d.png", "e.mkv", "f.docx"),
            names(GalleryLogic.OfflineSection.All),
        )
        assertEquals(
            listOf("a.jpg", "d.png"),
            names(GalleryLogic.OfflineSection.Images),
        )
        assertEquals(
            listOf("b.mp4", "e.mkv"),
            names(GalleryLogic.OfflineSection.Videos),
        )
        assertEquals(
            listOf("c.pdf", "f.docx"),
            names(GalleryLogic.OfflineSection.Documents),
        )
    }

    @Test
    fun sectionCountsMatchTabs() {
        val counts = GalleryLogic.offlineSectionCounts(
            items, { it.name }, { it.mime },
        )
        assertEquals(6, counts[GalleryLogic.OfflineSection.All])
        assertEquals(2, counts[GalleryLogic.OfflineSection.Images])
        assertEquals(2, counts[GalleryLogic.OfflineSection.Videos])
        assertEquals(2, counts[GalleryLogic.OfflineSection.Documents])
        val empty = GalleryLogic.offlineSectionCounts(
            emptyList<Item>(), { it.name }, { it.mime },
        )
        assertTrue(empty.values.all { it == 0 })
    }

    @Test
    fun cloudBackReturnsToOriginNotAllFolders() {
        // Folders grid entry: Back returns to the grid.
        assertEquals(
            GalleryLogic.CloudBackAction.ReturnToOrigin,
            GalleryLogic.cloudBackAction(false, 42L, 5),
        )
        // Dashboard kind jump (no folder): still returns.
        assertEquals(
            GalleryLogic.CloudBackAction.ReturnToOrigin,
            GalleryLogic.cloudBackAction(false, null, 7),
        )
        // Chip-picked folder inside Cloud: Back shows All.
        assertEquals(
            GalleryLogic.CloudBackAction.ShowAllFolders,
            GalleryLogic.cloudBackAction(false, 42L, null),
        )
        // Plain All view: Back leaves Cloud.
        assertEquals(
            GalleryLogic.CloudBackAction.LeaveCloud,
            GalleryLogic.cloudBackAction(false, null, null),
        )
        // Selection closes before any navigation.
        assertEquals(
            GalleryLogic.CloudBackAction.ClearSelection,
            GalleryLogic.cloudBackAction(true, 42L, 5),
        )
    }
}
