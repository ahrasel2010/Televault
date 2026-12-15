package app.televault

import app.televault.core.BackupLogic
import app.televault.core.FileManagerLogic
import app.televault.core.FolderInfo
import app.televault.core.Phase3Logic
import app.televault.core.Registry
import app.televault.core.SplitLogic
import app.televault.data.SecretStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Regression tests for the Phase 4 audit fixes (pure logic parts). */
class SecretStoreAliasTest {
    @Test
    fun `each slot gets its own keystore alias`() {
        assertEquals(
            "televault_master_key_slot1",
            SecretStore.keyAliasForSlot("slot1"),
        )
        assertEquals(
            "televault_master_key_slot2",
            SecretStore.keyAliasForSlot("slot2"),
        )
        assertTrue(
            SecretStore.keyAliasForSlot("slot1") !=
                SecretStore.keyAliasForSlot("slot2"),
        )
    }

    @Test
    fun `alias is sanitised and never the legacy shared alias`() {
        assertEquals(
            "televault_master_key_slot1",
            SecretStore.keyAliasForSlot("SLOT1"),
        )
        assertTrue(
            SecretStore.keyAliasForSlot("../evil") != "televault_master_key",
        )
        assertEquals(
            "televault_master_key_main",
            SecretStore.keyAliasForSlot(""),
        )
    }
}

class RegistryReconcileTest {
    private fun folder(id: Long, name: String = "F$id") =
        FolderInfo(id, name, 0, FolderInfo.KIND_FOLDER)

    @Test
    fun `tombstoned registry folder is not resurrected`() {
        val result = Registry.reconcile(
            local = emptyList(),
            registry = listOf(folder(1), folder(2)),
            tombstonedChatIds = setOf(1L),
            deadChatIds = emptySet(),
        )
        assertEquals(listOf(2L), result.foldersToUpsert.map { it.chatId })
        assertTrue(result.registryNeedsRewrite)
    }

    @Test
    fun `dead channel is dropped locally and from registry`() {
        val result = Registry.reconcile(
            local = listOf(folder(1), folder(2)),
            registry = listOf(folder(1), folder(2)),
            tombstonedChatIds = emptySet(),
            deadChatIds = setOf(2L),
        )
        assertEquals(listOf(1L), result.foldersToUpsert.map { it.chatId })
        assertEquals(listOf(2L), result.localChatIdsToDelete)
        assertTrue(result.registryNeedsRewrite)
    }

    @Test
    fun `local only folder is kept and flags rewrite`() {
        val result = Registry.reconcile(
            local = listOf(folder(1), folder(3)),
            registry = listOf(folder(1)),
            tombstonedChatIds = emptySet(),
            deadChatIds = emptySet(),
        )
        assertEquals(listOf(1L), result.foldersToUpsert.map { it.chatId })
        assertTrue(result.localChatIdsToDelete.isEmpty())
        assertTrue(result.registryNeedsRewrite)
    }

    @Test
    fun `merge preserves vault and decoy when local rows missing`() {
        val existing = listOf(
            folder(1),
            FolderInfo(10, "TV-aaa", 0, FolderInfo.KIND_VAULT),
            FolderInfo(11, "TV-bbb", 0, FolderInfo.KIND_DECOY),
        )
        val merged = Registry.mergeForPersist(
            localFolders = listOf(folder(1)),
            localVaults = emptyList(),
            existingRegistry = existing,
        )
        assertEquals(setOf(1L, 10L, 11L), merged.map { it.chatId }.toSet())
    }

    @Test
    fun `merge keeps registry folders not loaded locally, drops tombstoned`() {
        val merged = Registry.mergeForPersist(
            localFolders = emptyList(),
            localVaults = listOf(FolderInfo(20, "TV-ccc", 0, FolderInfo.KIND_VAULT)),
            existingRegistry = listOf(
                folder(1),
                folder(2),
                FolderInfo(10, "TV-aaa", 0, FolderInfo.KIND_VAULT),
            ),
            tombstonedChatIds = setOf(2L),
        )
        // Folder 1 preserved, folder 2 tombstoned away, local vault
        // replaces the registry vault entry.
        assertEquals(setOf(1L, 20L), merged.map { it.chatId }.toSet())
    }
}

class TombstoneLogicTest {
    @Test
    fun `tombstone for target folder always blocks`() {
        assertTrue(
            BackupLogic.tombstoneBlocks(listOf(5L), 5L, liveCopyExists = true),
        )
        assertTrue(
            BackupLogic.tombstoneBlocks(listOf(0L), 5L, liveCopyExists = true),
        )
    }

    @Test
    fun `tombstone elsewhere blocks fresh upload but not copy of live file`() {
        assertTrue(
            BackupLogic.tombstoneBlocks(listOf(9L), 5L, liveCopyExists = false),
        )
        assertFalse(
            BackupLogic.tombstoneBlocks(listOf(9L), 5L, liveCopyExists = true),
        )
        assertFalse(
            BackupLogic.tombstoneBlocks(emptyList(), 5L, liveCopyExists = false),
        )
    }

