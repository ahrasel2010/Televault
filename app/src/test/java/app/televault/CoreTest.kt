package app.televault

import app.televault.core.FileMeta
import app.televault.core.Hashing
import app.televault.core.Redactor
import app.televault.core.SpeedMeter
import app.televault.core.formatBytes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class FileMetaTest {
    private val meta = FileMeta(
        name = "ছবি 01 (final).jpg",
        sizeBytes = 1_572_864_000L,
        sha256 = "a".repeat(64),
        epochSeconds = 1_767_000_000L,
        mimeType = "image/jpeg",
    )

    @Test
    fun captionRoundTrip() {
        val caption = meta.encodeCaption()
        assertTrue(caption.length <= FileMeta.CAPTION_LIMIT)
        assertEquals(meta, FileMeta.decodeCaption(caption))
    }

    @Test
    fun decodeRejectsGarbage() {
        assertNull(FileMeta.decodeCaption(null))
        assertNull(FileMeta.decodeCaption(""))
        assertNull(FileMeta.decodeCaption("hello world"))
        assertNull(FileMeta.decodeCaption("MS1|name=x|size=abc|sha256=${"a".repeat(64)}"))
        assertNull(FileMeta.decodeCaption("MS1|name=x|size=10|sha256=nothex"))
        assertNull(FileMeta.decodeCaption("MS2|name=x|size=10|sha256=${"a".repeat(64)}"))
    }

    @Test
    fun decodeToleratesMissingOptionalFields() {
        val decoded = FileMeta.decodeCaption("MS1|name=a.txt|size=5|sha256=${"b".repeat(64)}")
        assertEquals("a.txt", decoded?.name)
        assertEquals(5L, decoded?.sizeBytes)
        assertEquals(0L, decoded?.epochSeconds)
    }
}

class HashingTest {
    @Test
    fun sha256KnownVector() {
        // SHA-256("abc")
        val hash = Hashing.sha256Hex(ByteArrayInputStream("abc".toByteArray()))
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            hash,
        )
    }

    @Test
    fun sha256Empty() {
        val hash = Hashing.sha256Hex(ByteArrayInputStream(ByteArray(0)))
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            hash,
        )
    }
}

class RedactorTest {
    @Test
    fun hidesApiHash() {
        val hash = "0123456789abcdef0123456789abcdef"
        val out = Redactor.redact("api_hash=$hash done")
        assertTrue(out.contains("<api_hash hidden>"))
        assertTrue(!out.contains(hash))
    }

    @Test
    fun masksPhone() {
        val out = Redactor.redact("phone +8801712345678 submitted")
        assertTrue(!out.contains("1712345678"))
        assertTrue(out.contains("+880****78"))
    }

    @Test
    fun keepsNormalText() {
        assertEquals("upload started", Redactor.redact("upload started"))
    }

    @Test
    fun keepsByteCountsAndIdsReadable() {
        // Resume evidence in diagnostics must stay readable.
        val out = Redactor.redact("already uploaded=1572864000/2097152000 bytes id=-1001234567890")
        assertTrue(out.contains("1572864000"))
        assertTrue(out.contains("2097152000"))
    }

    @Test
    fun masksBangladeshiNumberWithoutPlus() {
        val out = Redactor.redact("phone 01712345678 submitted")
        assertTrue(!out.contains("01712345678"))
    }
}

class SpeedMeterTest {
    @Test
    fun computesSpeed() {
        val meter = SpeedMeter(windowMs = 10_000)
        assertEquals(0L, meter.add(0, 0))
        // 1 MB in 1 second.
        assertEquals(1_000_000L, meter.add(1_000, 1_000_000))
    }

    @Test
    fun resetsOnBackwardJump() {
        val meter = SpeedMeter(windowMs = 10_000)
        meter.add(0, 5_000_000)
        // Resume restart: bytes go backwards, estimate must not go negative.
        assertEquals(0L, meter.add(1_000, 100))
    }
}

