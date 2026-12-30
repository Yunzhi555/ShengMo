package com.shengmo.audioscribe.data.db

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Delete
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "history")
data class HistoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val fileName: String,
    val language: String,
    val engineId: String,
    val engineName: String,
    val createdAt: Long,
    val durationMs: Long,
    val elapsedMs: Long,
    val cueCount: Int,
    /** DONE / FAILED */
    val status: String,
    val srtText: String,
    val txtText: String,
    val errorMessage: String = "",
) {
    companion object {
        const val STATUS_DONE = "DONE"
        const val STATUS_FAILED = "FAILED"
    }
}

@Dao
interface HistoryDao {
    @Query("SELECT * FROM history ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<HistoryEntity>>

    @Query("SELECT * FROM history WHERE id = :id LIMIT 1")
    suspend fun findById(id: Long): HistoryEntity?

    @Insert
    suspend fun insert(entity: HistoryEntity): Long

    @Update
    suspend fun update(entity: HistoryEntity)

    @Delete
    suspend fun delete(entity: HistoryEntity)
}

@Database(entities = [HistoryEntity::class], version = 1, exportSchema = false)
abstract class AppDatabase : RoomDatabase() {
    abstract fun historyDao(): HistoryDao

    companion object {
        @Volatile
        private var instance: AppDatabase? = null

        fun get(context: Context): AppDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "shengmo.db",
                ).fallbackToDestructiveMigration().build().also { instance = it }
            }
        }
    }
}

object HistoryRepository {
    fun observe(context: Context): Flow<List<HistoryEntity>> = AppDatabase.get(context).historyDao().observeAll()

    suspend fun insert(context: Context, entity: HistoryEntity): Long = AppDatabase.get(context).historyDao().insert(entity)

    suspend fun update(context: Context, entity: HistoryEntity) = AppDatabase.get(context).historyDao().update(entity)

    suspend fun delete(context: Context, entity: HistoryEntity) = AppDatabase.get(context).historyDao().delete(entity)

    suspend fun findById(context: Context, id: Long): HistoryEntity? = AppDatabase.get(context).historyDao().findById(id)
}
