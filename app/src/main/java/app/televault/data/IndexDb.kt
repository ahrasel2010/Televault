package app.televault.data

import android.content.Context
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "folders", primaryKeys = ["accountId", "chatId"])
data class FolderEntity(
    val chatId: Long,
    val name: String,
    val createdAtEpochSeconds: Long = 0,
    /** Owning Telegram account (user id), or "default" placeholder. */
    @ColumnInfo(defaultValue = "'default'") val accountId: String = "default",
    /** Album cover: messageId of the chosen photo in this folder, 0 = auto. */
    @ColumnInfo(defaultValue = "0") val coverMessageId: Long = 0,
    @ColumnInfo(defaultValue = "NULL") val coverThumbPath: String? = null,
    /** "Make available offline" for the whole folder. */
    @ColumnInfo(defaultValue = "0") val offline: Boolean = false,
    /** Folder channel shared with a friend (member/invite). */
    @ColumnInfo(defaultValue = "0") val shared: Boolean = false,
)

/** One Telegram account known to the app (Phase 3 multi-account). */
@Entity(tableName = "accounts")
data class AccountEntity(
    /** Local slot id ("slot1" = original account, then slot2, …). */
    @PrimaryKey val slotId: String,
    /** Telegram user id as text, "" until first login completes. */
    val userId: String = "",
    val displayName: String = "",
    val addedAtMs: Long = 0,
    /** Auto Backup uploads into this account. */
    @ColumnInfo(defaultValue = "0") val backupTarget: Boolean = false,
)

@Entity(tableName = "files", primaryKeys = ["accountId", "chatId", "messageId"])
data class FileEntity(
    val chatId: Long,
    val messageId: Long,
    val name: String,
    val sizeBytes: Long,
    val sha256: String,
    val mimeType: String,
    val epochSeconds: Long,
    val tdFileId: Int,
    val thumbTdFileId: Int = 0,
    val localPath: String? = null,
    val thumbPath: String? = null,
    val durationSeconds: Int = 0,
    /**
     * Split upload: a >threshold file is ONE gallery item backed by
     * [partCount] part messages (see file_parts). Regular files are
     * 1 of 1. [partsPresent] < [partCount] means the group is incomplete
     * (upload interrupted); it must not count as backed up, and a later
     * Trash/delete must remove every part in file_parts together.
     */
    @ColumnInfo(defaultValue = "1") val partCount: Int = 1,
    @ColumnInfo(defaultValue = "1") val partsPresent: Int = 1,
    /** Subfolder path for folder uploads ("sub/inner"), else empty. */
    @ColumnInfo(defaultValue = "''") val relativePath: String = "",
    @ColumnInfo(defaultValue = "'default'") val accountId: String = "default",
    /** Trash: when the user deleted it (ms), 0 = not in Trash. The
     *  Telegram message stays until restore or permanent delete. */
    @ColumnInfo(defaultValue = "0") val trashedAtMs: Long = 0,
    /** "Make available offline": keep a local copy on this phone. */
    @ColumnInfo(defaultValue = "0") val offline: Boolean = false,
    /**
     * MediaStore URI of the copy saved to the phone gallery /
     * Download folder by Restore or "Save to gallery" (1.0.4).
     * The marker that stops a re-run copying the same file twice;
     * verified (exists + size) before it is trusted.
     */
    @ColumnInfo(defaultValue = "NULL") val savedUri: String? = null,
)

/** One uploaded part of a split file, as found in a folder channel. */
@Entity(tableName = "file_parts", primaryKeys = ["accountId", "chatId", "groupSha256", "partIndex"])
data class FilePartEntity(
    val chatId: Long,
    val groupSha256: String,
    val partIndex: Int,
    val totalParts: Int,
    val messageId: Long,
    val tdFileId: Int,
    val partSizeBytes: Long,
    val partSha256: String,
    @ColumnInfo(defaultValue = "'default'") val accountId: String = "default",
)

/**
 * Auto Backup progress for one split file: which parts are already on
 * Telegram. Survives app kill, so finished parts never upload again.
 */
@Entity(tableName = "backup_parts", primaryKeys = ["accountId", "mediaKey", "partIndex"])
data class BackupPartEntity(
    val mediaKey: String,
    val partIndex: Int,
    val totalParts: Int,
    val messageId: Long,
    val partSha256: String,
    val updatedAtMs: Long = 0,
    @ColumnInfo(defaultValue = "'default'") val accountId: String = "default",
)

/** Lifecycle of one MediaStore photo/video in Auto Backup. */
object BackupItemState {
    const val PENDING = "pending"
    const val UPLOADING = "uploading"
    const val DONE = "done"
    const val FAILED = "failed"
    /** User deleted the backed-up file from Gallery: never re-upload it. */
    const val DELETED = "deleted"
}

/**
 * One phone photo/video tracked by Auto Backup. Identity is
 * [mediaKey] = "<volume>:<MediaStore id>"; if the id changes (file moved,
 * MediaStore rebuilt) the SHA-256 still recognises the content, so it is
 * never uploaded twice. Rows survive app kill / phone restart, which is
 * what makes the upload queue resumable.
 */
@Entity(tableName = "backup_items", primaryKeys = ["accountId", "mediaKey"])
data class BackupItemEntity(
    val mediaKey: String,
    val mediaId: Long,
    val volume: String,
    val uri: String,
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val dateModifiedSeconds: Long,
    val dateTakenMs: Long,
    val bucketId: Long,
    val bucketName: String,
    /** "Photo" or "Video" (MediaKind name); the two never share a folder. */
    val kind: String,
    /** Target TeleVault folder (channel) name, from the mapping table. */
    val folderName: String,
    val folderChatId: Long = 0,
    val sha256: String? = null,
    val state: String = BackupItemState.PENDING,
    val attempts: Int = 0,
    val lastError: String? = null,
    val messageId: Long = 0,
    val updatedAtMs: Long = 0,
    @ColumnInfo(defaultValue = "'default'") val accountId: String = "default",
)

/**
 * Source-folder -> TeleVault-folder mapping, keyed by
 * "<volume>|<bucketId>|<kind>". Stored so the folder name (including any
 * " (2)" disambiguation) is stable across runs and restarts.
 */
@Entity(tableName = "backup_folders", primaryKeys = ["accountId", "folderKey"])
data class BackupFolderEntity(
    val folderKey: String,
    val bucketId: Long,
    val bucketName: String,
    val kind: String,
    val folderName: String,
    val chatId: Long = 0,
    @ColumnInfo(defaultValue = "'default'") val accountId: String = "default",
)

/**
 * Phase 4 Vault header row: one per (account, kind) where kind is
 * "vault" (real) or "decoy". Wrapped keys are ciphertext (Argon2id
 * KEK + AES-GCM); the master key itself is never stored. The same
 * wrapped keys also live in a text message in the Vault channel, so
 * a new phone can unlock with PIN/Recovery Key alone.
 */
@Entity(tableName = "vaults", primaryKeys = ["accountId", "kind"])
data class VaultEntity(
    val accountId: String,
    val kind: String,
    val chatId: Long,
    val keyMessageId: Long = 0,
    val manifestMessageId: Long = 0,
    val wrappedPin: String = "",
    val wrappedRecovery: String = "",
    val createdAtMs: Long = 0,
)

