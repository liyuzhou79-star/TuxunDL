package com.tuxundl.android.service.data

import androidx.room.*
import java.util.*

@Dao
@TypeConverters(Converters::class)
interface ImportedDao {
    @Query("SELECT * FROM imported WHERE uuid = :uuid")
    suspend fun queryByUUID(uuid: UUID): Imported?

    @Query("SELECT uuid FROM imported ORDER BY createdAt")
    suspend fun queryAllUUIDs(): List<UUID>

    // Batch read for rescheduleAll/queryAll: one query for every
    // row instead of queryAllUUIDs + one queryByUUID per profile
    // (N+1 on the :background cold-start path).
    @Query("SELECT * FROM imported ORDER BY createdAt")
    suspend fun queryAll(): List<Imported>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(imported: Imported): Long

    @Update(onConflict = OnConflictStrategy.ABORT)
    suspend fun update(imported: Imported)

    @Query("DELETE FROM imported WHERE uuid = :uuid")
    suspend fun remove(uuid: UUID)

    @Query("SELECT EXISTS(SELECT 1 FROM imported WHERE uuid = :uuid)")
    suspend fun exists(uuid: UUID): Boolean
}