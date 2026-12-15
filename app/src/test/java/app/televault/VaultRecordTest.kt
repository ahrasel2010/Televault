package app.televault

import app.televault.core.FolderInfo
import app.televault.core.Registry
import app.televault.vault.VaultFileMeta
import app.televault.vault.VaultItemRecord
import app.televault.vault.VaultKeyHeader
import app.televault.vault.VaultPartRef
import app.televault.vault.VaultRecordCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VaultRecordTest {

    private fun sampleRecord() = VaultItemRecord(
        itemId = "abc-123",
        meta = VaultFileMeta(
            name = "ছবি (1).jpg",
            mimeType = "image/jpeg",
            sizeBytes = 123456,
            sha256 = "a".repeat(64),
            createdAtMs = 1700000000000,
            album = "Camera",
            relativePath = "DCIM/Camera",
            durationSeconds = 0,
            originalPath = "/storage/emulated/0/DCIM/Camera/ছবি (1).jpg",
        ),
        encryptedSize = 123999,
        encryptedSha256 = "b".repeat(64),
        messageId = 42,
        tdFileId = 7,
        thumbMessageId = 43,
        thumbTdFileId = 8,
        thumbSha256 = "c".repeat(64),
        trashedAtMs = 0,
        updatedAtMs = 1700000001000,
        sourceKind = "phone",
    )

    @Test
    fun recordRoundTrip() {
        val record = sampleRecord()
        assertEquals(record, VaultRecordCodec.decode(VaultRecordCodec.encode(record)))
    }

    @Test
    fun splitRecordRoundTrip() {
        val record = sampleRecord().copy(
            messageId = 0,
            tdFileId = 0,
            parts = listOf(
                VaultPartRef(1, 2, 100, 11, 1900000000, "d".repeat(64)),
                VaultPartRef(2, 2, 101, 12, 500, "e".repeat(64)),
            ),
        )
        val decoded = VaultRecordCodec.decode(VaultRecordCodec.encode(record))
        assertEquals(record, decoded)
        assertTrue(decoded!!.isSplit)
        assertEquals(listOf(100L, 101L, 43L), decoded.allMessageIds)
    }

    @Test
    fun manifestRoundTrip() {
        val records = listOf(
            sampleRecord(),
            sampleRecord().copy(itemId = "xyz", trashedAtMs = 99),
        )
        assertEquals(
            records,
            VaultRecordCodec.decodeManifest(
                VaultRecordCodec.encodeManifest(records),
            ),
        )
        assertEquals(emptyList<VaultItemRecord>(),
            VaultRecordCodec.decodeManifest(""))
    }

    @Test
    fun keyHeaderRoundTrip() {
        val header = VaultKeyHeader.encode("wrappedPin==", "wrappedRec==")
        assertEquals(
            "wrappedPin==" to "wrappedRec==",
            VaultKeyHeader.decode(header),
        )
        assertNull(VaultKeyHeader.decode("hello"))
        assertNull(VaultKeyHeader.decode(null))
        assertNull(VaultKeyHeader.decode("TVVAULT1\nrecovery=only"))
    }

    @Test
    fun registryKindRoundTripAndBackwardCompatible() {
        val folders = listOf(
            FolderInfo(1, "Photos", 100),
            FolderInfo(2, "TV-abcd1234", 101, FolderInfo.KIND_VAULT),
            FolderInfo(3, "TV-efgh5678", 102, FolderInfo.KIND_DECOY),
        )
        assertEquals(folders, Registry.decode(Registry.encode(folders)))
        // Old Phase 1-3 registry entries have no kind: default folder.
        val legacy = Registry.decode(
            "TVREG1\n{\"v\":1,\"folders\":[{\"chatId\":9,\"name\":\"Old\",\"createdAt\":5}]}",
        )
        assertEquals(FolderInfo.KIND_FOLDER, legacy!!.single().kind)
        // Unknown kinds are treated as normal folders, never Vaults.
        val weird = Registry.decode(
            "TVREG1\n{\"v\":1,\"folders\":[{\"chatId\":9,\"name\":\"X\",\"createdAt\":5,\"kind\":\"evil\"}]}",
        )
        assertEquals(FolderInfo.KIND_FOLDER, weird!!.single().kind)
    }

    @Test
    fun manifestTombstonesRoundTrip() {
        val record = sampleRecord()
        val text = VaultRecordCodec.encodeManifest(
            listOf(record),
            mapOf("deleted-1" to 1700000001000L, "deleted 2" to 5L),
        )
        assertEquals(
            listOf(record),
            VaultRecordCodec.decodeManifest(text),
        )
        assertEquals(
            mapOf("deleted-1" to 1700000001000L, "deleted 2" to 5L),
            VaultRecordCodec.decodeTombstones(text),
        )
        // Tombstone-only manifest (all files deleted).
        val only = VaultRecordCodec.encodeManifest(
            emptyList(), mapOf("x" to 9L),
        )
        assertTrue(VaultRecordCodec.decodeManifest(only).isEmpty())
        assertEquals(mapOf("x" to 9L), VaultRecordCodec.decodeTombstones(only))
    }

    @Test
    fun corruptRecordRejected() {
        val good = VaultRecordCodec.encode(sampleRecord())
        assertNull(
            VaultRecordCodec.decode(good.replace("size=123456", "size=-1")),
        )
        assertNull(
            VaultRecordCodec.decode(
                good.replace("trashed=0", "trashed=-5"),
            ),
        )
    }

    @Test
    fun keyHeaderStrict() {
        assertNull(VaultKeyHeader.decode("TVVAULT1pin=a\nrecovery=b"))
        assertNull(
            VaultKeyHeader.decode("TVVAULT1\npin=a\npin=b\nrecovery=c"),
        )
        assertNull(VaultKeyHeader.decode("TVVAULT1\npin=a\nrecovery="))
    }
}
