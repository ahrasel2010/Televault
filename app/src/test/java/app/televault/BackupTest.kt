package app.televault

import app.televault.core.BackupLogic
import app.televault.core.BackupNetwork
import app.televault.core.BackupSchedule
import app.televault.core.MediaKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupScheduleTest {
    @Test
    fun intervalsMatchUserChoices() {
        val day = 24L * 60 * 60 * 1000
        assertEquals(15L * 60 * 1000, BackupLogic.periodicIntervalMs(BackupSchedule.Immediately))
        assertEquals(day, BackupLogic.periodicIntervalMs(BackupSchedule.Daily))
        assertEquals(2 * day, BackupLogic.periodicIntervalMs(BackupSchedule.Every2Days))
        assertEquals(3 * day, BackupLogic.periodicIntervalMs(BackupSchedule.Every3Days))
        assertEquals(7 * day, BackupLogic.periodicIntervalMs(BackupSchedule.Weekly))
        assertEquals(30 * day, BackupLogic.periodicIntervalMs(BackupSchedule.Monthly))
    }

    @Test
    fun flexIsSmallerThanInterval() {
        for (schedule in BackupSchedule.entries) {
            val flex = BackupLogic.flexIntervalMs(schedule)
            assertTrue(flex < BackupLogic.periodicIntervalMs(schedule))
            assertTrue(flex >= 0)
        }
        assertEquals(0, BackupLogic.flexIntervalMs(BackupSchedule.Immediately))
    }

    @Test
    fun dueAtAndOverdue() {
        val day = 24L * 60 * 60 * 1000
        // Never ran: due immediately, not one interval after enabling.
        assertEquals(0L, BackupLogic.dueAtMs(BackupSchedule.Daily, 0))
        assertTrue(BackupLogic.isDue(BackupSchedule.Daily, 0, 1_000))
        // Ran 9 days ago on a daily schedule: overdue since day 10,
        // and the due time stays in the past so the screen can say
        // "overdue since …" instead of clamping to "about now".
        assertEquals(10 * day, BackupLogic.dueAtMs(BackupSchedule.Daily, 9 * day))
        assertTrue(BackupLogic.isDue(BackupSchedule.Daily, 9 * day, 18 * day))
        // Ran an hour ago: not due until a day after the run.
        assertFalse(
            BackupLogic.isDue(BackupSchedule.Daily, 5 * day, 5 * day + 3_600_000),
        )
        assertEquals(
            5 * day + day,
            BackupLogic.dueAtMs(BackupSchedule.Daily, 5 * day),
        )
    }

    @Test
    fun waitingForNamesTheBlocker() {
        // The 2026-12-24 screenshot: Daily, Wi-Fi only, charging OFF,
        // Wi-Fi connected -> nothing blocks; the run must start.
        assertEquals(
            emptyList<BackupLogic.BackupWait>(),
            BackupLogic.waitingFor(
                BackupNetwork.WifiOnly, chargingOnly = false, paused = false,
                isWifi = true, isMobile = true, isCharging = false,
            ),
        )
        // Wi-Fi only on mobile data: waiting for Wi-Fi, choice kept.
        assertEquals(
            listOf(BackupLogic.BackupWait.Wifi),
            BackupLogic.waitingFor(
                BackupNetwork.WifiOnly, chargingOnly = false, paused = false,
                isWifi = false, isMobile = true, isCharging = true,
            ),
        )
        // Charging-only on Wi-Fi but unplugged: charging is the blocker.
        assertEquals(
            listOf(BackupLogic.BackupWait.Charging),
            BackupLogic.waitingFor(
                BackupNetwork.WifiOnly, chargingOnly = true, paused = false,
                isWifi = true, isMobile = false, isCharging = false,
            ),
        )
        // Both blockers are named together.
        assertEquals(
            listOf(BackupLogic.BackupWait.Wifi, BackupLogic.BackupWait.Charging),
            BackupLogic.waitingFor(
                BackupNetwork.WifiOnly, chargingOnly = true, paused = false,
                isWifi = false, isMobile = true, isCharging = false,
            ),
        )
        assertEquals(
            listOf(BackupLogic.BackupWait.Paused),
            BackupLogic.waitingFor(
                BackupNetwork.Any, chargingOnly = false, paused = true,
                isWifi = true, isMobile = false, isCharging = true,
            ),
        )
    }

    @Test
    fun autoAttemptGap() {
        val now = 100L * 60 * 60 * 1000
        assertTrue(BackupLogic.autoAttemptAllowed(0, now))
        assertFalse(BackupLogic.autoAttemptAllowed(now - 10 * 60_000, now))
        assertTrue(BackupLogic.autoAttemptAllowed(now - 31 * 60_000, now))
    }
}

