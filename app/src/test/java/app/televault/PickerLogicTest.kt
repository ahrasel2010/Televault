package app.televault

import app.televault.core.EXTERNAL_FLOW_FAILURE_GRACE_MS
import app.televault.core.MediaKind
import app.televault.core.documentPickerMimeTypes
import app.televault.core.sourceFolderNameFromDocumentId
import app.televault.core.sourceFolderNameFromParentPath
import app.televault.core.uploadFolderGroupKey
import app.televault.core.uploadFolderNameFor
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

    @Test
    fun `upload goes to the source folder, photos and videos separate`() {
        assertEquals(
            "Download (Photos)",
            uploadFolderNameFor("Download", MediaKind.Photo),
        )
        assertEquals(
            "Download (Videos)",
            uploadFolderNameFor("Download", MediaKind.Video),
        )
        assertEquals(
            "Documents",
            uploadFolderNameFor("Documents", MediaKind.File),
        )
        assertEquals(
            "Camera (Photos)",
            uploadFolderNameFor("Camera", MediaKind.Photo),
        )
    }

    @Test
    fun `unknown source folder falls back honestly, never blank`() {
        assertEquals(
            "Uploaded (Photos)",
            uploadFolderNameFor(null, MediaKind.Photo),
        )
        assertEquals(
            "Uploaded (Videos)",
            uploadFolderNameFor("  ", MediaKind.Video),
        )
        assertEquals(
            "Uploaded files",
            uploadFolderNameFor(null, MediaKind.File),
        )
    }

    @Test
    fun `reserved and messy source names are cleaned`() {
        assertEquals(
            "TeleVault Registry (phone)",
            uploadFolderNameFor("TeleVault Registry", MediaKind.File),
        )
        assertEquals(
            "My Folder (Photos)",
            uploadFolderNameFor("  My   Folder. ", MediaKind.Photo),
        )
    }

    @Test
    fun `same destination differing only by case is one group`() {
        assertEquals(
            uploadFolderGroupKey("Download (Photos)"),
            uploadFolderGroupKey("download (photos)"),
        )
    }

    @Test
    fun `parent path gives the phone folder name`() {
        assertEquals(
            "Download",
            sourceFolderNameFromParentPath("/storage/emulated/0/Download"),
        )
        assertEquals(
            "Camera",
            sourceFolderNameFromParentPath("/storage/emulated/0/DCIM/Camera"),
        )
        assertEquals(
            "Internal storage",
            sourceFolderNameFromParentPath("/storage/emulated/0"),
        )
        assertEquals(
            "SD card",
            sourceFolderNameFromParentPath("/storage/1234-5678"),
        )
        assertEquals(
            "Download",
            sourceFolderNameFromParentPath("/storage/1234-5678/Download"),
        )
        assertEquals(null, sourceFolderNameFromParentPath("/"))
        assertEquals(null, sourceFolderNameFromParentPath(null))
        assertEquals(null, sourceFolderNameFromParentPath(""))
    }

    @Test
    fun `SAF document id gives the folder when the provider shows it`() {
        assertEquals(
            "Download",
            sourceFolderNameFromDocumentId("primary:Download/a.pdf"),
        )
        assertEquals(
            "Camera",
            sourceFolderNameFromDocumentId("primary:DCIM/Camera/a.jpg"),
        )
        assertEquals(
            "Internal storage",
            sourceFolderNameFromDocumentId("primary:a.pdf"),
        )
        assertEquals(
            "Documents",
            sourceFolderNameFromDocumentId("home:Documents/a.pdf"),
        )
        assertEquals(
            "Documents",
            sourceFolderNameFromDocumentId("home:a.pdf"),
        )
        assertEquals(
            "Download",
            sourceFolderNameFromDocumentId("1234-5678:Download/a.pdf"),
        )
        assertEquals(
            "SD card",
            sourceFolderNameFromDocumentId("1234-5678:a.pdf"),
        )
        assertEquals(
            "Download",
            sourceFolderNameFromDocumentId(
                "raw:/storage/emulated/0/Download/a.pdf",
            ),
        )
        // Opaque provider ids hide the folder: caller must fall back
        // and say so, not invent a folder.
        assertEquals(null, sourceFolderNameFromDocumentId("msf:123"))
        assertEquals(null, sourceFolderNameFromDocumentId("image:123"))
        assertEquals(null, sourceFolderNameFromDocumentId(null))
        assertEquals(null, sourceFolderNameFromDocumentId(""))
        assertEquals(null, sourceFolderNameFromDocumentId("nocolon"))
    }
}
