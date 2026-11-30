package ru.vkysno.app.core.database

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface RegisteredDeviceDao {
    @Query("SELECT * FROM registered_device LIMIT 1")
    fun observe(): Flow<RegisteredDeviceEntity?>

    @Query("SELECT * FROM registered_device LIMIT 1")
    suspend fun get(): RegisteredDeviceEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: RegisteredDeviceEntity)

    @Query("DELETE FROM registered_device")
    suspend fun clear()
}
