package app.televault

import app.televault.ui.FmSafety
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class UiFileSafetyTest {

    @Test
    fun sanitizeStripsPathsAndTraversal() {
        assertEquals("passwd", FmSafety.sanitizeFileName("../../etc/passwd"))
        assertEquals("file", FmSafety.sanitizeFileName(".."))
        assertEquals("file", FmSafety.sanitizeFileName("/"))
        assertEquals("file", FmSafety.sanitizeFileName(null))
        assertEquals("b.txt", FmSafety.sanitizeFileName("a\\b.txt"))
        assertEquals("photo.jpg", FmSafety.sanitizeFileName("photo.jpg"))
        assertEquals("hidden", FmSafety.sanitizeFileName(".hidden"))
    }

    @Test
    fun uniqueNameIsCaseInsensitive() {
        assertEquals(
            "Photo (1).jpg",
            FmSafety.uniqueName(listOf("photo.JPG"), "Photo.jpg"),
        )
        assertEquals(
            "new.txt",
            FmSafety.uniqueName(listOf("photo.jpg"), "new.txt"),
        )
    }

    @Test
    fun canonicalPasteGuardCatchesSymlinkIntoSource() {
        val root = Files.createTempDirectory("fm-safety").toFile()
        try {
            val source = File(root, "source").apply { mkdirs() }
            val inside = File(source, "inside").apply { mkdirs() }
            val link = File(root, "link-to-inside")
            Files.createSymbolicLink(link.toPath(), inside.toPath())
            // Literal paths look unrelated; canonical paths nest.
            assertFalse(FmSafety.canPasteInto(source, link))
            assertFalse(FmSafety.canPasteInto(source, inside))
            assertFalse(FmSafety.canPasteInto(source, source))
            assertTrue(FmSafety.canPasteInto(source, root))
            // Broken symlink is a real entry.
            val broken = File(root, "broken")
            Files.createSymbolicLink(
                broken.toPath(), File(root, "missing").toPath(),
            )
            assertFalse(broken.exists())
            assertTrue(FmSafety.lexists(broken))
            assertTrue(FmSafety.isSymlink(broken))
        } finally {
            root.deleteRecursively()
        }
    }
}