class BackupNetworkTest {
    @Test
    fun wifiOnly() {
        assertTrue(BackupLogic.networkAllowed(BackupNetwork.WifiOnly, isWifi = true, isMobile = false))
        assertFalse(BackupLogic.networkAllowed(BackupNetwork.WifiOnly, isWifi = false, isMobile = true))
        assertFalse(BackupLogic.networkAllowed(BackupNetwork.WifiOnly, isWifi = false, isMobile = false))
    }

    @Test
    fun mobileOnlyWaitsWhileWifiIsActive() {
        assertTrue(BackupLogic.networkAllowed(BackupNetwork.MobileOnly, isWifi = false, isMobile = true))
        assertFalse(BackupLogic.networkAllowed(BackupNetwork.MobileOnly, isWifi = true, isMobile = false))
        // Both transports up: traffic would go over Wi-Fi, so wait.
        assertFalse(BackupLogic.networkAllowed(BackupNetwork.MobileOnly, isWifi = true, isMobile = true))
        assertFalse(BackupLogic.networkAllowed(BackupNetwork.MobileOnly, isWifi = false, isMobile = false))
    }

    @Test
    fun anyNetwork() {
        assertTrue(BackupLogic.networkAllowed(BackupNetwork.Any, isWifi = true, isMobile = false))
        assertTrue(BackupLogic.networkAllowed(BackupNetwork.Any, isWifi = false, isMobile = true))
        assertFalse(BackupLogic.networkAllowed(BackupNetwork.Any, isWifi = false, isMobile = false))
    }
}

class BackupFolderNameTest {
    @Test
    fun photosAndVideosNeverShareFolder() {
        assertEquals("Camera (Photos)", BackupLogic.folderNameFor("Camera", MediaKind.Photo))
        assertEquals("Camera (Videos)", BackupLogic.folderNameFor("Camera", MediaKind.Video))
        assertEquals(
            "WhatsApp Images (Photos)",
            BackupLogic.folderNameFor("WhatsApp Images", MediaKind.Photo),
        )
        assertEquals(
            "Screenshots (Photos)",
            BackupLogic.folderNameFor("Screenshots", MediaKind.Photo),
        )
    }

    @Test
    fun cleansBucketNames() {
        assertEquals("Other (Photos)", BackupLogic.folderNameFor(null, MediaKind.Photo))
        assertEquals("Other (Photos)", BackupLogic.folderNameFor("  ", MediaKind.Photo))
        assertEquals("My  Folder (Photos)".replace("  ", " "),
            BackupLogic.folderNameFor("  My   Folder  ", MediaKind.Photo))
        assertEquals("Camera (Photos)", BackupLogic.folderNameFor("Camera.", MediaKind.Photo))
    }

    @Test
    fun registryNameIsNeverAdopted() {
        val name = BackupLogic.folderNameFor("TeleVault Registry", MediaKind.Photo)
        assertFalse(name.equals("TeleVault Registry", ignoreCase = true))
        assertTrue(name.contains("phone"))
    }

    @Test
    fun disambiguatesSameNamedBuckets() {
        assertEquals(
            "Camera (Photos)",
            BackupLogic.disambiguateFolderName("Camera (Photos)", emptyList()),
        )
        assertEquals(
            "Camera (Photos) (2)",
            BackupLogic.disambiguateFolderName(
                "Camera (Photos)", listOf("camera (photos)"),
            ),
        )
        assertEquals(
            "Camera (Photos) (3)",
            BackupLogic.disambiguateFolderName(
                "Camera (Photos)",
                listOf("Camera (Photos)", "Camera (Photos) (2)"),
            ),
        )
    }