/**
 * One Vault file. [recordCipher] is the whole record (name, mime,
 * album, message ids, part list, thumbnail id, original path)
 * encrypted with the Vault master key and Base64-encoded: the local
 * database reveals nothing about Vault contents while locked.
 */
@Entity(tableName = "vault_items", primaryKeys = ["accountId", "kind", "itemId"])
data class VaultItemEntity(
    val accountId: String,
    val kind: String,
    val itemId: String,
    val recordCipher: String,
    /** Vault Trash: 0 = live, else when trashed (ms). */
    @ColumnInfo(defaultValue = "0") val trashedAtMs: Long = 0,
    /** 1 while a split upload is incomplete and can be resumed. */
    @ColumnInfo(defaultValue = "0") val pending: Boolean = false,
    val updatedAtMs: Long = 0,
)

/** Uploaded parts of an incomplete split Vault file (resume state). */
@Entity(
    tableName = "vault_parts",
    primaryKeys = ["accountId", "kind", "itemId", "partIndex"],
)
data class VaultPartEntity(
    val accountId: String,
    val kind: String,
    val itemId: String,
    val partIndex: Int,
    val totalParts: Int,
    val messageId: Long,
    val tdFileId: Int,
    val partSizeBytes: Long,
    @ColumnInfo(defaultValue = "''") val sha256: String = "",
)

/**
 * Phase 5 People: one face group. [centroid] is the L2-normalised mean
 * embedding (FaceLogic codec) used to assign new faces; it is recomputed
 * after merge/remove. Names/hidden are the user's corrections and are
 * never overwritten by a scan. Account-scoped like every other row, so
 * switching Telegram account never mixes people groups.
 */
@Entity(tableName = "people", primaryKeys = ["accountId", "personId"])
data class PersonEntity(
    val personId: String,
    @ColumnInfo(defaultValue = "'default'") val accountId: String = "default",
    @ColumnInfo(defaultValue = "''") val name: String = "",
    @ColumnInfo(defaultValue = "0") val hidden: Boolean = false,
    @ColumnInfo(defaultValue = "''") val coverFaceId: String = "",
    val centroid: ByteArray? = null,
    @ColumnInfo(defaultValue = "0") val faceCount: Int = 0,
    @ColumnInfo(defaultValue = "0") val createdAtMs: Long = 0,
    @ColumnInfo(defaultValue = "0") val updatedAtMs: Long = 0,
) {
    // ByteArray in a data class: identity equals/hashCode would break
    // Flow distinct checks, so compare contents.
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PersonEntity) return false
        return personId == other.personId && accountId == other.accountId &&
            name == other.name && hidden == other.hidden &&
            coverFaceId == other.coverFaceId &&
            (centroid?.contentEquals(other.centroid ?: ByteArray(0))
                ?: (other.centroid == null)) &&
            faceCount == other.faceCount &&
            createdAtMs == other.createdAtMs &&
            updatedAtMs == other.updatedAtMs
    }

    override fun hashCode(): Int {
        var result = personId.hashCode()
        result = 31 * result + accountId.hashCode()
        result = 31 * result + name.hashCode()
        result = 31 * result + hidden.hashCode()
        result = 31 * result + coverFaceId.hashCode()
        result = 31 * result + (centroid?.contentHashCode() ?: 0)
        result = 31 * result + faceCount
        return result
    }
}

/**
 * One detected face in one phone photo/video. A group photo has one
 * row per person, so it appears in every person's group. [excluded]
 * rows are faces the user removed as wrong: kept (unassigned) so a
 * rescan does not put them back. BBox is normalised 0..1 of the
 * upright image, for cover crops. Vault media never gets a row: the
 * scan only reads MediaStore, Vault files are not in MediaStore.
 */
@Entity(
    tableName = "faces",
    primaryKeys = ["accountId", "faceId"],
    indices = [
        androidx.room.Index(value = ["accountId", "personId"]),
        androidx.room.Index(value = ["accountId", "mediaKey"]),
    ],
)
data class FaceEntity(
    val faceId: String,
    @ColumnInfo(defaultValue = "'default'") val accountId: String = "default",
    @ColumnInfo(defaultValue = "''") val personId: String = "",
    val mediaKey: String,
    val uri: String,
    @ColumnInfo(defaultValue = "''") val displayName: String = "",
    /** "Photo" or "Video" (MediaKind name). */
    @ColumnInfo(defaultValue = "'Photo'") val kind: String = "Photo",
    @ColumnInfo(defaultValue = "0") val bboxLeft: Float = 0f,
    @ColumnInfo(defaultValue = "0") val bboxTop: Float = 0f,
    @ColumnInfo(defaultValue = "0") val bboxRight: Float = 0f,
    @ColumnInfo(defaultValue = "0") val bboxBottom: Float = 0f,
    /** FaceLogic-encoded 128-d embedding. */
    val embedding: ByteArray? = null,
    /** Cover quality score (face size); bigger is better. */
    @ColumnInfo(defaultValue = "0") val quality: Float = 0f,
    @ColumnInfo(defaultValue = "0") val dateTakenMs: Long = 0,
    @ColumnInfo(defaultValue = "0") val excluded: Boolean = false,
    @ColumnInfo(defaultValue = "0") val createdAtMs: Long = 0,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is FaceEntity) return false
        return faceId == other.faceId && accountId == other.accountId &&
            personId == other.personId && mediaKey == other.mediaKey &&
            uri == other.uri && displayName == other.displayName &&
            kind == other.kind && bboxLeft == other.bboxLeft &&
            bboxTop == other.bboxTop && bboxRight == other.bboxRight &&
            bboxBottom == other.bboxBottom &&
            (embedding?.contentEquals(other.embedding ?: ByteArray(0))
                ?: (other.embedding == null)) &&
            quality == other.quality && dateTakenMs == other.dateTakenMs &&
            excluded == other.excluded && createdAtMs == other.createdAtMs
    }

    override fun hashCode(): Int {
        var result = faceId.hashCode()
        result = 31 * result + accountId.hashCode()
        result = 31 * result + personId.hashCode()
        result = 31 * result + mediaKey.hashCode()
        result = 31 * result + (embedding?.contentHashCode() ?: 0)
        return result
    }
}

/**
 * Face-scan bookkeeping for one MediaStore item: what makes the scan
 * incremental and resumable. Only new/changed items are re-scanned;
 * a killed/paused scan resumes from these rows. [state] is "done" or
 * "failed" (failed rows are retried next run).
 */
@Entity(tableName = "scanned_media", primaryKeys = ["accountId", "mediaKey"])
data class ScannedMediaEntity(
    val mediaKey: String,
    @ColumnInfo(defaultValue = "'default'") val accountId: String = "default",
    val uri: String,
    @ColumnInfo(defaultValue = "''") val displayName: String = "",
    @ColumnInfo(defaultValue = "'Photo'") val kind: String = "Photo",
    @ColumnInfo(defaultValue = "0") val sizeBytes: Long = 0,
    @ColumnInfo(defaultValue = "0") val dateModifiedSeconds: Long = 0,
    @ColumnInfo(defaultValue = "0") val dateTakenMs: Long = 0,
    @ColumnInfo(defaultValue = "0") val faceCount: Int = 0,
    @ColumnInfo(defaultValue = "'done'") val state: String = "done",
    @ColumnInfo(defaultValue = "0") val scannedAtMs: Long = 0,
)

