package app.televault

import app.televault.core.MediaKind
import app.televault.core.FileMeta
import app.televault.core.PartMeta
import app.televault.core.Phase3Logic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class Phase3LogicTest {

    private fun matches(
        query: Phase3Logic.SearchQuery,
        name: String = "IMG_2026.jpg",
        folder: String = "Camera (Photos)",
        mime: String = "image/jpeg",
        epoch: Long = 1_700_000_000,
        size: Long = 2_000_000,
        chatId: Long = 42,
    ) = Phase3Logic.matchesSearch(name, folder, mime, epoch, size, chatId, query)

    @Test
    fun searchMatchesAllWordsInNameOrFolder() {
        assertTrue(matches(Phase3Logic.SearchQuery(text = "img camera")))
        assertTrue(matches(Phase3Logic.SearchQuery(text = "IMG_2026")))
        assertFalse(matches(Phase3Logic.SearchQuery(text = "img whatsapp")))
        assertTrue(matches(Phase3Logic.SearchQuery(text = "")))
    }

    @Test
    fun searchFiltersFolderKindDateSize() {
        assertFalse(matches(Phase3Logic.SearchQuery(folderChatId = 7)))
        assertTrue(matches(Phase3Logic.SearchQuery(folderChatId = 42)))
        assertFalse(matches(Phase3Logic.SearchQuery(kind = MediaKind.Video)))
        assertTrue(matches(Phase3Logic.SearchQuery(kind = MediaKind.Photo)))
        assertFalse(matches(Phase3Logic.SearchQuery(fromEpochSeconds = 1_800_000_000)))
        assertFalse(matches(Phase3Logic.SearchQuery(toEpochSeconds = 1_600_000_000)))
        assertFalse(matches(Phase3Logic.SearchQuery(minSizeBytes = 3_000_000)))
        assertFalse(matches(Phase3Logic.SearchQuery(maxSizeBytes = 1_000_000)))
        assertTrue(
            matches(
                Phase3Logic.SearchQuery(
                    minSizeBytes = 1_000_000, maxSizeBytes = 3_000_000,
                ),
            ),
        )
    }

    @Test
    fun dashboardGbFormatting() {
        assertEquals("0.00 GB", Phase3Logic.formatGb(0))
        assertEquals("1.50 GB", Phase3Logic.formatGb(1_500_000_000))
        assertEquals("250 GB", Phase3Logic.formatGb(250_000_000_000))
        assertEquals("0 GB", Phase3Logic.formatGb(-5))
    }

    @Test
    fun kindTotalsSeparatePhotosVideosFiles() {
        val totals = Phase3Logic.kindTotals(
            listOf(
                Triple("image/jpeg", "a.jpg", 100L),
                Triple("video/mp4", "b.mp4", 300L),
                Triple("application/pdf", "c.pdf", 50L),
                Triple("image/png", "d.png", 200L),
            ),
        )
        assertEquals(2, totals[MediaKind.Photo]?.count)
        assertEquals(300L, totals[MediaKind.Photo]?.bytes)
        assertEquals(300L, totals[MediaKind.Video]?.bytes)
        assertEquals(50L, totals[MediaKind.File]?.bytes)
    }

    @Test
    fun trashRetentionThirtyDays() {
        val trashed = 1_000_000_000_000L
        val day = 24L * 60 * 60 * 1000
        assertEquals(30, Phase3Logic.trashDaysLeft(trashed, trashed))
        assertEquals(29, Phase3Logic.trashDaysLeft(trashed, trashed + day))
        assertEquals(1, Phase3Logic.trashDaysLeft(trashed, trashed + 29 * day))
        assertEquals(0, Phase3Logic.trashDaysLeft(trashed, trashed + 30 * day))
        assertFalse(Phase3Logic.trashExpired(trashed, trashed + 29 * day))
        assertTrue(Phase3Logic.trashExpired(trashed, trashed + 30 * day))
        assertFalse(Phase3Logic.trashExpired(0, trashed + 365 * day))
    }

    @Test
    fun trashDaysLabelWording() {
        val trashed = 1_000_000_000_000L
        val day = 24L * 60 * 60 * 1000
        assertEquals("30 days left", Phase3Logic.trashDaysLabel(trashed, trashed))
        assertEquals("1 day left", Phase3Logic.trashDaysLabel(trashed, trashed + 29 * day))
        assertEquals("Deleting soon", Phase3Logic.trashDaysLabel(trashed, trashed + 30 * day))
    }

    @Test
    fun dangerousPathsFlagged() {
        assertTrue(Phase3Logic.isDangerousPath("/storage/emulated/0"))
        assertTrue(Phase3Logic.isDangerousPath("/storage/emulated/0/Android/data/com.x"))
        assertTrue(Phase3Logic.isDangerousPath("/storage/emulated/0/Android/obb"))
        assertFalse(Phase3Logic.isDangerousPath("/storage/emulated/0/DCIM/Camera"))
        assertFalse(Phase3Logic.isDangerousPath("/storage/emulated/0/Download/a.pdf"))
    }

    @Test
    fun localEntriesFoldersFirst() {
        val dir = java.nio.file.Files.createTempDirectory("phase3-test").toFile()
        try {
            val fileB = File(dir, "b.txt").apply { writeText("x") }
            val folderA = File(dir, "aFolder").apply { mkdirs() }
            val fileA = File(dir, "a.txt").apply { writeText("x") }
            val sorted = Phase3Logic.sortLocalEntries(listOf(fileB, fileA, folderA))
            assertEquals(listOf(folderA, fileA, fileB), sorted)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun uniqueNameAvoidsCollisions() {
        assertEquals("a.txt", Phase3Logic.uniqueName(emptySet(), "a.txt"))
        assertEquals(
            "a (1).txt",
            Phase3Logic.uniqueName(setOf("a.txt"), "a.txt"),
        )
        assertEquals(
            "a (2).txt",
            Phase3Logic.uniqueName(setOf("a.txt", "a (1).txt"), "a.txt"),
        )
        assertEquals(
            "README (1)",
            Phase3Logic.uniqueName(setOf("README"), "README"),
        )
    }

    @Test
    fun accountDirectoryNamesAreSafe() {
        assertEquals("tdlib-slot1", Phase3Logic.accountDirName("slot1"))
        assertEquals("tdlib-slot2-files", Phase3Logic.accountFilesDirName("slot2"))
        // A hostile stored value can never escape filesDir.
        assertEquals("tdlib-etc", Phase3Logic.accountDirName("../../etc"))
        assertEquals("tdlib-main", Phase3Logic.accountDirName(""))
        assertEquals("slot2", Phase3Logic.nextSlotId(listOf("slot1")))
        assertEquals("slot4", Phase3Logic.nextSlotId(listOf("slot1", "slot2", "slot3")))
        assertEquals("slot3", Phase3Logic.nextSlotId(listOf("slot1", "slot2", "slot4")))
    }

    @Test
    fun trashCaptionMarkerRoundTrips() {
        val sha = "a".repeat(64)
        val meta = FileMeta(
            "photo.jpg", 1234, sha, 1700000000, "image/jpeg",
            trashedAtMs = 1700000000000,
        )
        val decoded = FileMeta.decodeCaption(meta.encodeCaption())
        assertEquals(1700000000000, decoded?.trashedAtMs)
        // Live files carry no marker; old captions decode as live.
        val live = FileMeta("photo.jpg", 1234, sha, 1700000000, "image/jpeg")
        assertEquals(0L, FileMeta.decodeCaption(live.encodeCaption())?.trashedAtMs)
        val part = PartMeta(
            groupSha256 = sha, partIndex = 1, totalParts = 2,
            name = "big.bin", totalSizeBytes = 10, sha256 = sha,
            partSha256 = sha, partSizeBytes = 5,
            epochSeconds = 1700000000,
            mimeType = "application/octet-stream",
            trashedAtMs = 1700000000000,
        )
        assertEquals(
            1700000000000,
            PartMeta.decodeCaption(part.encodeCaption())?.trashedAtMs,
        )
    }
}