    @Test
    fun `done row needs folder and indexed hash`() {
        assertTrue(BackupLogic.doneStillValid(5, setOf(5L), hashInIndex = true))
        assertFalse(BackupLogic.doneStillValid(5, setOf(6L), hashInIndex = true))
        assertFalse(BackupLogic.doneStillValid(5, setOf(5L), hashInIndex = false))
        assertTrue(BackupLogic.doneStillValid(0, emptySet(), hashInIndex = true))
    }
}

class SplitGenerationTest {
    private fun part(index: Int, total: Int, size: Long, partSize: Long, msg: Long) =
        SplitLogic.PartCandidate(index, total, size, partSize, msg)

    @Test
    fun `exact part set rejects gaps and extras`() {
        assertTrue(SplitLogic.isExactPartSet(listOf(1, 2, 3), 3))
        assertFalse(SplitLogic.isExactPartSet(listOf(1, 2, 4), 3))
        assertFalse(SplitLogic.isExactPartSet(listOf(1, 2), 3))
        assertFalse(SplitLogic.isExactPartSet(listOf(1, 2, 3, 4), 3))
        assertFalse(SplitLogic.isExactPartSet(emptyList(), 0))
    }

    @Test
    fun `complete generation wins over incomplete other threshold`() {
        // Same file: complete 2-part generation + stray part of a
        // 3-part generation. Must not merge into a 3-part group.
        val chosen = SplitLogic.selectGeneration(
            listOf(
                part(1, 2, 100, 60, 10),
                part(2, 2, 100, 40, 11),
                part(1, 3, 100, 34, 20),
                part(2, 3, 100, 33, 21),
            ),
        )
        assertEquals(listOf(1, 2), chosen.map { it.partIndex })
        assertTrue(chosen.all { it.totalParts == 2 })
    }

    @Test
    fun `duplicate part index collapses to earliest message`() {
        val chosen = SplitLogic.selectGeneration(
            listOf(
                part(1, 2, 100, 60, 12),
                part(1, 2, 100, 60, 10),
                part(2, 2, 100, 40, 11),
            ),
        )
        assertEquals(listOf(10L, 11L), chosen.map { it.messageId })
    }
}

class SanitizeDownloadNameTest {
    @Test
    fun `path traversal is stripped to one segment`() {
        assertEquals("passwd", Phase3Logic.sanitizeDownloadName("../../etc/passwd"))
        assertEquals("evil.txt", Phase3Logic.sanitizeDownloadName("..\\..\\evil.txt"))
        assertEquals("file", Phase3Logic.sanitizeDownloadName(".."))
        assertEquals("file", Phase3Logic.sanitizeDownloadName(""))
        assertEquals("file", Phase3Logic.sanitizeDownloadName(null))
        assertEquals("photo.jpg", Phase3Logic.sanitizeDownloadName("/a/b/photo.jpg"))
    }

    @Test
    fun `unicode names survive and extension survives truncation`() {
        assertEquals(
            "ছবি.jpg",
            Phase3Logic.sanitizeDownloadName("ছবি.jpg"),
        )
        val long = "a".repeat(200) + ".mp4"
        val clean = Phase3Logic.sanitizeDownloadName(long)
        assertTrue(clean.length <= 120)
        assertTrue(clean.endsWith(".mp4"))
    }

    @Test
    fun `safe child stays inside the directory`() {
        val dir = Files.createTempDirectory("tv-test").toFile()
        try {
            val child = Phase3Logic.safeChildFile(dir, "../../evil.txt")
            assertEquals(dir.canonicalFile, child?.canonicalFile?.parentFile)
            assertEquals("evil.txt", child?.name)
        } finally {
            dir.deleteRecursively()
        }
    }
}

class WalkNoCyclesTest {
    @Test
    fun `symlink cycle does not loop or duplicate`() {
        val root = Files.createTempDirectory("tv-walk").toFile()
        try {
            val sub = File(root, "sub").apply { mkdirs() }
            File(root, "a.txt").writeText("a")
            File(sub, "b.txt").writeText("b")
            val linkMade = runCatching {
                Files.createSymbolicLink(
                    File(sub, "loop").toPath(), root.toPath(),
                )
            }.isSuccess
            val walked = FileManagerLogic.walkFilesNoCycles(root)
            assertEquals(
                listOf("a.txt", "sub/b.txt"),
                walked.map { it.relativePath },
            )
            assertTrue(linkMade || walked.size == 2)
        } finally {
            // Delete the symlink itself first so cleanup cannot follow it.
            File(root, "sub/loop").delete()
            root.deleteRecursively()
        }
    }

    @Test
    fun `non directory walks to nothing`() {
        assertTrue(FileManagerLogic.walkFilesNoCycles(File("/nonexistent-tv")).isEmpty())
        assertNull(null)
    }
}