    @Test
    fun bucketNameFromPath() {
        assertEquals("Camera", BackupLogic.bucketNameFrom("Camera", "DCIM/Camera/"))
        assertEquals("Camera", BackupLogic.bucketNameFrom(null, "DCIM/Camera/"))
        assertEquals("Screenshots", BackupLogic.bucketNameFrom("", "Pictures/Screenshots/"))
        assertEquals(
            "WhatsApp Images",
            BackupLogic.bucketNameFrom(
                null, "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images/",
            ),
        )
        assertEquals("Other", BackupLogic.bucketNameFrom(null, null))
        assertEquals("Other", BackupLogic.bucketNameFrom(" ", "/"))
    }
}

class BackupDedupTest {
    @Test
    fun unchangedDoneItemSkipsHashing() {
        assertEquals(
            BackupLogic.DedupDecision.SkipUnchanged,
            BackupLogic.decideBeforeHash(
                previouslyDone = true,
                previousSizeBytes = 100,
                previousDateModifiedSeconds = 50,
                currentSizeBytes = 100,
                currentDateModifiedSeconds = 50,
            ),
        )
    }

    @Test
    fun changedOrNewItemNeedsHash() {
        // Size changed (edited photo).
        assertEquals(
            BackupLogic.DedupDecision.NeedsHash,
            BackupLogic.decideBeforeHash(true, 100, 50, 101, 50),
        )
        // Modified time changed.
        assertEquals(
            BackupLogic.DedupDecision.NeedsHash,
            BackupLogic.decideBeforeHash(true, 100, 50, 100, 51),
        )
        // Never backed up.
        assertEquals(
            BackupLogic.DedupDecision.NeedsHash,
            BackupLogic.decideBeforeHash(false, 0, 0, 100, 50),
        )
    }

    @Test
    fun knownHashIsDuplicateEvenWithNewMediaId() {
        assertEquals(
            BackupLogic.DedupDecision.SkipDuplicateHash,
            BackupLogic.decideAfterHash(hashAlreadyKnown = true),
        )
        assertEquals(
            BackupLogic.DedupDecision.Upload,
            BackupLogic.decideAfterHash(hashAlreadyKnown = false),
        )
    }

    @Test
    fun alreadyInTargetFolderSkipsQueue() {
        val hashes = setOf("aaa", "bbb")
        // Known hash already in the target folder: done, no queue.
        assertTrue(BackupLogic.alreadyInTargetFolder("aaa", 42L, hashes))
        // Hash only in another folder: not proven for this folder.
        assertFalse(BackupLogic.alreadyInTargetFolder("ccc", 42L, hashes))
        // Unknown target folder proves nothing.
        assertFalse(BackupLogic.alreadyInTargetFolder("aaa", 0L, hashes))
        // No hash yet: must hash first.
        assertFalse(BackupLogic.alreadyInTargetFolder(null, 42L, hashes))
        assertFalse(BackupLogic.alreadyInTargetFolder("", 42L, hashes))
    }

    @Test
    fun massMissingDoneMeansIncompleteIndex() {
        // A few deleted messages: real, requeue.
        assertFalse(BackupLogic.indexLooksIncomplete(2000, 5))
        assertFalse(BackupLogic.indexLooksIncomplete(2000, 20))
        // Most DONE copies suddenly missing: scan incomplete,
        // keep DONE instead of re-uploading duplicates.
        assertTrue(BackupLogic.indexLooksIncomplete(2000, 1500))
        assertTrue(BackupLogic.indexLooksIncomplete(100, 26))
        assertFalse(BackupLogic.indexLooksIncomplete(100, 25))
        assertFalse(BackupLogic.indexLooksIncomplete(0, 100))
    }