data class BackupCounts(
    val done: Int = 0,
    val pending: Int = 0,
    val failed: Int = 0,
)

@Dao
abstract class IndexDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertFolder(folder: FolderEntity)

    @Query("DELETE FROM folders WHERE accountId = :accountId AND chatId = :chatId")
    abstract suspend fun deleteFolder(accountId: String, chatId: Long)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertFiles(files: List<FileEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertFile(file: FileEntity)

    @Query("SELECT * FROM files WHERE accountId = :accountId AND chatId = :chatId")
    abstract suspend fun filesInFolder(accountId: String, chatId: Long): List<FileEntity>

    @Query("SELECT * FROM files WHERE accountId = :accountId")
    abstract suspend fun filesForAccount(accountId: String): List<FileEntity>

    @Query("DELETE FROM files WHERE accountId = :accountId AND chatId = :chatId")
    abstract suspend fun deleteFilesInFolder(accountId: String, chatId: Long)

    @Query(
        "UPDATE files SET localPath = :path WHERE accountId = :accountId " +
            "AND chatId = :chatId AND messageId = :messageId",
    )
    abstract suspend fun setLocalPath(
        accountId: String, chatId: Long, messageId: Long, path: String,
    )

    @Query(
        "UPDATE files SET savedUri = :uri WHERE accountId = :accountId " +
            "AND chatId = :chatId AND messageId = :messageId",
    )
    abstract suspend fun setSavedUri(
        accountId: String, chatId: Long, messageId: Long, uri: String?,
    )

    /** Refresh stored TDLib file ids from a fresh message fetch. */
    @Query(
        "UPDATE files SET tdFileId = :tdFileId, " +
            "thumbTdFileId = :thumbTdFileId WHERE accountId = :accountId " +
            "AND chatId = :chatId AND messageId = :messageId",
    )
    abstract suspend fun setTdFileIds(
        accountId: String, chatId: Long, messageId: Long,
        tdFileId: Int, thumbTdFileId: Int,
    )

    @Query(
        "UPDATE files SET thumbPath = :path WHERE accountId = :accountId " +
            "AND chatId = :chatId AND messageId = :messageId",
    )
    abstract suspend fun setThumbPath(
        accountId: String, chatId: Long, messageId: Long, path: String,
    )

    @Query(
        "UPDATE files SET durationSeconds = :seconds WHERE accountId = :accountId " +
            "AND chatId = :chatId AND messageId = :messageId",
    )
    abstract suspend fun setDuration(
        accountId: String, chatId: Long, messageId: Long, seconds: Int,
    )

    @Query(
        "SELECT * FROM file_parts WHERE accountId = :accountId AND chatId = :chatId " +
            "AND groupSha256 = :groupSha256 ORDER BY partIndex ASC",
    )
    abstract suspend fun fileParts(
        accountId: String, chatId: Long, groupSha256: String,
    ): List<FilePartEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertFileParts(parts: List<FilePartEntity>)

    @Query("DELETE FROM file_parts WHERE accountId = :accountId AND chatId = :chatId")
    abstract suspend fun deleteFilePartsInFolder(accountId: String, chatId: Long)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertBackupPart(part: BackupPartEntity)

    // ---- Auto Backup (Phase 2) ----

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertBackupItems(items: List<BackupItemEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertBackupItem(item: BackupItemEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertBackupFolder(folder: BackupFolderEntity)

    /** Folder deleted: drop its backup queue rows so counts stay true and
     *  a still-selected source folder can be backed up afresh. */
    @Query(
        "DELETE FROM backup_items WHERE accountId = :accountId AND folderChatId = :chatId",
    )
    abstract suspend fun deleteBackupItemsInFolder(accountId: String, chatId: Long)

    @Query(
        "DELETE FROM backup_parts WHERE accountId = :accountId AND mediaKey IN " +
            "(SELECT mediaKey FROM backup_items " +
            "WHERE accountId = :accountId AND folderChatId = :chatId)",
    )
    abstract suspend fun deleteBackupPartsInFolder(accountId: String, chatId: Long)

    @Query(
        "DELETE FROM backup_folders WHERE accountId = :accountId AND chatId = :chatId",
    )
    abstract suspend fun deleteBackupFolderMapping(accountId: String, chatId: Long)

    /** Folder renamed: keep the source-folder mapping pointing at it, or
     *  the next backup would recreate a folder under the old name. */
    @Query(
        "UPDATE backup_folders SET folderName = :name " +
            "WHERE accountId = :accountId AND chatId = :chatId",
    )
    abstract suspend fun updateBackupFolderName(
        accountId: String, chatId: Long, name: String,
    )

    @Query(
        "UPDATE backup_items SET folderName = :name " +
            "WHERE accountId = :accountId AND folderChatId = :chatId",
    )
    abstract suspend fun updateBackupItemFolderName(
        accountId: String, chatId: Long, name: String,
    )

    // ---- Gallery delete / rename ----

    @Query(
        "DELETE FROM files WHERE accountId = :accountId " +
            "AND chatId = :chatId AND messageId = :messageId",
    )
    abstract suspend fun deleteFile(accountId: String, chatId: Long, messageId: Long)

    @Query(
        "DELETE FROM file_parts WHERE accountId = :accountId AND chatId = :chatId " +
            "AND groupSha256 = :groupSha256",
    )
    abstract suspend fun deleteFilePartsForGroup(
        accountId: String, chatId: Long, groupSha256: String,
    )

    /** Deletes ONE part row (permanent delete must stay message-specific). */
    @Query(
        "DELETE FROM file_parts WHERE accountId = :accountId AND chatId = :chatId " +
            "AND groupSha256 = :groupSha256 AND messageId = :messageId",
    )
    abstract suspend fun deleteFilePart(
        accountId: String, chatId: Long, groupSha256: String, messageId: Long,
    )

    @Query(
        "UPDATE files SET name = :name WHERE accountId = :accountId " +
            "AND chatId = :chatId AND messageId = :messageId",
    )
    abstract suspend fun renameFile(
        accountId: String, chatId: Long, messageId: Long, name: String,
    )

    /**
     * Tombstone for a Gallery-deleted backup file: the row stays (state
     * 'deleted') so Auto Backup does not resurrect a file the user
     * deliberately deleted. Matches broadly: the copy in that folder,
     * plus rows whose folder was never recorded (folderChatId = 0).
     */
    @Query(
        "UPDATE backup_items SET state = 'deleted' " +
            "WHERE accountId = :accountId AND sha256 = :sha256 " +
            "AND (folderChatId = :chatId OR folderChatId = 0)",
    )
    abstract suspend fun markBackupDeletedByHash(
        accountId: String, sha256: String, chatId: Long,
    )

    /** Tombstone by message, for rows whose hash was never recorded. */
    @Query(
        "UPDATE backup_items SET state = 'deleted' " +
            "WHERE accountId = :accountId AND messageId = :messageId " +
            "AND messageId != 0 AND (folderChatId = :chatId OR folderChatId = 0)",
    )
    abstract suspend fun markBackupDeletedByMessage(
        accountId: String, messageId: Long, chatId: Long,
    )

    /** All backup rows with this hash (tombstone checks in the worker). */
    @Query(
        "SELECT * FROM backup_items WHERE accountId = :accountId AND sha256 = :sha256",
    )
    abstract suspend fun backupItemsByHash(
        accountId: String, sha256: String,
    ): List<BackupItemEntity>

    /**
     * Restoring from Trash clears the tombstone: the file is back in
     * the Gallery, so its backup row is DONE again, not 'deleted'.
     */
    @Query(
        "UPDATE backup_items SET state = 'done' " +
            "WHERE accountId = :accountId AND sha256 = :sha256 " +
            "AND state = 'deleted' AND (folderChatId = :chatId OR folderChatId = 0)",
    )
    abstract suspend fun clearBackupTombstone(
        accountId: String, sha256: String, chatId: Long,
    )

    /** Message-based tombstone clear (hash-less rows). */
    @Query(
        "UPDATE backup_items SET state = 'done' " +
            "WHERE accountId = :accountId AND messageId = :messageId " +
            "AND messageId != 0 AND state = 'deleted' " +
            "AND (folderChatId = :chatId OR folderChatId = 0)",
    )
    abstract suspend fun clearBackupTombstoneByMessage(
        accountId: String, messageId: Long, chatId: Long,
    )

    // ---- Phase 3: accounts, Trash, offline, covers, account scope ----

    @Query("SELECT * FROM accounts ORDER BY addedAtMs ASC")
    abstract fun accountsFlow(): Flow<List<AccountEntity>>

    @Query("SELECT * FROM accounts ORDER BY addedAtMs ASC")
    abstract suspend fun accounts(): List<AccountEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertAccount(account: AccountEntity)

    @Query("DELETE FROM accounts WHERE slotId = :slotId")
    abstract suspend fun deleteAccount(slotId: String)

    @Query("UPDATE accounts SET backupTarget = CASE WHEN slotId = :slotId THEN 1 ELSE 0 END")
    abstract suspend fun setBackupTarget(slotId: String)

    /** Rows stamped before the user id was known adopt the real account. */
    @Query("UPDATE folders SET accountId = :accountId WHERE accountId = 'default'")
    abstract suspend fun adoptPlaceholderFolders(accountId: String)

    @Query("UPDATE files SET accountId = :accountId WHERE accountId = 'default'")
    abstract suspend fun adoptPlaceholderFiles(accountId: String)

    @Query("UPDATE file_parts SET accountId = :accountId WHERE accountId = 'default'")
    abstract suspend fun adoptPlaceholderFileParts(accountId: String)

    @Query("UPDATE backup_items SET accountId = :accountId WHERE accountId = 'default'")
    abstract suspend fun adoptPlaceholderBackupItems(accountId: String)

    @Query("UPDATE backup_folders SET accountId = :accountId WHERE accountId = 'default'")
    abstract suspend fun adoptPlaceholderBackupFolders(accountId: String)

    @Query("UPDATE backup_parts SET accountId = :accountId WHERE accountId = 'default'")
    abstract suspend fun adoptPlaceholderBackupParts(accountId: String)

    @Query("SELECT * FROM folders WHERE accountId = :accountId ORDER BY name COLLATE NOCASE")
    abstract fun foldersFlowForAccount(accountId: String): Flow<List<FolderEntity>>

    @Query("SELECT * FROM folders WHERE accountId = :accountId")
    abstract suspend fun foldersForAccount(accountId: String): List<FolderEntity>

    @Query(
        "SELECT * FROM files WHERE accountId = :accountId AND trashedAtMs = 0 " +
            "ORDER BY epochSeconds DESC, messageId DESC",
    )
    abstract fun filesFlowForAccount(accountId: String): Flow<List<FileEntity>>

    @Query(
        "SELECT * FROM files WHERE accountId = :accountId AND trashedAtMs > 0 " +
            "ORDER BY trashedAtMs DESC",
    )
    abstract fun trashFlowForAccount(accountId: String): Flow<List<FileEntity>>

    @Query("SELECT * FROM files WHERE accountId = :accountId AND trashedAtMs > 0")
    abstract suspend fun trashFilesForAccount(accountId: String): List<FileEntity>

    @Query(
        "UPDATE files SET trashedAtMs = :trashedAtMs WHERE accountId = :accountId " +
            "AND chatId = :chatId AND messageId = :messageId",
    )
    abstract suspend fun setTrashedAt(
        accountId: String, chatId: Long, messageId: Long, trashedAtMs: Long,
    )

    @Query(
        "UPDATE files SET offline = :offline WHERE accountId = :accountId " +
            "AND chatId = :chatId AND messageId = :messageId",
    )
    abstract suspend fun setFileOffline(
        accountId: String, chatId: Long, messageId: Long, offline: Boolean,
    )

    /**
     * 1.0.4 backfill: files downloaded by Restore before the
     * offline flag was set have a localPath but offline=0, so
     * they never showed in Offline files. Mark them; the copies
     * are already on the phone, nothing re-downloads.
     */
    @Query(
        "UPDATE files SET offline = 1 WHERE accountId = :accountId " +
            "AND trashedAtMs = 0 AND offline = 0 " +
            "AND localPath IS NOT NULL AND localPath <> ''",
    )
    abstract suspend fun backfillOfflineFromLocalPath(
        accountId: String,
    ): Int

    @Query(
        "UPDATE folders SET offline = :offline WHERE accountId = :accountId AND chatId = :chatId",
    )
    abstract suspend fun setFolderOffline(accountId: String, chatId: Long, offline: Boolean)

    @Query(
        "UPDATE folders SET coverMessageId = :messageId, coverThumbPath = :thumbPath " +
            "WHERE accountId = :accountId AND chatId = :chatId",
    )
    abstract suspend fun setFolderCover(
        accountId: String, chatId: Long, messageId: Long, thumbPath: String?,
    )

    @Query(
        "UPDATE folders SET shared = :shared WHERE accountId = :accountId AND chatId = :chatId",
    )
    abstract suspend fun setFolderShared(accountId: String, chatId: Long, shared: Boolean)

    /** Dedup must never cross accounts, and a trashed file is not proof
     *  of a live backup copy. */
    @Query(
        "SELECT COUNT(*) FROM files WHERE accountId = :accountId AND sha256 = :sha256 " +
            "AND sha256 != '' AND partsPresent >= partCount AND trashedAtMs = 0",
    )
    abstract suspend fun countByHashForAccount(accountId: String, sha256: String): Int

    @Query(
        "SELECT * FROM files WHERE accountId = :accountId AND sha256 = :sha256 " +
            "AND sha256 != '' AND partsPresent >= partCount AND trashedAtMs = 0 LIMIT 1",
    )
    abstract suspend fun fileByHashForAccount(accountId: String, sha256: String): FileEntity?

    @Query("SELECT * FROM backup_items WHERE accountId = :accountId AND mediaKey = :mediaKey")
    abstract suspend fun backupItemForAccount(accountId: String, mediaKey: String): BackupItemEntity?

    @Query("SELECT * FROM backup_items WHERE accountId = :accountId")
    abstract suspend fun backupItemsForAccount(accountId: String): List<BackupItemEntity>

    @Query(
        "SELECT * FROM backup_items WHERE accountId = :accountId " +
            "AND state IN ('pending', 'failed') ORDER BY dateTakenMs ASC, mediaKey ASC",
    )
    abstract suspend fun backupQueueForAccount(accountId: String): List<BackupItemEntity>

    @Query(
        "SELECT COALESCE(SUM(CASE WHEN state = 'done' THEN 1 ELSE 0 END), 0) AS done, " +
            "COALESCE(SUM(CASE WHEN state IN ('pending', 'uploading') THEN 1 ELSE 0 END), 0) AS pending, " +
            "COALESCE(SUM(CASE WHEN state = 'failed' THEN 1 ELSE 0 END), 0) AS failed " +
            "FROM backup_items WHERE accountId = :accountId",
    )
    abstract fun backupCountsFlowForAccount(accountId: String): Flow<BackupCounts>

    @Query("SELECT * FROM backup_folders WHERE accountId = :accountId")
    abstract suspend fun backupFoldersForAccount(accountId: String): List<BackupFolderEntity>

    @Query("DELETE FROM backup_items WHERE accountId = :accountId AND mediaKey = :mediaKey")
    abstract suspend fun deleteBackupItemForAccount(accountId: String, mediaKey: String)

    @Query("DELETE FROM backup_parts WHERE accountId = :accountId AND mediaKey = :mediaKey")
    abstract suspend fun deleteBackupPartsForAccountItem(accountId: String, mediaKey: String)

    @Query("DELETE FROM backup_folders WHERE accountId = :accountId AND folderKey = :folderKey")
    abstract suspend fun deleteBackupFolderByKeyForAccount(accountId: String, folderKey: String)

    @Query(
        "UPDATE backup_items SET state = 'pending' " +
            "WHERE accountId = :accountId AND state = 'uploading'",
    )
    abstract suspend fun resetUploadingBackupItemsForAccount(accountId: String)

    /** Removing an account wipes only its local rows; Telegram files stay. */
    @Query("DELETE FROM files WHERE accountId = :accountId")
    abstract suspend fun deleteFilesForAccount(accountId: String)

    @Query("DELETE FROM folders WHERE accountId = :accountId")
    abstract suspend fun deleteFoldersForAccount(accountId: String)

    @Query("DELETE FROM file_parts WHERE accountId = :accountId")
    abstract suspend fun deleteFilePartsForAccount(accountId: String)

    @Query("DELETE FROM backup_items WHERE accountId = :accountId")
    abstract suspend fun deleteBackupItemsForAccount(accountId: String)

    @Query("DELETE FROM backup_folders WHERE accountId = :accountId")
    abstract suspend fun deleteBackupFoldersForAccount(accountId: String)

    @Query("DELETE FROM backup_parts WHERE accountId = :accountId")
    abstract suspend fun deleteBackupPartsForAccount(accountId: String)

    // ---- Phase 4 Vault ----

    @Query("SELECT * FROM vaults WHERE accountId = :accountId")
    abstract suspend fun vaultsForAccount(accountId: String): List<VaultEntity>

    @Query(
        "SELECT * FROM vaults WHERE accountId = :accountId AND kind = :kind",
    )
    abstract suspend fun vaultForAccount(
        accountId: String,
        kind: String,
    ): VaultEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertVault(vault: VaultEntity)

    @Query("DELETE FROM vaults WHERE accountId = :accountId")
    abstract suspend fun deleteVaultsForAccount(accountId: String)

    @Query(
        "SELECT * FROM vault_items WHERE accountId = :accountId " +
            "AND kind = :kind ORDER BY updatedAtMs DESC",
    )
    abstract suspend fun vaultItems(
        accountId: String,
        kind: String,
    ): List<VaultItemEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertVaultItem(item: VaultItemEntity)

    @Query(
        "DELETE FROM vault_items WHERE accountId = :accountId " +
            "AND kind = :kind AND itemId = :itemId",
    )
    abstract suspend fun deleteVaultItem(
        accountId: String,
        kind: String,
        itemId: String,
    )

    @Query("DELETE FROM vault_items WHERE accountId = :accountId")
    abstract suspend fun deleteVaultItemsForAccount(accountId: String)

    @Query(
        "SELECT * FROM vault_parts WHERE accountId = :accountId " +
            "AND kind = :kind AND itemId = :itemId ORDER BY partIndex",
    )
    abstract suspend fun vaultParts(
        accountId: String,
        kind: String,
        itemId: String,
    ): List<VaultPartEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertVaultPart(part: VaultPartEntity)

    @Query(
        "DELETE FROM vault_parts WHERE accountId = :accountId " +
            "AND kind = :kind AND itemId = :itemId",
    )
    abstract suspend fun deleteVaultParts(
        accountId: String,
        kind: String,
        itemId: String,
    )

    @Query("DELETE FROM vault_parts WHERE accountId = :accountId")
    abstract suspend fun deleteVaultPartsForAccount(accountId: String)

    // ---- Phase 5 People (face groups) ----

    @Query(
        "SELECT * FROM people WHERE accountId = :accountId " +
            "ORDER BY hidden ASC, faceCount DESC, createdAtMs ASC",
    )
    abstract fun peopleFlowForAccount(accountId: String): Flow<List<PersonEntity>>

    @Query("SELECT * FROM people WHERE accountId = :accountId")
    abstract suspend fun peopleForAccount(accountId: String): List<PersonEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertPerson(person: PersonEntity)

    @Query(
        "UPDATE people SET name = :name, updatedAtMs = :nowMs " +
            "WHERE accountId = :accountId AND personId = :personId",
    )
    abstract suspend fun renamePerson(
        accountId: String, personId: String, name: String, nowMs: Long,
    )

    @Query(
        "UPDATE people SET hidden = :hidden, updatedAtMs = :nowMs " +
            "WHERE accountId = :accountId AND personId = :personId",
    )
    abstract suspend fun setPersonHidden(
        accountId: String, personId: String, hidden: Boolean, nowMs: Long,
    )

    @Query("DELETE FROM people WHERE accountId = :accountId AND personId = :personId")
    abstract suspend fun deletePerson(accountId: String, personId: String)

    @Query("DELETE FROM people WHERE accountId = :accountId")
    abstract suspend fun deletePeopleForAccount(accountId: String)

    @Query(
        "SELECT * FROM faces WHERE accountId = :accountId AND excluded = 0 " +
            "ORDER BY dateTakenMs DESC",
    )
    abstract fun facesFlowForAccount(accountId: String): Flow<List<FaceEntity>>

    @Query("SELECT * FROM faces WHERE accountId = :accountId")
    abstract suspend fun facesForAccount(accountId: String): List<FaceEntity>

    @Query(
        "SELECT * FROM faces WHERE accountId = :accountId AND personId = :personId " +
            "AND excluded = 0",
    )
    abstract suspend fun facesForPerson(
        accountId: String, personId: String,
    ): List<FaceEntity>

    @Query(
        "SELECT * FROM faces WHERE accountId = :accountId AND mediaKey = :mediaKey",
    )
    abstract suspend fun facesForMedia(
        accountId: String, mediaKey: String,
    ): List<FaceEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertFace(face: FaceEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertFaces(faces: List<FaceEntity>)

    /** Merge: move every live face of the source person to the target. */
    @Query(
        "UPDATE faces SET personId = :targetId WHERE accountId = :accountId " +
            "AND personId = :sourceId AND excluded = 0",
    )
    abstract suspend fun moveFacesToPerson(
        accountId: String, sourceId: String, targetId: String,
    )

    /** Remove a wrong photo: excluded + unassigned, never re-added. */
    @Query(
        "UPDATE faces SET personId = '', excluded = 1 " +
            "WHERE accountId = :accountId AND faceId = :faceId",
    )
    abstract suspend fun excludeFace(accountId: String, faceId: String)

    @Query(
        "DELETE FROM faces WHERE accountId = :accountId AND mediaKey = :mediaKey " +
            "AND excluded = 0",
    )
    abstract suspend fun deleteLiveFacesForMedia(accountId: String, mediaKey: String)

    @Query("DELETE FROM faces WHERE accountId = :accountId")
    abstract suspend fun deleteFacesForAccount(accountId: String)

    @Query("SELECT * FROM scanned_media WHERE accountId = :accountId")
    abstract suspend fun scannedMediaForAccount(
        accountId: String,
    ): List<ScannedMediaEntity>

    @Query(
        "SELECT COUNT(*) FROM scanned_media WHERE accountId = :accountId " +
            "AND state = 'done'",
    )
    abstract fun scannedCountFlowForAccount(accountId: String): Flow<Int>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertScannedMedia(item: ScannedMediaEntity)

    @Query("DELETE FROM scanned_media WHERE accountId = :accountId")
    abstract suspend fun deleteScannedMediaForAccount(accountId: String)

    /**
     * Atomically replaces one folder's index rows after a rescan.
     * Delete+insert in separate transactions made the Gallery flash
     * "No videos yet" mid-scan (and cells/thumbnails churn); inside
     * one transaction observers only ever see the old or the new set.
     */
    @Transaction
    open suspend fun replaceFolderIndex(
        accountId: String,
        chatId: Long,
        files: List<FileEntity>,
        parts: List<FilePartEntity>,
    ) {
        // Defensive filter: a rescan that raced an account switch
        // must never write another account's rows into this folder.
        val scopedFiles = files.filter {
            it.accountId == accountId && it.chatId == chatId
        }
        val scopedParts = parts.filter {
            it.accountId == accountId && it.chatId == chatId
        }
        deleteFilesInFolder(accountId, chatId)
        if (scopedFiles.isNotEmpty()) upsertFiles(scopedFiles)
        deleteFilePartsInFolder(accountId, chatId)
        if (scopedParts.isNotEmpty()) upsertFileParts(scopedParts)
    }
}

@Database(
    entities = [
        FolderEntity::class, FileEntity::class,
        BackupItemEntity::class, BackupFolderEntity::class,
        FilePartEntity::class, BackupPartEntity::class, AccountEntity::class,
        VaultEntity::class, VaultItemEntity::class, VaultPartEntity::class,
        PersonEntity::class, FaceEntity::class, ScannedMediaEntity::class,
    ],
    version = 8,
    exportSchema = false,
)
abstract class IndexDb : RoomDatabase() {
    abstract fun dao(): IndexDao

    companion object {
        @Volatile
        private var instance: IndexDb? = null


        /** Phase 2: add Auto Backup tables without touching folders/files. */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `backup_items` (" +
                        "`mediaKey` TEXT NOT NULL, `mediaId` INTEGER NOT NULL, " +
                        "`volume` TEXT NOT NULL, `uri` TEXT NOT NULL, " +
                        "`displayName` TEXT NOT NULL, `mimeType` TEXT NOT NULL, " +
                        "`sizeBytes` INTEGER NOT NULL, " +
                        "`dateModifiedSeconds` INTEGER NOT NULL, " +
                        "`dateTakenMs` INTEGER NOT NULL, `bucketId` INTEGER NOT NULL, " +
                        "`bucketName` TEXT NOT NULL, `kind` TEXT NOT NULL, " +
                        "`folderName` TEXT NOT NULL, `folderChatId` INTEGER NOT NULL, " +
                        "`sha256` TEXT, `state` TEXT NOT NULL, " +
                        "`attempts` INTEGER NOT NULL, `lastError` TEXT, " +
                        "`messageId` INTEGER NOT NULL, `updatedAtMs` INTEGER NOT NULL, " +
                        "`accountId` TEXT NOT NULL DEFAULT 'default', " +
                        "PRIMARY KEY(`mediaKey`))",
                )
                // Multi-account groundwork: every row knows its account.
                db.execSQL(
                    "ALTER TABLE `folders` ADD COLUMN `accountId` TEXT NOT NULL DEFAULT 'default'",
                )
                db.execSQL(
                    "ALTER TABLE `files` ADD COLUMN `accountId` TEXT NOT NULL DEFAULT 'default'",
                )
                db.execSQL(
                    "ALTER TABLE `files` ADD COLUMN `partCount` INTEGER NOT NULL DEFAULT 1",
                )
                db.execSQL(
                    "ALTER TABLE `files` ADD COLUMN `partsPresent` INTEGER NOT NULL DEFAULT 1",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `file_parts` (" +
                        "`chatId` INTEGER NOT NULL, `groupSha256` TEXT NOT NULL, " +
                        "`partIndex` INTEGER NOT NULL, `totalParts` INTEGER NOT NULL, " +
                        "`messageId` INTEGER NOT NULL, `tdFileId` INTEGER NOT NULL, " +
                        "`partSizeBytes` INTEGER NOT NULL, `partSha256` TEXT NOT NULL, " +
                        "`accountId` TEXT NOT NULL DEFAULT 'default', " +
                        "PRIMARY KEY(`chatId`, `groupSha256`, `partIndex`))",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `backup_parts` (" +
                        "`mediaKey` TEXT NOT NULL, `partIndex` INTEGER NOT NULL, " +
                        "`totalParts` INTEGER NOT NULL, `messageId` INTEGER NOT NULL, " +
                        "`partSha256` TEXT NOT NULL, `updatedAtMs` INTEGER NOT NULL, " +
                        "`accountId` TEXT NOT NULL DEFAULT 'default', " +
                        "PRIMARY KEY(`mediaKey`, `partIndex`))",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `backup_folders` (" +
                        "`folderKey` TEXT NOT NULL, `bucketId` INTEGER NOT NULL, " +
                        "`bucketName` TEXT NOT NULL, `kind` TEXT NOT NULL, " +
                        "`folderName` TEXT NOT NULL, `chatId` INTEGER NOT NULL, " +
                        "`accountId` TEXT NOT NULL DEFAULT 'default', " +
                        "PRIMARY KEY(`folderKey`))",
                )
            }
        }

        /** 0.2.1: folder-upload subfolder path on files. */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE `files` ADD COLUMN `relativePath` " +
                        "TEXT NOT NULL DEFAULT ''",
                )
            }
        }


        /**
         * Phase 3 (v4): Trash/offline/cover columns, accounts table, and
         * accountId joins every primary key so two accounts can hold the
         * same chatId/mediaKey without colliding. Tables are recreated
         * and every row copied — the index and backup state survive.
         */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                fun recreate(table: String, createSql: String, columns: String) {
                    db.execSQL("CREATE TABLE `${table}_new` ($createSql)")
                    db.execSQL(
                        "INSERT OR IGNORE INTO `${table}_new` ($columns) " +
                            "SELECT $columns FROM `$table`",
                    )
                    db.execSQL("DROP TABLE `$table`")
                    db.execSQL("ALTER TABLE `${table}_new` RENAME TO `$table`")
                }
                // New columns first so the copy lists below can name them.
                db.execSQL("ALTER TABLE `folders` ADD COLUMN `coverMessageId` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `folders` ADD COLUMN `coverThumbPath` TEXT DEFAULT NULL")
                db.execSQL("ALTER TABLE `folders` ADD COLUMN `offline` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `folders` ADD COLUMN `shared` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `files` ADD COLUMN `trashedAtMs` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `files` ADD COLUMN `offline` INTEGER NOT NULL DEFAULT 0")

                recreate(
                    "folders",
                    "`chatId` INTEGER NOT NULL, `name` TEXT NOT NULL, " +
                        "`createdAtEpochSeconds` INTEGER NOT NULL, " +
                        "`accountId` TEXT NOT NULL DEFAULT 'default', " +
                        "`coverMessageId` INTEGER NOT NULL DEFAULT 0, " +
                        "`coverThumbPath` TEXT DEFAULT NULL, " +
                        "`offline` INTEGER NOT NULL DEFAULT 0, " +
                        "`shared` INTEGER NOT NULL DEFAULT 0, " +
                        "PRIMARY KEY(`accountId`, `chatId`)",
                    "`chatId`, `name`, `createdAtEpochSeconds`, `accountId`, " +
                        "`coverMessageId`, `coverThumbPath`, `offline`, `shared`",
                )
                recreate(
                    "files",
                    "`chatId` INTEGER NOT NULL, `messageId` INTEGER NOT NULL, " +
                        "`name` TEXT NOT NULL, `sizeBytes` INTEGER NOT NULL, " +
                        "`sha256` TEXT NOT NULL, `mimeType` TEXT NOT NULL, " +
                        "`epochSeconds` INTEGER NOT NULL, `tdFileId` INTEGER NOT NULL, " +
                        "`thumbTdFileId` INTEGER NOT NULL, `localPath` TEXT, " +
                        "`thumbPath` TEXT, `durationSeconds` INTEGER NOT NULL, " +
                        "`partCount` INTEGER NOT NULL DEFAULT 1, " +
                        "`partsPresent` INTEGER NOT NULL DEFAULT 1, " +
                        "`relativePath` TEXT NOT NULL DEFAULT '', " +
                        "`accountId` TEXT NOT NULL DEFAULT 'default', " +
                        "`trashedAtMs` INTEGER NOT NULL DEFAULT 0, " +
                        "`offline` INTEGER NOT NULL DEFAULT 0, " +
                        "PRIMARY KEY(`accountId`, `chatId`, `messageId`)",
                    "`chatId`, `messageId`, `name`, `sizeBytes`, `sha256`, `mimeType`, " +
                        "`epochSeconds`, `tdFileId`, `thumbTdFileId`, `localPath`, " +
                        "`thumbPath`, `durationSeconds`, `partCount`, `partsPresent`, " +
                        "`relativePath`, `accountId`, `trashedAtMs`, `offline`",
                )
                recreate(
                    "file_parts",
                    "`chatId` INTEGER NOT NULL, `groupSha256` TEXT NOT NULL, " +
                        "`partIndex` INTEGER NOT NULL, `totalParts` INTEGER NOT NULL, " +
                        "`messageId` INTEGER NOT NULL, `tdFileId` INTEGER NOT NULL, " +
                        "`partSizeBytes` INTEGER NOT NULL, `partSha256` TEXT NOT NULL, " +
                        "`accountId` TEXT NOT NULL DEFAULT 'default', " +
                        "PRIMARY KEY(`accountId`, `chatId`, `groupSha256`, `partIndex`)",
                    "`chatId`, `groupSha256`, `partIndex`, `totalParts`, `messageId`, " +
                        "`tdFileId`, `partSizeBytes`, `partSha256`, `accountId`",
                )
                recreate(
                    "backup_parts",
                    "`mediaKey` TEXT NOT NULL, `partIndex` INTEGER NOT NULL, " +
                        "`totalParts` INTEGER NOT NULL, `messageId` INTEGER NOT NULL, " +
                        "`partSha256` TEXT NOT NULL, `updatedAtMs` INTEGER NOT NULL, " +
                        "`accountId` TEXT NOT NULL DEFAULT 'default', " +
                        "PRIMARY KEY(`accountId`, `mediaKey`, `partIndex`)",
                    "`mediaKey`, `partIndex`, `totalParts`, `messageId`, " +
                        "`partSha256`, `updatedAtMs`, `accountId`",
                )
                recreate(
                    "backup_items",
                    "`mediaKey` TEXT NOT NULL, `mediaId` INTEGER NOT NULL, " +
                        "`volume` TEXT NOT NULL, `uri` TEXT NOT NULL, " +
                        "`displayName` TEXT NOT NULL, `mimeType` TEXT NOT NULL, " +
                        "`sizeBytes` INTEGER NOT NULL, " +
                        "`dateModifiedSeconds` INTEGER NOT NULL, " +
                        "`dateTakenMs` INTEGER NOT NULL, `bucketId` INTEGER NOT NULL, " +
                        "`bucketName` TEXT NOT NULL, `kind` TEXT NOT NULL, " +
                        "`folderName` TEXT NOT NULL, `folderChatId` INTEGER NOT NULL, " +
                        "`sha256` TEXT, `state` TEXT NOT NULL, " +
                        "`attempts` INTEGER NOT NULL, `lastError` TEXT, " +
                        "`messageId` INTEGER NOT NULL, `updatedAtMs` INTEGER NOT NULL, " +
                        "`accountId` TEXT NOT NULL DEFAULT 'default', " +
                        "PRIMARY KEY(`accountId`, `mediaKey`)",
                    "`mediaKey`, `mediaId`, `volume`, `uri`, `displayName`, `mimeType`, " +
                        "`sizeBytes`, `dateModifiedSeconds`, `dateTakenMs`, `bucketId`, " +
                        "`bucketName`, `kind`, `folderName`, `folderChatId`, `sha256`, " +
                        "`state`, `attempts`, `lastError`, `messageId`, `updatedAtMs`, " +
                        "`accountId`",
                )
                recreate(
                    "backup_folders",
                    "`folderKey` TEXT NOT NULL, `bucketId` INTEGER NOT NULL, " +
                        "`bucketName` TEXT NOT NULL, `kind` TEXT NOT NULL, " +
                        "`folderName` TEXT NOT NULL, `chatId` INTEGER NOT NULL, " +
                        "`accountId` TEXT NOT NULL DEFAULT 'default', " +
                        "PRIMARY KEY(`accountId`, `folderKey`)",
                    "`folderKey`, `bucketId`, `bucketName`, `kind`, `folderName`, " +
                        "`chatId`, `accountId`",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `accounts` (" +
                        "`slotId` TEXT NOT NULL, `userId` TEXT NOT NULL, " +
                        "`displayName` TEXT NOT NULL, `addedAtMs` INTEGER NOT NULL, " +
                        "`backupTarget` INTEGER NOT NULL DEFAULT 0, " +
                        "PRIMARY KEY(`slotId`))",
                )
            }
        }

        /** Phase 4 (v5): Vault tables only; nothing existing touched. */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `vaults` (" +
                        "`accountId` TEXT NOT NULL, `kind` TEXT NOT NULL, " +
                        "`chatId` INTEGER NOT NULL, " +
                        "`keyMessageId` INTEGER NOT NULL, " +
                        "`manifestMessageId` INTEGER NOT NULL, " +
                        "`wrappedPin` TEXT NOT NULL, " +
                        "`wrappedRecovery` TEXT NOT NULL, " +
                        "`createdAtMs` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`accountId`, `kind`))",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `vault_items` (" +
                        "`accountId` TEXT NOT NULL, `kind` TEXT NOT NULL, " +
                        "`itemId` TEXT NOT NULL, `recordCipher` TEXT NOT NULL, " +
                        "`trashedAtMs` INTEGER NOT NULL DEFAULT 0, " +
                        "`pending` INTEGER NOT NULL DEFAULT 0, " +
                        "`updatedAtMs` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`accountId`, `kind`, `itemId`))",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `vault_parts` (" +
                        "`accountId` TEXT NOT NULL, `kind` TEXT NOT NULL, " +
                        "`itemId` TEXT NOT NULL, `partIndex` INTEGER NOT NULL, " +
                        "`totalParts` INTEGER NOT NULL, " +
                        "`messageId` INTEGER NOT NULL, " +
                        "`tdFileId` INTEGER NOT NULL, " +
                        "`partSizeBytes` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`accountId`, `kind`, `itemId`, `partIndex`))",
                )
            }
        }

        /** Phase 4 fix: split-part hash for safe resume reuse. */
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE `vault_parts` ADD COLUMN `sha256` " +
                        "TEXT NOT NULL DEFAULT ''",
                )
            }
        }

        /**
         * Phase 5 (v7): People tables only. No existing table is
         * altered or dropped, so the index, backup state and Vault
         * rows survive untouched. The SQL list is exposed so a unit
         * test can prove the migration is additive-only.
         */
        val MIGRATION_6_7_SQL: List<String> = listOf(
            "CREATE TABLE IF NOT EXISTS `people` (" +
                "`personId` TEXT NOT NULL, " +
                "`accountId` TEXT NOT NULL DEFAULT 'default', " +
                "`name` TEXT NOT NULL DEFAULT '', " +
                "`hidden` INTEGER NOT NULL DEFAULT 0, " +
                "`coverFaceId` TEXT NOT NULL DEFAULT '', " +
                "`centroid` BLOB, " +
                "`faceCount` INTEGER NOT NULL DEFAULT 0, " +
                "`createdAtMs` INTEGER NOT NULL DEFAULT 0, " +
                "`updatedAtMs` INTEGER NOT NULL DEFAULT 0, " +
                "PRIMARY KEY(`accountId`, `personId`))",
            "CREATE TABLE IF NOT EXISTS `faces` (" +
                "`faceId` TEXT NOT NULL, " +
                "`accountId` TEXT NOT NULL DEFAULT 'default', " +
                "`personId` TEXT NOT NULL DEFAULT '', " +
                "`mediaKey` TEXT NOT NULL, " +
                "`uri` TEXT NOT NULL, " +
                "`displayName` TEXT NOT NULL DEFAULT '', " +
                "`kind` TEXT NOT NULL DEFAULT 'Photo', " +
                "`bboxLeft` REAL NOT NULL DEFAULT 0, " +
                "`bboxTop` REAL NOT NULL DEFAULT 0, " +
                "`bboxRight` REAL NOT NULL DEFAULT 0, " +
                "`bboxBottom` REAL NOT NULL DEFAULT 0, " +
                "`embedding` BLOB, " +
                "`quality` REAL NOT NULL DEFAULT 0, " +
                "`dateTakenMs` INTEGER NOT NULL DEFAULT 0, " +
                "`excluded` INTEGER NOT NULL DEFAULT 0, " +
                "`createdAtMs` INTEGER NOT NULL DEFAULT 0, " +
                "PRIMARY KEY(`accountId`, `faceId`))",
            "CREATE INDEX IF NOT EXISTS `index_faces_accountId_personId` " +
                "ON `faces` (`accountId`, `personId`)",
            "CREATE INDEX IF NOT EXISTS `index_faces_accountId_mediaKey` " +
                "ON `faces` (`accountId`, `mediaKey`)",
            "CREATE TABLE IF NOT EXISTS `scanned_media` (" +
                "`mediaKey` TEXT NOT NULL, " +
                "`accountId` TEXT NOT NULL DEFAULT 'default', " +
                "`uri` TEXT NOT NULL, " +
                "`displayName` TEXT NOT NULL DEFAULT '', " +
                "`kind` TEXT NOT NULL DEFAULT 'Photo', " +
                "`sizeBytes` INTEGER NOT NULL DEFAULT 0, " +
                "`dateModifiedSeconds` INTEGER NOT NULL DEFAULT 0, " +
                "`dateTakenMs` INTEGER NOT NULL DEFAULT 0, " +
                "`faceCount` INTEGER NOT NULL DEFAULT 0, " +
                "`state` TEXT NOT NULL DEFAULT 'done', " +
                "`scannedAtMs` INTEGER NOT NULL DEFAULT 0, " +
                "PRIMARY KEY(`accountId`, `mediaKey`))",
        )

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                MIGRATION_6_7_SQL.forEach { db.execSQL(it) }
            }
        }

        /** 1.0.4 (v8): saved-to-gallery marker on files. Additive. */
        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE `files` ADD COLUMN `savedUri` " +
                        "TEXT DEFAULT NULL",
                )
            }
        }

        fun get(context: Context): IndexDb = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                context.applicationContext,
                IndexDb::class.java,
                "televault-index.db",
            ).addMigrations(
                MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5,
                MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8,
            )
                // No destructive fallback: migrations cover v1 -> v8,
                // and an unknown schema must fail loudly instead of
                // silently wiping the index, backup state and Vault
                // rows.
                .build().also { instance = it }
        }
    }
}
