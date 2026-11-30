package ru.vkysno.app.core.database

import androidx.room.Database
import androidx.room.RoomDatabase

@Database(
    entities = [RegisteredDeviceEntity::class],
    version = 1,
    exportSchema = false,
)
abstract class VkysnoDatabase : RoomDatabase() {
    abstract fun registeredDeviceDao(): RegisteredDeviceDao
}
