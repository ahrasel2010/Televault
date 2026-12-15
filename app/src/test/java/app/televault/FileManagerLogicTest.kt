package app.televault

import app.televault.core.FileManagerLogic
import app.televault.core.FileManagerLogic.Entry
import app.televault.core.FileManagerLogic.SortMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class FileManagerLogicTest {

    private fun entry(
        name: String,
        dir: Boolean = false,
        size: Long = 0,
        modified: Long = 0,
    ) = Entry(name, "/storage/emulated/0/$name", dir, size, modified)

    // -- sort ---------------------------------------------------------

    @Test
    fun sortPutsFoldersFirstThenName() {
        val sorted = FileManagerLogic.sortEntries(
            listOf(
                entry("b.txt"), entry("Zebra", dir = true),
                entry("a.txt"), entry("apple", dir = true),
            ),
            SortMode.NAME,
        )
        assertEquals(
            listOf("apple", "Zebra", "a.txt", "b.txt"),
            sorted.map { it.name },
        )
    }

    @Test
    fun sortByNewestAndLargestKeepsFoldersFirst() {
        val entries = listOf(
            entry("old-big.bin", size = 900, modified = 100),
            entry("new-small.bin", size = 10, modified = 300),
            entry("folder", dir = true, size = 0, modified = 50),
        )
        assertEquals(
            listOf("folder", "new-small.bin", "old-big.bin"),
            FileManagerLogic.sortEntries(entries, SortMode.NEWEST).map { it.name },
        )
        assertEquals(
            listOf("folder", "old-big.bin", "new-small.bin"),
            FileManagerLogic.sortEntries(entries, SortMode.LARGEST).map { it.name },
        )
        assertEquals(
            listOf("folder", "old-big.bin", "new-small.bin"),
            FileManagerLogic.sortEntries(entries, SortMode.OLDEST).map { it.name },
        )
    }

    // -- hidden + search ----------------------------------------------

    @Test
    fun hiddenEntriesFilteredUnlessShown() {
        val entries = listOf(entry(".thumbnails", dir = true), entry("DCIM", dir = true))
        assertEquals(
            listOf("DCIM"),
            FileManagerLogic.filterEntries(entries, showHidden = false, query = "")
                .map { it.name },
        )
        assertEquals(
            2,
            FileManagerLogic.filterEntries(entries, showHidden = true, query = "").size,
        )
        assertTrue(FileManagerLogic.isHiddenName(".nomedia"))
        assertFalse(FileManagerLogic.isHiddenName("photo.jpg"))
        assertFalse(FileManagerLogic.isHiddenName("."))
    }

    @Test
    fun searchMatchesAllWordsCaseInsensitively() {
        val entries = listOf(entry("IMG_2026 holiday.jpg"), entry("IMG_2025.jpg"))
        assertEquals(
            listOf("IMG_2026 holiday.jpg"),
            FileManagerLogic.filterEntries(entries, true, "img holiday").map { it.name },
        )
        assertEquals(
            2,
            FileManagerLogic.filterEntries(entries, true, "  IMG ").size,
        )
        assertTrue(FileManagerLogic.filterEntries(entries, true, "video").isEmpty())
    }

    // -- uniqueName ----------------------------------------------------

    @Test
    fun uniqueNameAddsCounterBeforeExtension() {
        assertEquals("a.txt", FileManagerLogic.uniqueName(emptySet(), "a.txt"))
        assertEquals(
            "a (1).txt",
            FileManagerLogic.uniqueName(setOf("a.txt"), "a.txt"),
        )
        assertEquals(
            "a (2).txt",
            FileManagerLogic.uniqueName(setOf("a.txt", "a (1).txt"), "a.txt"),
        )
        // Case-insensitive collision (shared storage behaves that way).
        assertEquals(
            "Photo (1).JPG",
            FileManagerLogic.uniqueName(setOf("photo.jpg"), "Photo.JPG"),
        )
        // No extension / leading-dot names get the suffix at the end.
        assertEquals(
            "Download (1)",
            FileManagerLogic.uniqueName(setOf("Download"), "Download"),
        )
        assertEquals(
            ".nomedia (1)",
            FileManagerLogic.uniqueName(setOf(".nomedia"), ".nomedia"),
        )
        assertEquals(
            "archive.tar (1).gz",
            FileManagerLogic.uniqueName(setOf("archive.tar.gz"), "archive.tar.gz"),
        )
    }

    // -- names / mime --------------------------------------------------

    @Test
    fun validNameRules() {
        assertTrue(FileManagerLogic.isValidName("My Folder 2026"))
        assertTrue(FileManagerLogic.isValidName(".hidden"))
        assertFalse(FileManagerLogic.isValidName(""))
        assertFalse(FileManagerLogic.isValidName("   "))
        assertFalse(FileManagerLogic.isValidName("."))
        assertFalse(FileManagerLogic.isValidName(".."))
        assertFalse(FileManagerLogic.isValidName("a/b"))
        assertFalse(FileManagerLogic.isValidName("a\\b"))
        assertFalse(FileManagerLogic.isValidName("a:b"))
        assertFalse(FileManagerLogic.isValidName("x".repeat(256)))
    }

    @Test
    fun mimeTypesForCommonFiles() {
        assertEquals("image/jpeg", FileManagerLogic.mimeTypeFor("IMG_1.JPG"))
        assertEquals("video/mp4", FileManagerLogic.mimeTypeFor("clip.mp4"))
        assertEquals("application/pdf", FileManagerLogic.mimeTypeFor("bill.pdf"))
        assertEquals(
            "application/vnd.android.package-archive",
            FileManagerLogic.mimeTypeFor("app.apk"),
        )
        assertEquals(
            "application/octet-stream",
            FileManagerLogic.mimeTypeFor("data.zzz"),
        )
        assertEquals(
            "application/octet-stream",
            FileManagerLogic.mimeTypeFor("noextension"),
        )
        assertEquals("", FileManagerLogic.extensionOf(".nomedia"))
        assertEquals("gz", FileManagerLogic.extensionOf("a.tar.GZ"))
    }

    // -- sensitive paths ----------------------------------------------

    @Test
    fun sensitivePathsDetected() {
        assertTrue(FileManagerLogic.isSensitivePath("/storage/emulated/0/Android/data"))
        assertTrue(
            FileManagerLogic.isSensitivePath(
                "/storage/emulated/0/Android/data/com.whatsapp/files",
            ),
        )
        assertTrue(FileManagerLogic.isSensitivePath("/storage/emulated/0/Android/obb"))
        assertTrue(
            FileManagerLogic.isSensitivePath(
                "/storage/emulated/0/Android/media/com.whatsapp",
            ),
        )
        assertTrue(FileManagerLogic.isSensitivePath("/storage/emulated/0/Android"))
        assertTrue(FileManagerLogic.isSensitivePath("/storage/emulated/0"))
        assertTrue(FileManagerLogic.isSensitivePath("/storage/1234-ABCD"))
        assertTrue(FileManagerLogic.isSensitivePath("/system"))
        assertTrue(FileManagerLogic.isSensitivePath("/system/app"))
        assertTrue(FileManagerLogic.isSensitivePath("/data/data/app.televault"))
        // Case and trailing slash do not dodge the check.
        assertTrue(FileManagerLogic.isSensitivePath("/storage/emulated/0/android/DATA/"))
    }

    @Test
    fun ordinaryPathsAreNotSensitive() {
        assertFalse(FileManagerLogic.isSensitivePath("/storage/emulated/0/DCIM/Camera"))
        assertFalse(FileManagerLogic.isSensitivePath("/storage/emulated/0/Download"))
        assertFalse(
            FileManagerLogic.isSensitivePath("/storage/emulated/0/Download/Android"),
        )
        assertFalse(
            FileManagerLogic.isSensitivePath("/storage/1234-ABCD/Music/song.mp3"),
        )
        // A folder merely containing the word is fine.
        assertFalse(
            FileManagerLogic.isSensitivePath("/storage/emulated/0/MyAndroid/data"),
        )
    }

    // -- paste safety --------------------------------------------------

    @Test
    fun cannotPasteFolderIntoItselfOrChild() {
        assertFalse(
            FileManagerLogic.canPasteInto(
                "/storage/emulated/0/DCIM",
                "/storage/emulated/0/DCIM",
            ),
        )
        assertFalse(
            FileManagerLogic.canPasteInto(
                "/storage/emulated/0/DCIM",
                "/storage/emulated/0/DCIM/Camera",
            ),
        )
        // Trailing slash / case differences do not dodge it.
        assertFalse(
            FileManagerLogic.canPasteInto(
                "/storage/emulated/0/DCIM/",
                "/storage/emulated/0/dcim/camera",
            ),
        )
    }

    @Test
    fun canPasteIntoSiblingParentAndElsewhere() {
        assertTrue(
            FileManagerLogic.canPasteInto(
                "/storage/emulated/0/DCIM",
                "/storage/emulated/0/Download",
            ),
        )
        // Same parent (copy-here / cut no-op) is decided by the UI.
        assertTrue(
            FileManagerLogic.canPasteInto(
                "/storage/emulated/0/DCIM/Camera",
                "/storage/emulated/0/DCIM",
            ),
        )
        // A name that merely shares a prefix is not "inside".
        assertTrue(
            FileManagerLogic.canPasteInto(
                "/storage/emulated/0/DCIM",
                "/storage/emulated/0/DCIM-backup",
            ),
        )
        assertTrue(
            FileManagerLogic.canPasteInto(
                File("/storage/emulated/0/a.txt"),
                File("/storage/emulated/0/Download"),
            ),
        )
    }

    @Test
    fun normalizePathResolvesDotsAndSlashes() {
        assertEquals("/a/c", FileManagerLogic.normalizePath("/a/b/../c/"))
        assertEquals("/a/b", FileManagerLogic.normalizePath("//a/./b"))
        assertEquals("/a/b", FileManagerLogic.normalizePath("\\a\\b"))
        assertTrue(FileManagerLogic.isSameOrInside("/a/b/c", "/a/b"))
        assertFalse(FileManagerLogic.isSameOrInside("/a/bc", "/a/b"))
    }

    // -- size formatting ----------------------------------------------

    @Test
    fun formatSizeValues() {
        assertEquals("0 B", FileManagerLogic.formatSize(0))
        assertEquals("512 B", FileManagerLogic.formatSize(512))
        assertEquals("1.0 KB", FileManagerLogic.formatSize(1024))
        assertEquals("1.5 MB", FileManagerLogic.formatSize(1_572_864))
        assertEquals("2.0 GB", FileManagerLogic.formatSize(2_147_483_648L))
    }
}
