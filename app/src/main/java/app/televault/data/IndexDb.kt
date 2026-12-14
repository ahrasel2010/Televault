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

@Entity(tableName = "folders")
data class FolderEntity(
    @PrimaryKey val chatId: Long,
    val name: String,
    val createdAtEpochSeconds: Long = 0,
    /** Owning Telegram account (user id), or "default" placeholder. */
    @ColumnInfo(defaultValue = "'default'") val accountId: String = "default",
)

@Entity(tableName = "files", primaryKeys = ["chatId", "messageId"])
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
)

/** One uploaded part of a split file, as found in a folder channel. */
@Entity(tableName = "file_parts", primaryKeys = ["chatId", "groupSha256", "partIndex"])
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
@Entity(tableName = "backup_parts", primaryKeys = ["mediaKey", "partIndex"])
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
@Entity(tableName = "backup_items")
data class BackupItemEntity(
    @PrimaryKey val mediaKey: String,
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
@Entity(tableName = "backup_folders")
data class BackupFolderEntity(
    @PrimaryKey val folderKey: String,
    val bucketId: Long,
    val bucketName: String,
    val kind: String,
    val folderName: String,
    val chatId: Long = 0,
    @ColumnInfo(defaultValue = "'default'") val accountId: String = "default",
)

data class BackupCounts(
    val done: Int = 0,
    val pending: Int = 0,
    val failed: Int = 0,
)

@Dao
abstract class IndexDao {
    @Query("SELECT * FROM folders ORDER BY name COLLATE NOCASE")
    abstract fun foldersFlow(): Flow<List<FolderEntity>>

    @Query("SELECT * FROM folders")
    abstract suspend fun folders(): List<FolderEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertFolder(folder: FolderEntity)

    @Query("DELETE FROM folders WHERE chatId = :chatId")
    abstract suspend fun deleteFolder(chatId: Long)

    @Query("SELECT * FROM files ORDER BY epochSeconds DESC, messageId DESC")
    abstract fun filesFlow(): Flow<List<FileEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertFiles(files: List<FileEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertFile(file: FileEntity)

    @Query("SELECT * FROM files WHERE chatId = :chatId")
    abstract suspend fun filesInFolder(chatId: Long): List<FileEntity>

    @Query("DELETE FROM files WHERE chatId = :chatId")
    abstract suspend fun deleteFilesInFolder(chatId: Long)

    @Query("UPDATE files SET localPath = :path WHERE chatId = :chatId AND messageId = :messageId")
    abstract suspend fun setLocalPath(chatId: Long, messageId: Long, path: String)

    @Query("UPDATE files SET thumbPath = :path WHERE chatId = :chatId AND messageId = :messageId")
    abstract suspend fun setThumbPath(chatId: Long, messageId: Long, path: String)

    @Query("UPDATE files SET durationSeconds = :seconds WHERE chatId = :chatId AND messageId = :messageId")
    abstract suspend fun setDuration(chatId: Long, messageId: Long, seconds: Int)

    @Query("DELETE FROM files")
    abstract suspend fun clearFiles()

    @Query("DELETE FROM folders")
    abstract suspend fun clearFolders()

    @Query("SELECT COUNT(*) FROM files")
    abstract suspend fun fileCount(): Int

    /**
     * Complete files only: an incomplete split group (some parts still
     * missing) must not make dedup skip the remaining parts.
     */
    @Query(
        "SELECT COUNT(*) FROM files WHERE sha256 = :sha256 AND sha256 != '' " +
            "AND partsPresent >= partCount",
    )
    abstract suspend fun countByHash(sha256: String): Int

    /** One complete file with this hash, if the index knows it. */
    @Query(
        "SELECT * FROM files WHERE sha256 = :sha256 AND sha256 != '' " +
            "AND partsPresent >= partCount LIMIT 1",
    )
    abstract suspend fun fileByHash(sha256: String): FileEntity?

    @Query("SELECT * FROM file_parts WHERE chatId = :chatId AND groupSha256 = :groupSha256 ORDER BY partIndex ASC")
    abstract suspend fun fileParts(chatId: Long, groupSha256: String): List<FilePartEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertFileParts(parts: List<FilePartEntity>)

    @Query("DELETE FROM file_parts WHERE chatId = :chatId")
    abstract suspend fun deleteFilePartsInFolder(chatId: Long)

    @Query("SELECT * FROM backup_parts WHERE mediaKey = :mediaKey ORDER BY partIndex ASC")
    abstract suspend fun backupParts(mediaKey: String): List<BackupPartEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertBackupPart(part: BackupPartEntity)

    @Query("DELETE FROM backup_parts")
    abstract suspend fun clearBackupParts()

    @Query("DELETE FROM backup_parts WHERE mediaKey = :mediaKey")
    abstract suspend fun deleteBackupParts(mediaKey: String)

    // ---- Auto Backup (Phase 2) ----

    @Query("SELECT * FROM backup_items WHERE mediaKey = :mediaKey")
    abstract suspend fun backupItem(mediaKey: String): BackupItemEntity?

    @Query("SELECT * FROM backup_items")
    abstract suspend fun backupItems(): List<BackupItemEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertBackupItems(items: List<BackupItemEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertBackupItem(item: BackupItemEntity)

    @Query(
        "SELECT * FROM backup_items WHERE state IN ('pending', 'failed') " +
            "ORDER BY dateTakenMs ASC, mediaKey ASC",
    )
    abstract suspend fun backupQueue(): List<BackupItemEntity>

    @Query("UPDATE backup_items SET state = 'pending' WHERE state = 'uploading'")
    abstract suspend fun resetUploadingBackupItems()

    @Query(
        "SELECT " +
            "COALESCE(SUM(CASE WHEN state = 'done' THEN 1 ELSE 0 END), 0) AS done, " +
            "COALESCE(SUM(CASE WHEN state IN ('pending', 'uploading') THEN 1 ELSE 0 END), 0) AS pending, " +
            "COALESCE(SUM(CASE WHEN state = 'failed' THEN 1 ELSE 0 END), 0) AS failed " +
            "FROM backup_items",
    )
    abstract fun backupCountsFlow(): Flow<BackupCounts>

    @Query(
        "SELECT COUNT(*) FROM backup_items WHERE sha256 = :sha256 " +
            "AND sha256 IS NOT NULL AND state = 'done'",
    )
    abstract suspend fun backupDoneCountByHash(sha256: String): Int

    @Query("SELECT * FROM backup_folders")
    abstract suspend fun backupFolders(): List<BackupFolderEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertBackupFolder(folder: BackupFolderEntity)

    @Query("DELETE FROM backup_items")
    abstract suspend fun clearBackupItems()

    @Query("DELETE FROM backup_items WHERE mediaKey = :mediaKey")
    abstract suspend fun deleteBackupItem(mediaKey: String)

    @Query("DELETE FROM backup_folders WHERE folderKey = :folderKey")
    abstract suspend fun deleteBackupFolderByKey(folderKey: String)

    /** Folder deleted: drop its backup queue rows so counts stay true and
     *  a still-selected source folder can be backed up afresh. */
    @Query("DELETE FROM backup_items WHERE folderChatId = :chatId")
    abstract suspend fun deleteBackupItemsInFolder(chatId: Long)

    @Query(
        "DELETE FROM backup_parts WHERE mediaKey IN " +
            "(SELECT mediaKey FROM backup_items WHERE folderChatId = :chatId)",
    )
    abstract suspend fun deleteBackupPartsInFolder(chatId: Long)

    @Query("DELETE FROM backup_folders WHERE chatId = :chatId")
    abstract suspend fun deleteBackupFolderMapping(chatId: Long)

    /** Folder renamed: keep the source-folder mapping pointing at it, or
     *  the next backup would recreate a folder under the old name. */
    @Query("UPDATE backup_folders SET folderName = :name WHERE chatId = :chatId")
    abstract suspend fun updateBackupFolderName(chatId: Long, name: String)

    @Query(
        "UPDATE backup_items SET folderName = :name WHERE folderChatId = :chatId",
    )
    abstract suspend fun updateBackupItemFolderName(chatId: Long, name: String)

    // ---- Gallery delete / rename ----

    @Query("DELETE FROM files WHERE chatId = :chatId AND messageId = :messageId")
    abstract suspend fun deleteFile(chatId: Long, messageId: Long)

    @Query(
        "DELETE FROM file_parts WHERE chatId = :chatId AND groupSha256 = :groupSha256",
    )
    abstract suspend fun deleteFilePartsForGroup(chatId: Long, groupSha256: String)

    @Query(
        "UPDATE files SET name = :name WHERE chatId = :chatId AND messageId = :messageId",
    )
    abstract suspend fun renameFile(chatId: Long, messageId: Long, name: String)

    /**
     * Tombstone for a Gallery-deleted backup file: the row stays (state
     * 'deleted') so Auto Backup does not resurrect a file the user
     * deliberately deleted. Only the copy in that folder is tombstoned.
     */
    @Query(
        "UPDATE backup_items SET state = 'deleted' " +
            "WHERE sha256 = :sha256 AND folderChatId = :chatId",
    )
    abstract suspend fun markBackupDeletedByHash(sha256: String, chatId: Long)

    @Query("DELETE FROM backup_folders")
    abstract suspend fun clearBackupFolders()

    /**
     * Atomically replaces one folder's index rows after a rescan.
     * Delete+insert in separate transactions made the Gallery flash
     * "No videos yet" mid-scan (and cells/thumbnails churn); inside
     * one transaction observers only ever see the old or the new set.
     */
    @Transaction
    open suspend fun replaceFolderIndex(
        chatId: Long,
        files: List<FileEntity>,
        parts: List<FilePartEntity>,
    ) {
        deleteFilesInFolder(chatId)
        if (files.isNotEmpty()) upsertFiles(files)
        deleteFilePartsInFolder(chatId)
        if (parts.isNotEmpty()) upsertFileParts(parts)
    }
}

@Database(
    entities = [
        FolderEntity::class, FileEntity::class,
        BackupItemEntity::class, BackupFolderEntity::class,
        FilePartEntity::class, BackupPartEntity::class,
    ],
    version = 3,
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

        fun get(context: Context): IndexDb = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                context.applicationContext,
                IndexDb::class.java,
                "televault-index.db",
            ).addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                // Only unknown future/older schemas fall back; 1 -> 2 keeps
                // the index and adds the backup tables.
                .fallbackToDestructiveMigration()
                .build().also { instance = it }
        }
    }
}