class FormatTest {
    @Test
    fun formatsBytes() {
        assertEquals("512 B", formatBytes(512))
        assertEquals("1.0 KB", formatBytes(1024))
        assertEquals("1.5 GB", formatBytes(1_610_612_736L))
    }
}

class TransferLogicTest {
    @Test
    fun preliminaryUploadReadyAtFullSizeWithoutCompletedFlag() {
        // TDLib never sets isUploadingCompleted for preliminary uploads;
        // uploadedSize reaching the file size is the send signal.
        assertTrue(app.televault.core.TransferLogic.readyToSend(100, 100, false))
        assertTrue(app.televault.core.TransferLogic.readyToSend(150, 100, false))
        assertTrue(app.televault.core.TransferLogic.readyToSend(0, 100, true))
        assertTrue(!app.televault.core.TransferLogic.readyToSend(99, 100, false))
        assertTrue(!app.televault.core.TransferLogic.readyToSend(0, 0, false))
    }

    @Test
    fun floodWaitParsing() {
        assertEquals(61, app.televault.core.TransferLogic.floodWaitSeconds("[420] FLOOD_WAIT_61"))
        assertEquals(5, app.televault.core.TransferLogic.floodWaitSeconds("FLOOD_WAIT_5"))
        assertNull(app.televault.core.TransferLogic.floodWaitSeconds("PHONE_CODE_INVALID"))
        assertNull(app.televault.core.TransferLogic.floodWaitSeconds(null))
    }

    @Test
    fun retryDelayRespectsFloodWaitPlusBackoff() {
        assertEquals(66, app.televault.core.TransferLogic.retryDelaySeconds(61, 1))
        assertEquals(71, app.televault.core.TransferLogic.retryDelaySeconds(61, 2))
        // 1.0.14: backoff margin grows to a 120s cap, no retry limit.
        assertEquals(181, app.televault.core.TransferLogic.retryDelaySeconds(61, 10))
    }

    @Test
    fun progressUiThrottle() {
        val logic = app.televault.core.TransferLogic
        // First tick of a transfer shows immediately.
        assertTrue(logic.shouldEmitProgressUi(1_000, 0, force = false))
        // Inside the 250ms window: dropped.
        assertTrue(!logic.shouldEmitProgressUi(1_100, 1_000, force = false))
        assertTrue(!logic.shouldEmitProgressUi(1_249, 1_000, force = false))
        // Window elapsed: shown again (progress never sticks).
        assertTrue(logic.shouldEmitProgressUi(1_250, 1_000, force = false))
        assertTrue(logic.shouldEmitProgressUi(5_000, 1_000, force = false))
        // Final/ready tick is never dropped, even inside the window.
        assertTrue(logic.shouldEmitProgressUi(1_010, 1_000, force = true))
        // Clock moving backwards must not freeze the card.
        assertTrue(logic.shouldEmitProgressUi(900, 1_000, force = false))
    }

    @Test
    fun stallDetection() {
        assertTrue(!app.televault.core.TransferLogic.isStalled(1_000, 60_000))
        assertTrue(app.televault.core.TransferLogic.isStalled(1_000, 121_000))
        assertTrue(!app.televault.core.TransferLogic.isStalled(0, 999_999))
    }

    @Test
    fun splitDownloadNeedsDoubleSpace() {
        val logic = app.televault.core.TransferLogic
        val fiveGb = 5L * 1024 * 1024 * 1024
        // Split: parts + joined copy coexist during the join.
        assertEquals(
            fiveGb * 2 + 100_000_000L,
            logic.downloadNeededBytes(fiveGb, 4),
        )
        assertEquals(fiveGb, logic.downloadNeededBytes(fiveGb, 1))
        assertEquals(0L, logic.downloadNeededBytes(0, 4))
    }

    @Test
    fun splitDoneBytesClampsToTotal() {
        val logic = app.televault.core.TransferLogic
        assertEquals(150L, logic.splitDoneBytes(100, 50, 1_000))
        assertEquals(1_000L, logic.splitDoneBytes(900, 500, 1_000))
        assertEquals(0L, logic.splitDoneBytes(-5, -5, 1_000))
    }