    @Test
    fun duplicateExtrasKeepEarliestSameFolderOnly() {
        fun copy(
            chat: Long, msg: Long, hash: String,
            trashed: Boolean = false, complete: Boolean = true,
        ) = BackupLogic.IndexedCopy(chat, msg, hash, trashed, complete)
        val extras = BackupLogic.duplicateExtras(
            listOf(
                copy(1, 10, "aaa"),
                copy(1, 30, "aaa"), // extra
                copy(1, 20, "aaa"), // extra
                copy(2, 11, "aaa"), // other folder: intentional
                copy(1, 12, "bbb"),
                copy(1, 13, "bbb", trashed = true), // trashed: ignore
                copy(1, 14, ""), // blank hash proves nothing
                copy(1, 15, "", complete = true),
                copy(1, 16, "ccc", complete = false),
                copy(1, 17, "ccc", complete = false),
            ),
        )
        assertEquals(listOf(20L, 30L), extras.map { it.messageId }.sorted())
    }

    @Test
    fun telegramSizeLimits() {
        assertFalse(BackupLogic.isTooLarge(2_000_000_000, isPremium = false))
        assertTrue(BackupLogic.isTooLarge(2_000_000_001, isPremium = false))
        assertFalse(BackupLogic.isTooLarge(3_500_000_000, isPremium = true))
        assertTrue(BackupLogic.isTooLarge(4_000_000_001, isPremium = true))
    }
}

class SplitLogicTest {
    @Test
    fun smallFileIsSinglePart() {
        val plan = app.televault.core.SplitLogic.plan(1_000, thresholdBytes = 1_900)
        assertEquals(1, plan.size)
        assertEquals(1_000L, plan[0].length)
        assertFalse(app.televault.core.SplitLogic.needsSplit(1_900, 1_900))
        assertTrue(app.televault.core.SplitLogic.needsSplit(1_901, 1_900))
    }

    @Test
    fun planCoversWholeFileWithPartsUnderThreshold() {
        val size = 5_000_000_001L
        val threshold = 1_900_000_000L
        val plan = app.televault.core.SplitLogic.plan(size, threshold)
        assertEquals(3, plan.size)
        assertEquals(size, plan.sumOf { it.length })
        plan.forEach { assertTrue(it.length <= threshold) }
        assertEquals(0L, plan[0].offset)
        assertEquals(threshold, plan[1].offset)
        assertEquals(2 * threshold, plan[2].offset)
        assertEquals(listOf(1, 2, 3), plan.map { it.index })
    }

    @Test
    fun exactMultipleHasNoEmptyLastPart() {
        val plan = app.televault.core.SplitLogic.plan(3_800, thresholdBytes = 1_900)
        assertEquals(2, plan.size)
        assertEquals(1_900L, plan[1].length)
    }

    @Test
    fun partMetaCaptionRoundTrip() {
        val meta = app.televault.core.PartMeta(
            groupSha256 = "a".repeat(64),
            partIndex = 2,
            totalParts = 3,
            name = "ছবি ভিডিও (final).mp4",
            totalSizeBytes = 5_000_000_001L,
            sha256 = "a".repeat(64),
            partSha256 = "b".repeat(64),
            partSizeBytes = 1_900_000_000L,
            epochSeconds = 1_767_000_000L,
            mimeType = "video/mp4",
        )
        val caption = meta.encodeCaption()
        assertTrue(caption.length <= app.televault.core.FileMeta.CAPTION_LIMIT)
        assertEquals(meta, app.televault.core.PartMeta.decodeCaption(caption))
    }

    @Test
    fun partMetaLongNameShrinksToCaptionLimit() {
        val meta = app.televault.core.PartMeta(
            groupSha256 = "a".repeat(64),
            partIndex = 1,
            totalParts = 2,
            name = "খুবলম্বানাম".repeat(200) + ".mp4",
            totalSizeBytes = 3_000_000_000L,
            sha256 = "a".repeat(64),
            partSha256 = "c".repeat(64),
            partSizeBytes = 1_900_000_000L,
            epochSeconds = 1_767_000_000L,
            mimeType = "video/mp4",
        )
        val caption = meta.encodeCaption()
        assertTrue(caption.length <= app.televault.core.FileMeta.CAPTION_LIMIT)
        val decoded = app.televault.core.PartMeta.decodeCaption(caption)
        assertTrue(decoded != null)
        assertEquals(1, decoded!!.partIndex)
        assertEquals("a".repeat(64), decoded.groupSha256)
    }

