package app.televault.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "folders")
data class FolderEntity(
    @PrimaryKey val chatId: Long,
    val name: String,
    val createdAtEpochSeconds: Long = 0,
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
)

@Dao
interface IndexDao {
    @Query("SELECT * FROM folders ORDER BY name COLLATE NOCASE")
    fun foldersFlow(): Flow<List<FolderEntity>>

    @Query("SELECT * FROM folders")
    suspend fun folders(): List<FolderEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertFolder(folder: FolderEntity)

    @Query("DELETE FROM folders WHERE chatId = :chatId")
    suspend fun deleteFolder(chatId: Long)

    @Query("SELECT * FROM files ORDER BY epochSeconds DESC, messageId DESC")
    fun filesFlow(): Flow<List<FileEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertFiles(files: List<FileEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertFile(file: FileEntity)

    @Query("SELECT * FROM files WHERE chatId = :chatId")
    suspend fun filesInFolder(chatId: Long): List<FileEntity>

    @Query("DELETE FROM files WHERE chatId = :chatId")
    suspend fun deleteFilesInFolder(chatId: Long)

    @Query("UPDATE files SET localPath = :path WHERE chatId = :chatId AND messageId = :messageId")
    suspend fun setLocalPath(chatId: Long, messageId: Long, path: String)

    @Query("UPDATE files SET thumbPath = :path WHERE chatId = :chatId AND messageId = :messageId")
    suspend fun setThumbPath(chatId: Long, messageId: Long, path: String)

    @Query("UPDATE files SET durationSeconds = :seconds WHERE chatId = :chatId AND messageId = :messageId")
    suspend fun setDuration(chatId: Long, messageId: Long, seconds: Int)

    @Query("DELETE FROM files")
    suspend fun clearFiles()

    @Query("DELETE FROM folders")
    suspend fun clearFolders()

    @Query("SELECT COUNT(*) FROM files WHERE sha256 = :sha256 AND sha256 != ''")
    suspend fun countByHash(sha256: String): Int
}

@Database(entities = [FolderEntity::class, FileEntity::class], version = 1, exportSchema = false)
abstract class IndexDb : RoomDatabase() {
    abstract fun dao(): IndexDao

    companion object {
        @Volatile
        private var instance: IndexDb? = null

        fun get(context: Context): IndexDb = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                context.applicationContext,
                IndexDb::class.java,
                "televault-index.db",
            ).fallbackToDestructiveMigration().build().also { instance = it }
        }
    }
}
