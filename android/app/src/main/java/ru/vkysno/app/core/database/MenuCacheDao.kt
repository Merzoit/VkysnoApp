package ru.vkysno.app.core.database

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert

@Dao
abstract class MenuCacheDao {

    @Query("SELECT * FROM menu_category_cache ORDER BY sortOrder ASC, name ASC")
    abstract suspend fun getCategories(): List<MenuCategoryEntity>

    @Query("SELECT * FROM menu_category_cache WHERE id = :id LIMIT 1")
    abstract suspend fun getCategory(id: String): MenuCategoryEntity?

    @Query("SELECT * FROM menu_product_cache ORDER BY name ASC")
    abstract suspend fun getProducts(): List<MenuProductEntity>

    @Query(
        """
        SELECT * FROM menu_product_cache
        WHERE categoryId = :categoryId
        ORDER BY name ASC
        """,
    )
    abstract suspend fun getProductsByCategory(categoryId: String): List<MenuProductEntity>

    @Query("SELECT * FROM menu_product_cache WHERE id = :id LIMIT 1")
    abstract suspend fun getProduct(id: String): MenuProductEntity?

    @Query("SELECT * FROM kitchen_station_cache ORDER BY sortOrder ASC, code ASC")
    abstract suspend fun getStations(): List<KitchenStationEntity>

    @Query("SELECT * FROM kitchen_station_cache WHERE id = :id LIMIT 1")
    abstract suspend fun getStation(id: String): KitchenStationEntity?

    @Query("SELECT * FROM kitchen_station_cache WHERE code = :code LIMIT 1")
    abstract suspend fun getStationByCode(code: String): KitchenStationEntity?

    /** UPSERT (ON CONFLICT DO UPDATE) — avoids REPLACE delete that breaks child FKs. */
    @Upsert
    abstract suspend fun upsertStations(stations: List<KitchenStationEntity>)

    @Upsert
    abstract suspend fun upsertCategories(categories: List<MenuCategoryEntity>)

    @Upsert
    abstract suspend fun upsertProducts(products: List<MenuProductEntity>)

    @Query("DELETE FROM menu_product_cache WHERE id NOT IN (:keepIds)")
    abstract suspend fun deleteProductsNotIn(keepIds: List<String>)

    @Query("DELETE FROM menu_product_cache")
    abstract suspend fun deleteAllProducts()

    @Query("DELETE FROM menu_category_cache WHERE id NOT IN (:keepIds)")
    abstract suspend fun deleteCategoriesNotIn(keepIds: List<String>)

    @Query("DELETE FROM menu_category_cache")
    abstract suspend fun deleteAllCategories()

    @Query("DELETE FROM kitchen_station_cache WHERE id NOT IN (:keepIds)")
    abstract suspend fun deleteStationsNotIn(keepIds: List<String>)

    @Query("DELETE FROM kitchen_station_cache")
    abstract suspend fun deleteAllStations()

    /**
     * Safe full-cache refresh: upsert stations → categories → products, then drop orphans.
     * Order respects FK constraints. Empty keep-lists clear the corresponding table.
     */
    @Transaction
    open suspend fun replaceMenuCache(
        stations: List<KitchenStationEntity>,
        categories: List<MenuCategoryEntity>,
        products: List<MenuProductEntity>,
    ) {
        upsertStations(stations)
        upsertCategories(categories)
        upsertProducts(products)

        val stationIds = stations.map { it.id }
        val categoryIds = categories.map { it.id }
        val productIds = products.map { it.id }

        if (productIds.isEmpty()) {
            deleteAllProducts()
        } else {
            deleteProductsNotIn(productIds)
        }
        if (categoryIds.isEmpty()) {
            deleteAllCategories()
        } else {
            deleteCategoriesNotIn(categoryIds)
        }
        if (stationIds.isEmpty()) {
            deleteAllStations()
        } else {
            deleteStationsNotIn(stationIds)
        }
    }
}