    @Test
    fun downloadProgressLabelNamesPartBytesAndSpeed() {
        val logic = app.televault.core.TransferLogic
        val gib = 1024L * 1024 * 1024
        // formatBytes is binary-based: 1 GiB of 5 GiB = 20%.
        assertEquals(
            "Part 2 of 4 · 1.0 GB of 5.0 GB (20%) · 8.0 MB/s",
            logic.downloadProgressLabel(
                2, 4, gib, 5 * gib, 8L * 1024 * 1024,
            ),
        )
        // Single part, unknown speed: no made-up segments.
        assertEquals(
            "1.0 GB of 5.0 GB (20%)",
            logic.downloadProgressLabel(1, 1, gib, 5 * gib, 0),
        )
    }
}

class CaptionLimitTest {
    @Test
    fun longMultibyteNameStillFitsCaptionLimit() {
        val meta = FileMeta(
            name = "ছবি".repeat(200) + ".jpg",
            sizeBytes = 123,
            sha256 = "c".repeat(64),
            epochSeconds = 1,
            mimeType = "image/jpeg",
        )
        val caption = meta.encodeCaption()
        assertTrue(caption.length <= FileMeta.CAPTION_LIMIT)
        val decoded = FileMeta.decodeCaption(caption)
        assertEquals(123L, decoded?.sizeBytes)
        assertEquals("c".repeat(64), decoded?.sha256)
    }
}

class RegistryTest {
    @Test
    fun registryRoundTripWithTrickyNames() {
        val folders = listOf(
            app.televault.core.FolderInfo(-100123, "Camera", 1767000000),
            app.televault.core.FolderInfo(-100456, "ছবি \"বিশেষ\" {test} \\ path", 1767000100),
            app.televault.core.FolderInfo(-100789, "line\nbreak", 0),
        )
        val decoded = app.televault.core.Registry.decode(
            app.televault.core.Registry.encode(folders),
        )
        assertEquals(folders, decoded)
    }

    @Test
    fun registryRejectsGarbage() {
        assertNull(app.televault.core.Registry.decode(null))
        assertNull(app.televault.core.Registry.decode("hello"))
        assertNull(app.televault.core.Registry.decode("TVREG1\nnot json"))
        assertEquals(
            emptyList<app.televault.core.FolderInfo>(),
            app.televault.core.Registry.decode(
                app.televault.core.Registry.encode(emptyList()),
            ),
        )
    }

    @Test
    fun mediaKindSeparatesTabs() {
        assertEquals(
            app.televault.core.MediaKind.Photo,
            app.televault.core.mediaKindOf("image/jpeg", "a.bin"),
        )
        assertEquals(
            app.televault.core.MediaKind.Video,
            app.televault.core.mediaKindOf("application/octet-stream", "clip.MP4"),
        )
        assertEquals(
            app.televault.core.MediaKind.File,
            app.televault.core.mediaKindOf("application/pdf", "doc.pdf"),
        )
    }

    @Test
    fun downloadFailureMessageIsHonest() {
        val offline = app.televault.core.TransferLogic
            .downloadFailureMessage(
                "a.jpg", "Telegram said: [400] file not found",
                offlineMarked = true,
            )
        assertTrue(offline.contains("for offline use"))
        assertTrue(offline.contains("file not found"))
        assertTrue(offline.contains("ask before downloading"))
        assertTrue(!offline.contains("retry automatically"))
        val plain = app.televault.core.TransferLogic
            .downloadFailureMessage("a.jpg", null, offlineMarked = false)
        assertEquals("Could not download 'a.jpg'.", plain)
    }

    @Test
    fun downloadProgressMessageShowsPercent() {
        val msg = app.televault.core.TransferLogic
            .downloadProgressMessage("a.jpg", 50, 100)
        assertTrue(msg.contains("(50%)"))
        assertEquals(
            "Downloading 'a.jpg'…",
            app.televault.core.TransferLogic
                .downloadProgressMessage("a.jpg", 0, 0),
        )
    }
}