    @Test
    fun partMetaRejectsGarbage() {
        assertEquals(null, app.televault.core.PartMeta.decodeCaption(null))
        assertEquals(null, app.televault.core.PartMeta.decodeCaption("MS1|name=x"))
        assertEquals(
            null,
            app.televault.core.PartMeta.decodeCaption(
                "MS1P|group=xyz|part=1|parts=2|name=x|size=10|sha256=" +
                    "a".repeat(64) + "|psha256=" + "b".repeat(64) + "|psize=5",
            ),
        )
        // part index beyond total
        assertEquals(
            null,
            app.televault.core.PartMeta.decodeCaption(
                "MS1P|group=" + "a".repeat(64) + "|part=3|parts=2|name=x|size=10" +
                    "|sha256=" + "a".repeat(64) + "|psha256=" + "b".repeat(64) + "|psize=5",
            ),
        )
    }

    @Test
    fun joinAndVerifyRestoresExactBytes() {
        val dir = java.nio.file.Files.createTempDirectory("split-test").toFile()
        try {
            val original = ByteArray(10_000) { (it * 31 % 251).toByte() }
            val hash = app.televault.core.Hashing.sha256Hex(
                java.io.ByteArrayInputStream(original),
            )
            val parts = listOf(
                java.io.File(dir, "p1").apply { writeBytes(original.copyOfRange(0, 4_000)) },
                java.io.File(dir, "p2").apply { writeBytes(original.copyOfRange(4_000, 8_000)) },
                java.io.File(dir, "p3").apply { writeBytes(original.copyOfRange(8_000, 10_000)) },
            )
            val output = java.io.File(dir, "joined.bin")
            assertTrue(app.televault.core.SplitLogic.joinAndVerify(parts, output, hash))
            assertTrue(original.contentEquals(output.readBytes()))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun joinAndVerifyDeletesOutputOnHashMismatch() {
        val dir = java.nio.file.Files.createTempDirectory("split-test").toFile()
        try {
            val parts = listOf(
                java.io.File(dir, "p1").apply { writeBytes(byteArrayOf(1, 2, 3)) },
                java.io.File(dir, "p2").apply { writeBytes(byteArrayOf(9, 9, 9)) },
            )
            val output = java.io.File(dir, "joined.bin")
            val wrongHash = "0".repeat(64)
            assertFalse(app.televault.core.SplitLogic.joinAndVerify(parts, output, wrongHash))
            assertFalse(output.exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}

class BackupBehaviorTest {
    @Test
    fun incrementalOnlyNewOrChangedUpload() {
        // First run: nothing done yet, everything needs hashing/upload.
        assertEquals(
            BackupLogic.DedupDecision.NeedsHash,
            BackupLogic.decideBeforeHash(false, 0, 0, 100, 50),
        )
        // Later runs: unchanged done items skip without hashing.
        assertEquals(
            BackupLogic.DedupDecision.SkipUnchanged,
            BackupLogic.decideBeforeHash(true, 100, 50, 100, 50),
        )
    }

    @Test
    fun renamedOrCopiedFileIsDuplicateByHash() {
        // Identity is content hash, not name or folder: a renamed file or
        // a copy in another folder hashes the same and does not re-upload.
        assertEquals(
            BackupLogic.DedupDecision.SkipDuplicateHash,
            BackupLogic.decideAfterHash(hashAlreadyKnown = true),
        )
        // ...but it should still appear in its own source folder.
        assertTrue(BackupLogic.copyToFolderNeeded(existingChatId = -1001, targetChatId = -1002))
        assertFalse(BackupLogic.copyToFolderNeeded(existingChatId = -1001, targetChatId = -1001))
        assertFalse(BackupLogic.copyToFolderNeeded(existingChatId = 0, targetChatId = -1002))
    }

    @Test
    fun editedFileUploadsAsNewVersion() {
        // Edit changes size/modified time, so the item is re-hashed; the
        // new hash is unknown, so it uploads as a new version while the
        // old message stays untouched in the folder.
        assertEquals(
            BackupLogic.DedupDecision.NeedsHash,
            BackupLogic.decideBeforeHash(true, 100, 50, 120, 60),
        )
        assertEquals(
            BackupLogic.DedupDecision.Upload,
            BackupLogic.decideAfterHash(hashAlreadyKnown = false),
        )
    }
}

class AccountLogicTest {
    @Test
    fun firstRunAdoptsAccount() {
        assertEquals(
            app.televault.core.AccountLogic.SwitchDecision.FirstRun,
            app.televault.core.AccountLogic.decide(null, "12345"),
        )
        assertEquals(
            app.televault.core.AccountLogic.SwitchDecision.FirstRun,
            app.televault.core.AccountLogic.decide("", "12345"),
        )
    }

    @Test
    fun sameAccountKeepsState() {
        assertEquals(
            app.televault.core.AccountLogic.SwitchDecision.SameAccount,
            app.televault.core.AccountLogic.decide("12345", "12345"),
        )
    }

    @Test
    fun differentAccountClearsLocalState() {
        // One account's backup/dedup state must never serve another.
        assertEquals(
            app.televault.core.AccountLogic.SwitchDecision.DifferentAccount,
            app.televault.core.AccountLogic.decide("12345", "67890"),
        )
    }

    @Test
    fun stampUsesPlaceholderUntilKnown() {
        assertEquals("default", app.televault.core.AccountLogic.stamp(0))
        assertEquals("12345", app.televault.core.AccountLogic.stamp(12345))
    }
}

class BackupJunkFilterTest {
    private fun photo(path: String?, bucket: String?, size: Long = 500_000) =
        BackupLogic.shouldBackUp(path, bucket, MediaKind.Photo, size)

    @Test
    fun leakedAppIconsAreSkipped() {
        // The exact phone bug: drawable-hdpi-v4 bucket with tiny icon PNGs.
        assertFalse(photo("Pictures/drawable-hdpi-v4/", "drawable-hdpi-v4", 98))
        assertFalse(photo(null, "drawable-hdpi-v4", 1_400))
        assertFalse(photo(null, "drawable-xxhdpi", 50_000))
        assertFalse(photo("Android/data/com.example.app/files/", "files", 50_000))
        assertFalse(photo("Android/obb/com.example.app/", "com.example.app", 50_000))
        assertFalse(photo("Pictures/.thumbnails/", ".thumbnails", 50_000))
        assertFalse(photo("DCIM/.hidden/", ".hidden", 50_000))
        assertFalse(photo("app/assets/", "assets", 50_000))
        assertFalse(photo("Pictures/cache/", "cache", 50_000))
        assertFalse(photo("res/mipmap-xxxhdpi/", "mipmap-xxxhdpi", 50_000))
        assertFalse(photo("res/layout-land/", "layout-land", 50_000))
        assertFalse(photo("res/values-v21/", "values-v21", 50_000))
        assertFalse(photo("res/raw/", "raw", 50_000))
        assertFalse(photo(null, "mipmap-anydpi-v26", 50_000))
    }

    @Test
    fun realFoldersAreKept() {
        assertTrue(photo("DCIM/Camera/", "Camera"))
        assertTrue(photo("Pictures/Screenshots/", "Screenshots"))
        // WhatsApp lives under Android/media — must NOT be treated as junk.
        assertTrue(
            photo(
                "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images/",
                "WhatsApp Images",
            ),
        )
        assertTrue(photo("Download/", "Download"))
        assertTrue(photo("Pictures/Color/", "Color"))
        assertTrue(photo(null, "Camera"))
        assertTrue(photo(null, null))
    }

    @Test
    fun tinyPhotosSkippedByDefaultButVideosAreNot() {
        assertFalse(photo("DCIM/Camera/", "Camera", BackupLogic.MIN_PHOTO_BYTES - 1))
        assertTrue(photo("DCIM/Camera/", "Camera", BackupLogic.MIN_PHOTO_BYTES))
        assertTrue(
            BackupLogic.shouldBackUp(
                "DCIM/Camera/", "Camera", MediaKind.Video, 500,
            ),
        )
        // User opt-in brings tiny photos back (junk paths stay excluded).
        assertTrue(
            BackupLogic.shouldBackUp(
                "DCIM/Camera/", "Camera", MediaKind.Photo, 500,
                includeSmallPhotos = true,
            ),
        )
        assertFalse(
            BackupLogic.shouldBackUp(
                null, "drawable-hdpi-v4", MediaKind.Photo, 500,
                includeSmallPhotos = true,
            ),
        )
        assertFalse(photo("DCIM/Camera/", "Camera", 0))
    }

    @Test
    fun sourceFolderSelectionDefaultsToAll() {
        val key = BackupLogic.sourceFolderKey("external", 42, MediaKind.Photo)
        assertEquals("external|42|Photo", key)
        assertTrue(BackupLogic.isSourceFolderSelected(key, emptySet()))
        assertFalse(BackupLogic.isSourceFolderSelected(key, setOf(key)))
    }

    @Test
    fun sourceFolderSummaryGroupsAndSorts() {
        val items = listOf(
            BackupLogic.SourceFolderItem("v|1|Photo", "Camera", MediaKind.Photo, 100),
            BackupLogic.SourceFolderItem("v|1|Photo", "Camera", MediaKind.Photo, 200),
            BackupLogic.SourceFolderItem("v|1|Video", "Camera", MediaKind.Video, 900),
            BackupLogic.SourceFolderItem("v|2|Photo", "Screenshots", MediaKind.Photo, 50),
        )
        val summary = BackupLogic.summarizeSourceFolders(items)
        assertEquals(3, summary.size)
        // Biggest folder first; Photos/Videos never merged.
        assertEquals("Camera", summary[0].bucketName)
        assertEquals(MediaKind.Photo, summary[0].kind)
        assertEquals(2, summary[0].itemCount)
        assertEquals(300L, summary[0].totalBytes)
        assertEquals(MediaKind.Video, summary[1].kind)
        assertEquals("Screenshots", summary[2].bucketName)
    }
}

class CaptionMetadataV21Test {
    @Test
    fun durationAndRelativePathRoundTrip() {
        val meta = app.televault.core.FileMeta(
            name = "clip.mp4",
            sizeBytes = 123_456,
            sha256 = "a".repeat(64),
            epochSeconds = 1_700_000_000,
            mimeType = "video/mp4",
            durationSeconds = 95,
            relativePath = "sub/inner",
        )
        val decoded = app.televault.core.FileMeta.decodeCaption(meta.encodeCaption())
        assertEquals(meta, decoded)
    }

    @Test
    fun oldCaptionsWithoutDurationStillDecode() {
        val decoded = app.televault.core.FileMeta.decodeCaption(
            "MS1|name=a.mp4|size=5|sha256=${"b".repeat(64)}|ts=1|mime=video%2Fmp4",
        )
        assertEquals(0, decoded?.durationSeconds)
        assertEquals("", decoded?.relativePath)
    }

    @Test
    fun partCaptionCarriesDurationAndPath() {
        val part = app.televault.core.PartMeta(
            groupSha256 = "c".repeat(64),
            partIndex = 1,
            totalParts = 2,
            name = "big.mp4",
            totalSizeBytes = 3_000_000_000,
            sha256 = "c".repeat(64),
            partSha256 = "d".repeat(64),
            partSizeBytes = 1_900_000_000,
            epochSeconds = 1_700_000_000,
            mimeType = "video/mp4",
            durationSeconds = 600,
            relativePath = "movies",
        )
        val decoded = app.televault.core.PartMeta.decodeCaption(part.encodeCaption())
        assertEquals(part, decoded)
    }
}


class FloodWaitParseTest {
    @Test
    fun parsesBothTelegramPhrasings() {
        assertEquals(
            842,
            app.televault.core.TransferLogic.floodWaitSeconds("FLOOD_WAIT_842"),
        )
        assertEquals(
            842,
            app.televault.core.TransferLogic.floodWaitSeconds(
                "[429] Too Many Requests: retry after 842",
            ),
        )
        assertEquals(
            null,
            app.televault.core.TransferLogic.floodWaitSeconds("Chat not found"),
        )
        assertEquals(null, app.televault.core.TransferLogic.floodWaitSeconds(null))
    }

    @Test
    fun friendlyWaitAndCountdown() {
        assertEquals("45 seconds", app.televault.core.TransferLogic.formatWait(45))
        assertEquals(
            "about 14 minutes",
            app.televault.core.TransferLogic.formatWait(842),
        )
        assertEquals("14:02", app.televault.core.TransferLogic.formatCountdown(842))
        assertEquals("0:09", app.televault.core.TransferLogic.formatCountdown(9))
        val message = app.televault.core.TransferLogic.floodWaitMessage(
            "Deleting folder 'drawable-hdpi-v4 (Photos)'", 842,
        )
        assertTrue(message.contains("about 14 minutes"))
        assertTrue(message.contains("retry automatically"))
    }
}

class BackupQueueStatusTest {
    @Test
    fun remainingCountsTickedFolderBeforeScan() {
        // Screenshot case: new account, WhatsApp Video ticked (1 item),
        // nothing in Room yet.
        org.junit.Assert.assertEquals(
            1, BackupLogic.remainingEstimate(pending = 0, done = 0, selectedItems = 1),
        )
        // Already backed up items do not come back as remaining.
        org.junit.Assert.assertEquals(
            0, BackupLogic.remainingEstimate(pending = 0, done = 5, selectedItems = 5),
        )
        // Room pending wins when it knows more.
        org.junit.Assert.assertEquals(
            7, BackupLogic.remainingEstimate(pending = 7, done = 5, selectedItems = 5),
        )
    }

    @Test
    fun immediatelyNeverShowsFutureDueTime() {
        // Ticked folder, Wi-Fi present: due now, not "+15 minutes".
        org.junit.Assert.assertEquals(
            BackupLogic.BackupStatusKind.DueNow,
            BackupLogic.statusKind(
                BackupSchedule.Immediately, paused = false,
                foldersSelected = 1, remaining = 1, due = false,
                waits = emptyList(),
            ),
        )
        // Ticked folder, no Wi-Fi: waiting, named.
        org.junit.Assert.assertEquals(
            BackupLogic.BackupStatusKind.Waiting,
            BackupLogic.statusKind(
                BackupSchedule.Immediately, paused = false,
                foldersSelected = 1, remaining = 1, due = false,
                waits = listOf(BackupLogic.BackupWait.Wifi),
            ),
        )
        // Nothing remaining: up to date, no clock time.
        org.junit.Assert.assertEquals(
            BackupLogic.BackupStatusKind.ImmediatelyUpToDate,
            BackupLogic.statusKind(
                BackupSchedule.Immediately, paused = false,
                foldersSelected = 1, remaining = 0, due = true,
                waits = emptyList(),
            ),
        )
        // No folder ticked: say that, not a due time.
        org.junit.Assert.assertEquals(
            BackupLogic.BackupStatusKind.NoFolders,
            BackupLogic.statusKind(
                BackupSchedule.Immediately, paused = false,
                foldersSelected = 0, remaining = 0, due = true,
                waits = emptyList(),
            ),
        )
        // Daily still shows its next due time.
        org.junit.Assert.assertEquals(
            BackupLogic.BackupStatusKind.NextDue,
            BackupLogic.statusKind(
                BackupSchedule.Daily, paused = false,
                foldersSelected = 3, remaining = 2, due = false,
                waits = emptyList(),
            ),
        )
    }
}
