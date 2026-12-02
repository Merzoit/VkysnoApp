package ru.vkysno.app.core.database

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Room migrations. Never use destructive fallback — existing [registered_device] must survive.
 */
object Migrations {

    val MIGRATION_1_2 = object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `kitchen_station_cache` (
                  `id` TEXT NOT NULL,
                  `code` TEXT NOT NULL,
                  `name` TEXT NOT NULL,
                  `sortOrder` INTEGER NOT NULL,
                  `isActive` INTEGER NOT NULL,
                  `cachedAtEpochMs` INTEGER NOT NULL,
                  PRIMARY KEY(`id`)
                )
                """.trimIndent(),
            )
            db.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_kitchen_station_cache_code` ON `kitchen_station_cache` (`code`)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_kitchen_station_cache_sortOrder` ON `kitchen_station_cache` (`sortOrder`)",
            )

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `menu_category_cache` (
                  `id` TEXT NOT NULL,
                  `name` TEXT NOT NULL,
                  `sortOrder` INTEGER NOT NULL,
                  `isActive` INTEGER NOT NULL,
                  `cachedAtEpochMs` INTEGER NOT NULL,
                  PRIMARY KEY(`id`)
                )
                """.trimIndent(),
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_menu_category_cache_sortOrder` ON `menu_category_cache` (`sortOrder`)",
            )

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `menu_product_cache` (
                  `id` TEXT NOT NULL,
                  `categoryId` TEXT NOT NULL,
                  `name` TEXT NOT NULL,
                  `description` TEXT,
                  `priceKopecks` INTEGER NOT NULL,
                  `kitchenStationId` TEXT NOT NULL,
                  `kitchenStationCode` TEXT NOT NULL,
                  `isActive` INTEGER NOT NULL,
                  `isAvailable` INTEGER NOT NULL,
                  `cachedAtEpochMs` INTEGER NOT NULL,
                  PRIMARY KEY(`id`),
                  FOREIGN KEY(`categoryId`) REFERENCES `menu_category_cache`(`id`)
                    ON UPDATE CASCADE ON DELETE CASCADE,
                  FOREIGN KEY(`kitchenStationId`) REFERENCES `kitchen_station_cache`(`id`)
                    ON UPDATE CASCADE ON DELETE RESTRICT
                )
                """.trimIndent(),
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_menu_product_cache_categoryId` ON `menu_product_cache` (`categoryId`)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_menu_product_cache_kitchenStationId` ON `menu_product_cache` (`kitchenStationId`)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_menu_product_cache_isActive_isAvailable` ON `menu_product_cache` (`isActive`, `isAvailable`)",
            )

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `local_order` (
                  `orderUuid` TEXT NOT NULL,
                  `serverNumber` INTEGER,
                  `syncStatus` TEXT NOT NULL,
                  `paymentStatus` TEXT NOT NULL,
                  `previewTotalKopecks` INTEGER NOT NULL,
                  `serverTotalKopecks` INTEGER,
                  `menuVersion` INTEGER NOT NULL,
                  `clientCreatedAt` TEXT NOT NULL,
                  `createOperationId` TEXT NOT NULL,
                  `createPayloadHash` TEXT,
                  `createdAtEpochMs` INTEGER NOT NULL,
                  `updatedAtEpochMs` INTEGER NOT NULL,
                  PRIMARY KEY(`orderUuid`)
                )
                """.trimIndent(),
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_local_order_syncStatus` ON `local_order` (`syncStatus`)",
            )
            db.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_local_order_createOperationId` ON `local_order` (`createOperationId`)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_local_order_updatedAtEpochMs` ON `local_order` (`updatedAtEpochMs`)",
            )

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `local_order_item` (
                  `itemUuid` TEXT NOT NULL,
                  `orderUuid` TEXT NOT NULL,
                  `productId` TEXT NOT NULL,
                  `productNameSnapshot` TEXT NOT NULL,
                  `unitPriceKopecks` INTEGER NOT NULL,
                  `kitchenStationId` TEXT NOT NULL,
                  `kitchenStationCode` TEXT NOT NULL,
                  `quantity` INTEGER NOT NULL,
                  `comment` TEXT NOT NULL,
                  `menuVersion` INTEGER NOT NULL,
                  PRIMARY KEY(`itemUuid`),
                  FOREIGN KEY(`orderUuid`) REFERENCES `local_order`(`orderUuid`)
                    ON UPDATE CASCADE ON DELETE CASCADE
                )
                """.trimIndent(),
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_local_order_item_orderUuid` ON `local_order_item` (`orderUuid`)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_local_order_item_productId` ON `local_order_item` (`productId`)",
            )

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `outbox_operation` (
                  `operationId` TEXT NOT NULL,
                  `deviceId` TEXT NOT NULL,
                  `operationType` TEXT NOT NULL,
                  `entityId` TEXT NOT NULL,
                  `payload` TEXT NOT NULL,
                  `payloadHash` TEXT NOT NULL,
                  `createdAtEpochMs` INTEGER NOT NULL,
                  `retryCount` INTEGER NOT NULL,
                  `nextRetryAtEpochMs` INTEGER,
                  `status` TEXT NOT NULL,
                  `lastError` TEXT,
                  `serverResult` TEXT,
                  `dependsOnOperationId` TEXT,
                  `claimedAtEpochMs` INTEGER,
                  `claimedBy` TEXT,
                  `leaseUntilEpochMs` INTEGER,
                  PRIMARY KEY(`operationId`)
                )
                """.trimIndent(),
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_outbox_operation_status` ON `outbox_operation` (`status`)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_outbox_operation_nextRetryAtEpochMs` ON `outbox_operation` (`nextRetryAtEpochMs`)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_outbox_operation_entityId` ON `outbox_operation` (`entityId`)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_outbox_operation_deviceId` ON `outbox_operation` (`deviceId`)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_outbox_operation_dependsOnOperationId` ON `outbox_operation` (`dependsOnOperationId`)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_outbox_operation_status_nextRetryAtEpochMs` ON `outbox_operation` (`status`, `nextRetryAtEpochMs`)",
            )

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `sync_state` (
                  `id` INTEGER NOT NULL,
                  `lastSuccessfulPushAtEpochMs` INTEGER,
                  `lastSuccessfulPullAtEpochMs` INTEGER,
                  `lastMenuSyncAtEpochMs` INTEGER,
                  `lastKitchenSyncAtEpochMs` INTEGER,
                  `syncEnabled` INTEGER NOT NULL,
                  `lastSyncError` TEXT,
                  PRIMARY KEY(`id`)
                )
                """.trimIndent(),
            )

            // Preserve registered_device — no DROP / recreate.
        }
    }

    val MIGRATION_2_3 = object : Migration(2, 3) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `kitchen_item_cache` (
                  `itemId` TEXT NOT NULL,
                  `orderId` TEXT NOT NULL,
                  `orderNumber` INTEGER NOT NULL,
                  `productName` TEXT NOT NULL,
                  `quantity` INTEGER NOT NULL,
                  `comment` TEXT NOT NULL,
                  `stationCode` TEXT NOT NULL,
                  `serverStatus` TEXT NOT NULL,
                  `localDesiredStatus` TEXT,
                  `createdAt` TEXT NOT NULL,
                  `updatedAtEpochMs` INTEGER NOT NULL,
                  `cachedAtEpochMs` INTEGER NOT NULL,
                  PRIMARY KEY(`itemId`)
                )
                """.trimIndent(),
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_kitchen_item_cache_stationCode` ON `kitchen_item_cache` (`stationCode`)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_kitchen_item_cache_serverStatus` ON `kitchen_item_cache` (`serverStatus`)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_kitchen_item_cache_orderId` ON `kitchen_item_cache` (`orderId`)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_kitchen_item_cache_updatedAtEpochMs` ON `kitchen_item_cache` (`updatedAtEpochMs`)",
            )
        }
    }

    /**
     * Stage 7.0.1: kitchen_task_cache (taskId PK) + outbox.targetKind.
     *
     * Cache is wiped and refilled from REST (itemId≠taskId — cannot remap safely).
     * Existing outbox kitchen rows keep entityId + become LEGACY_ITEM (items/ endpoint).
     */
    val MIGRATION_3_4 = object : Migration(3, 4) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("DROP TABLE IF EXISTS `kitchen_item_cache`")
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `kitchen_task_cache` (
                  `taskId` TEXT NOT NULL,
                  `orderItemId` TEXT NOT NULL,
                  `orderId` TEXT NOT NULL,
                  `orderNumber` INTEGER NOT NULL,
                  `productName` TEXT NOT NULL,
                  `quantity` INTEGER NOT NULL,
                  `comment` TEXT NOT NULL,
                  `stationCode` TEXT NOT NULL,
                  `serverStatus` TEXT NOT NULL,
                  `localDesiredStatus` TEXT,
                  `createdAt` TEXT NOT NULL,
                  `updatedAtEpochMs` INTEGER NOT NULL,
                  `cachedAtEpochMs` INTEGER NOT NULL,
                  PRIMARY KEY(`taskId`)
                )
                """.trimIndent(),
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_kitchen_task_cache_stationCode` ON `kitchen_task_cache` (`stationCode`)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_kitchen_task_cache_serverStatus` ON `kitchen_task_cache` (`serverStatus`)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_kitchen_task_cache_orderId` ON `kitchen_task_cache` (`orderId`)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_kitchen_task_cache_orderItemId` ON `kitchen_task_cache` (`orderItemId`)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_kitchen_task_cache_updatedAtEpochMs` ON `kitchen_task_cache` (`updatedAtEpochMs`)",
            )

            db.execSQL(
                """
                ALTER TABLE `outbox_operation`
                ADD COLUMN `targetKind` TEXT NOT NULL DEFAULT 'LEGACY_ITEM'
                """.trimIndent(),
            )
        }
    }

    val MIGRATION_4_5 = object : Migration(4, 5) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("""
                CREATE TABLE local_customer (
                    localId TEXT NOT NULL PRIMARY KEY, deviceId TEXT NOT NULL, operationId TEXT NOT NULL,
                    serverId TEXT, firstName TEXT NOT NULL, lastName TEXT, phone TEXT NOT NULL,
                    birthDate TEXT NOT NULL, email TEXT, phoneVerified INTEGER NOT NULL,
                    emailVerified INTEGER NOT NULL, customerStatus TEXT NOT NULL, syncStatus TEXT NOT NULL,
                    matchRequestId TEXT, encryptedQr TEXT NOT NULL, qrValid INTEGER NOT NULL,
                    createdAtEpochMs INTEGER NOT NULL, updatedAtEpochMs INTEGER NOT NULL, lastSyncError TEXT
                )
            """.trimIndent())
            db.execSQL("CREATE INDEX index_local_customer_serverId ON local_customer (serverId)")
            db.execSQL("CREATE UNIQUE INDEX index_local_customer_operationId ON local_customer (operationId)")
            db.execSQL("""
                CREATE TABLE local_customer_consent (
                    localId TEXT NOT NULL, kind TEXT NOT NULL, version TEXT, source TEXT NOT NULL,
                    accepted INTEGER NOT NULL, acceptedAtEpochMs INTEGER NOT NULL, operatorId TEXT,
                    PRIMARY KEY (localId, kind),
                    FOREIGN KEY (localId) REFERENCES local_customer (localId) ON DELETE CASCADE
                )
            """.trimIndent())
            db.execSQL("ALTER TABLE local_order ADD COLUMN customerLocalId TEXT REFERENCES local_customer(localId) ON DELETE RESTRICT")
            db.execSQL("CREATE INDEX index_local_order_customerLocalId ON local_order (customerLocalId)")
        }
    }

    val ALL = arrayOf(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)
}
