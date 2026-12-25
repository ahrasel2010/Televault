package app.televault

import app.televault.core.AccountLogic
import app.televault.core.FileMeta
import app.televault.core.ManualUploadEntry
import app.televault.core.ManualUploadQueueLogic
import app.televault.core.TransferLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Flood-wait patience (1.0.14): no retry cap, growing backoff,
 * pacing between files, countdown/resume maths, and the persisted
 * manual queue that survives an app kill during the wait.
 */
class FloodWaitLogicTest {

    @Test
    fun parsesAllTelegramRateLimitPhrasings() {
        assertEquals(842, TransferLogic.floodWaitSeconds("FLOOD_WAIT_842"))
        assertEquals(
            842,
            TransferLogic.floodWaitSeconds(
                "[429] Too Many Requests: retry after 842",
            ),
        )
        assertEquals(
            30,
            TransferLogic.floodWaitSeconds("SLOWMODE_WAIT_30"),
        )
        assertEquals(
            45,
            TransferLogic.floodWaitSeconds("retry after 45 seconds"),
        )
        // Rate limit without a number: sane default, not failure.
        assertEquals(
            TransferLogic.DEFAULT_FLOOD_WAIT_SECONDS,
            TransferLogic.floodWaitSeconds("[429] Too Many Requests"),
        )
        assertNull(TransferLogic.floodWaitSeconds("Chat not found"))
        assertNull(TransferLogic.floodWaitSeconds(null))
    }

    @Test
    fun backoffGrowsAndCapsWithoutRetryLimit() {
        // Telegram wait + margin 5/10/20/40/80, then capped 120.
        assertEquals(66, TransferLogic.retryDelaySeconds(61, 1))
        assertEquals(71, TransferLogic.retryDelaySeconds(61, 2))
        assertEquals(81, TransferLogic.retryDelaySeconds(61, 3))
        assertEquals(101, TransferLogic.retryDelaySeconds(61, 4))
        assertEquals(141, TransferLogic.retryDelaySeconds(61, 5))
        assertEquals(181, TransferLogic.retryDelaySeconds(61, 6))
        // Attempt 100 still waits patiently: there is no cap at
        // which the upload gives up and demands a Retry tap.
        assertEquals(181, TransferLogic.retryDelaySeconds(61, 100))
        assertEquals(5, TransferLogic.retryDelaySeconds(0, 1))
        assertEquals(120, TransferLogic.retryDelaySeconds(-10, 10))
    }

    @Test
    fun floodActionOnlyStopsForPauseOrCancel() {
        assertEquals(
            TransferLogic.FloodAction.WaitAndRetry,
            TransferLogic.floodAction(paused = false, cancelled = false),
        )
        assertEquals(
            TransferLogic.FloodAction.Paused,
            TransferLogic.floodAction(paused = true, cancelled = false),
        )
        assertEquals(
            TransferLogic.FloodAction.Cancelled,
            TransferLogic.floodAction(paused = false, cancelled = true),
        )
        assertEquals(
            TransferLogic.FloodAction.Cancelled,
            TransferLogic.floodAction(paused = true, cancelled = true),
        )
    }

    @Test
    fun resumeCountdownAndWakeMaths() {
        val now = 1_700_000_000_000L
        val resumeAt = TransferLogic.floodResumeAtMs(now, 842)
        assertEquals(now + 842_000L, resumeAt)
        assertEquals(
            842,
            TransferLogic.floodRemainingSeconds(resumeAt, now),
        )
        // Rounds up so the countdown never shows 0 early.
        assertEquals(
            1,
            TransferLogic.floodRemainingSeconds(now + 1, now),
        )
        assertEquals(
            0,
            TransferLogic.floodRemainingSeconds(now - 5_000, now),
        )
        // Wake-up fires after expiry plus the buffer.
        assertEquals(
            842_000L + TransferLogic.FLOOD_WAKE_BUFFER_MS,
            TransferLogic.floodWakeDelayMs(resumeAt, now),
        )
        assertEquals(
            TransferLogic.FLOOD_WAKE_BUFFER_MS,
            TransferLogic.floodWakeDelayMs(now - 60_000, now),
        )
    }

