package ru.vkysno.app.core.database

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.TypeConverters

@Database(
    entities = [
        RegisteredDeviceEntity::class,
        KitchenStationEntity::class,
        MenuCategoryEntity::class,
        MenuProductEntity::class,
        LocalOrderEntity::class,
        LocalOrderItemEntity::class,
        OutboxOperationEntity::class,
        SyncStateEntity::class,
        KitchenItemEntity::class,
        LocalCustomerEntity::class,
        LocalCustomerConsentEntity::class,
    ],
    version = 5,
    exportSchema = true,
)
@TypeConverters(Converters::class)
abstract class VkysnoDatabase : RoomDatabase() {
    abstract fun registeredDeviceDao(): RegisteredDeviceDao
    abstract fun menuCacheDao(): MenuCacheDao
    abstract fun localOrderDao(): LocalOrderDao
    abstract fun outboxDao(): OutboxDao
    abstract fun syncStateDao(): SyncStateDao
    abstract fun kitchenItemDao(): KitchenItemDao
    abstract fun localCustomerDao(): LocalCustomerDao
}
