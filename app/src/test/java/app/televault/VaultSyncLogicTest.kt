package app.televault

import app.televault.vault.VaultFileMeta
import app.televault.vault.VaultHistoryRef
import app.televault.vault.VaultItemRecord
import app.televault.vault.VaultKeyHeader
import app.televault.vault.VaultPartRef
import app.televault.vault.VaultSyncLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VaultSyncLogicTest {

    private fun record(
        id: String,
        updatedAtMs: Long = 100,
        messageId: Long = 42,
        tdFileId: Int = 7,
        parts: List<VaultPartRef> = emptyList(),
        thumbMessageId: Long = 0,
        thumbTdFileId: Int = 0,
    ) = VaultItemRecord(
        itemId = id,
        meta = VaultFileMeta(
            name = "$id.jpg",
            mimeType = "image/jpeg",
            sizeBytes = 10,
            sha256 = "a".repeat(64),
            createdAtMs = 1,
        ),
        encryptedSize = 20,
        encryptedSha256 = "b".repeat(64),
        messageId = messageId,
        tdFileId = tdFileId,
        parts = parts,
        thumbMessageId = thumbMessageId,
        thumbTdFileId = thumbTdFileId,
        updatedAtMs = updatedAtMs,
    )

    @Test
    fun tombstoneAlwaysWinsOverNewerRecord() {
        // Move-out/delete on one phone, rename (newer updatedAtMs)
        // on a stale phone: the ghost must not resurrect.
        val local = listOf(record("gone", updatedAtMs = 9_999))
        val remote = listOf(record("gone", updatedAtMs = 9_999))
        val merged = VaultSyncLogic.mergeRecords(
            local, remote, mapOf("gone" to 100L),
        )
        assertTrue(merged.isEmpty())
    }

    @Test
    fun mergeKeepsNewestAndLocalPending() {
        val pending = record("pending", messageId = 0, tdFileId = 0)
        val merged = VaultSyncLogic.mergeRecords(
            local = listOf(record("a", updatedAtMs = 10), pending),
            remote = listOf(
                record("a", updatedAtMs = 20),
                // Pending-looking remote record from another phone
                // (legacy manifest) is ignored.
                record("other-pending", messageId = 0, tdFileId = 0),
            ),
            tombstones = emptyMap(),
            localPendingIds = setOf("pending"),
        )
        assertEquals(setOf("a", "pending"), merged.map { it.itemId }.toSet())
        assertEquals(20L, merged.first { it.itemId == "a" }.updatedAtMs)
    }

    @Test
    fun manifestRecordsExcludePending() {
        val done = record("done")
        val pending = record("pending", messageId = 0, tdFileId = 0)
        val flagged = record("flagged")
        assertEquals(
            listOf(done),
            VaultSyncLogic.manifestRecords(
                listOf(done, pending, flagged),
                pendingIds = setOf("flagged"),
            ),
        )
    }

    @Test
    fun newestKeyHeaderAndManifestWin() {
        val oldHeader = VaultHistoryRef(
            messageId = 5, caption = null,
            text = VaultKeyHeader.encode("oldPin", "oldRec"),
            tdFileId = 0, dateEpochSeconds = 100,
        )
        val newHeader = VaultHistoryRef(
            messageId = 9, caption = null,
            text = VaultKeyHeader.encode("newPin", "newRec"),
            tdFileId = 0, dateEpochSeconds = 200,
        )
        // History order must not matter; stored id (5) is stale.
        val picked = VaultSyncLogic.newestKeyHeader(
            listOf(oldHeader, newHeader),
        )
        assertEquals(9L, picked!!.first.messageId)
        assertEquals("newPin" to "newRec", picked.second)

        val manifests = listOf(
            VaultHistoryRef(3, "tvv1:manifest", null, 30, 100),
            VaultHistoryRef(8, "tvv1:manifest", null, 80, 300),
            VaultHistoryRef(9, "tvv1:manifest", null, 0, 400),
        )
        assertEquals(
            8L,
            VaultSyncLogic.newestManifest(manifests, "tvv1:manifest")
                ?.messageId,
        )
        assertNull(
            VaultSyncLogic.newestManifest(emptyList(), "tvv1:manifest"),
        )
    }

    @Test
    fun remapTdFileIdsByMessageIdAndCaption() {
        val split = record(
            "split",
            messageId = 0,
            tdFileId = 0,
            parts = listOf(
                VaultPartRef(1, 2, 100, 11, 10, "c"),
                VaultPartRef(2, 2, 101, 12, 10, "d"),
            ),
            thumbMessageId = 55,
            thumbTdFileId = 66,
        )
        val history = listOf(
            // Part 1 matched by messageId.
            VaultHistoryRef(100, "tvv1:part:split:1/2", null, 901, 10),
            // Part 2 message id changed (re-upload): caption match,
            // newest caption wins.
            VaultHistoryRef(102, "tvv1:part:split:2/2", null, 902, 20),
            VaultHistoryRef(103, "tvv1:part:split:2/2", null, 903, 30),
            VaultHistoryRef(55, "tvv1:thumb:split", null, 955, 10),
        )
        val remapped = VaultSyncLogic.remapTdFileIds(
            split, history, "tvv1:item:", "tvv1:part:", "tvv1:thumb:",
        )
        assertEquals(901, remapped.parts[0].tdFileId)
        assertEquals(103L, remapped.parts[1].messageId)
        assertEquals(903, remapped.parts[1].tdFileId)
        assertEquals(955, remapped.thumbTdFileId)

        val single = record("one", messageId = 42, tdFileId = 7)
        val remappedSingle = VaultSyncLogic.remapTdFileIds(
            single,
            listOf(VaultHistoryRef(42, "tvv1:item:one", null, 777, 10)),
            "tvv1:item:", "tvv1:part:", "tvv1:thumb:",
        )
        assertEquals(777, remappedSingle.tdFileId)
        // No history: unchanged.
        assertEquals(
            single,
            VaultSyncLogic.remapTdFileIds(
                single, emptyList(),
                "tvv1:item:", "tvv1:part:", "tvv1:thumb:",
            ),
        )
    }

    @Test
    fun mergeTombstonesKeepsNewestAndPrunes() {
        val merged = VaultSyncLogic.mergeTombstones(
            mapOf("a" to 100L, "old" to 1L),
            mapOf("a" to 50L, "b" to 200L),
            cutoffMs = 10L,
        )
        assertEquals(mapOf("a" to 100L, "b" to 200L), merged)
    }
}