    @Test
    fun pacingBetweenFiles() {
        val now = 10_000L
        assertEquals(
            TransferLogic.UPLOAD_PACING_MS,
            TransferLogic.pacingRemainingMs(now, now),
        )
        assertEquals(
            500L,
            TransferLogic.pacingRemainingMs(now, now + 1_000),
        )
        assertEquals(
            0L,
            TransferLogic.pacingRemainingMs(
                now, now + TransferLogic.UPLOAD_PACING_MS,
            ),
        )
        // First file of a queue never waits.
        assertEquals(0L, TransferLogic.pacingRemainingMs(0, now))
        assertTrue(TransferLogic.UPLOAD_PACING_MS in 500..3_000)
    }

    @Test
    fun floodUploadMessageIsHonest() {
        val queued = TransferLogic.floodUploadMessage(
            remainingSeconds = 842,
            resumeClock = "3:45 PM",
            queueRemaining = 5,
            canCloseApp = true,
        )
        assertTrue(queued.contains("14:02"))
        assertTrue(queued.contains("3:45 PM"))
        assertTrue(queued.contains("No need to tap Retry"))
        assertTrue(queued.contains("5 file(s) still queued"))
        assertTrue(queued.contains("close the app"))
        assertTrue(queued.contains("Pause/Cancel still work"))

        val oneOff = TransferLogic.floodUploadMessage(
            remainingSeconds = 65,
            resumeClock = "3:45 PM",
            queueRemaining = 0,
            canCloseApp = false,
        )
        assertTrue(oneOff.contains("1:05"))
        assertTrue(oneOff.contains("Keep the app open"))
        assertFalse(oneOff.contains("still queued"))
    }

    @Test
    fun countdownFormatsHours() {
        assertEquals("0:09", TransferLogic.formatCountdown(9))
        assertEquals("14:02", TransferLogic.formatCountdown(842))
        assertEquals("1:02:05", TransferLogic.formatCountdown(3_725))
    }

    private fun entry(
        id: String,
        slotId: String = "slot1",
        accountId: String = "12345",
        started: Boolean = false,
    ) = ManualUploadEntry(
        id = id,
        filePath = "/data/manual-uploads/$id-ছবি 1.jpg",
        meta = FileMeta(
            name = "ছবি\t1.jpg",
            sizeBytes = 123_456,
            sha256 = "a".repeat(64),
            epochSeconds = 1_700_000_000,
            mimeType = "image/jpeg",
            durationSeconds = 0,
            relativePath = "sub/dir",
        ),
        chatId = -1001234567890L,
        slotId = slotId,
        accountId = accountId,
        enqueuedAtMs = 1_700_000_000_000L,
        started = started,
    )

    @Test
    fun persistedQueueRoundTrips() {
        val entries = listOf(
            entry("id-1"),
            entry("id-2", slotId = "slot2", started = true),
        )
        val decoded = ManualUploadQueueLogic.decode(
            ManualUploadQueueLogic.encode(entries),
        )
        assertEquals(entries, decoded)
        assertEquals(
            listOf(entries[0]),
            ManualUploadQueueLogic.forSlot(decoded, "slot1"),
        )
        assertTrue(ManualUploadQueueLogic.decode(null).isEmpty())
        assertTrue(ManualUploadQueueLogic.decode("").isEmpty())
        // Malformed lines drop, good lines survive.
        val mixed = "garbage\n" +
            ManualUploadQueueLogic.encode(listOf(entries[0]))
        assertEquals(
            listOf(entries[0]),
            ManualUploadQueueLogic.decode(mixed),
        )
    }

    @Test
    fun queuedFilesNeverLandInAnotherAccount() {
        val mine = entry("id-1", slotId = "slot1", accountId = "12345")
        assertTrue(
            ManualUploadQueueLogic.belongsToActiveAccount(
                mine, "slot1", "12345",
            ),
        )
        assertFalse(
            ManualUploadQueueLogic.belongsToActiveAccount(
                mine, "slot2", "12345",
            ),
        )
        assertFalse(
            ManualUploadQueueLogic.belongsToActiveAccount(
                mine, "slot1", "99999",
            ),
        )
        // Placeholder stamp (enqueued before the id was known) is
        // accepted for its own slot only.
        val placeholder = entry(
            "id-2", slotId = "slot1",
            accountId = AccountLogic.PLACEHOLDER,
        )
        assertTrue(
            ManualUploadQueueLogic.belongsToActiveAccount(
                placeholder, "slot1", "12345",
            ),
        )
        assertFalse(
            ManualUploadQueueLogic.belongsToActiveAccount(
                placeholder, "slot2", "12345",
            ),
        )
    }
}
