package ru.vkysno.app.core.database

import androidx.room.TypeConverter

class Converters {
    @TypeConverter
    fun fromLocalOrderSyncStatus(value: LocalOrderSyncStatus): String = value.name

    @TypeConverter
    fun toLocalOrderSyncStatus(value: String): LocalOrderSyncStatus =
        LocalOrderSyncStatus.valueOf(value)

    @TypeConverter
    fun fromOutboxStatus(value: OutboxStatus): String = value.name

    @TypeConverter
    fun toOutboxStatus(value: String): OutboxStatus = OutboxStatus.valueOf(value)

    @TypeConverter
    fun fromOutboxOperationType(value: OutboxOperationType): String = value.name

    @TypeConverter
    fun toOutboxOperationType(value: String): OutboxOperationType =
        OutboxOperationType.valueOf(value)

    @TypeConverter
    fun fromOutboxTargetKind(value: OutboxTargetKind): String = value.name

    @TypeConverter
    fun toOutboxTargetKind(value: String): OutboxTargetKind =
        OutboxTargetKind.valueOf(value)
}
