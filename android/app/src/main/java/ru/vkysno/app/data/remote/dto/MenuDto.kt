package ru.vkysno.app.data.remote.dto

import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass

@JsonClass(generateAdapter = true)
data class MenuSnapshotResponseDto(
    val categories: List<MenuCategoryDto> = emptyList(),
)

@JsonClass(generateAdapter = true)
data class MenuCategoryDto(
    val id: String,
    val name: String,
    val description: String? = null,
    @Json(name = "image_url") val imageUrl: String? = null,
    @Json(name = "sort_order") val sortOrder: Int = 0,
    @Json(name = "is_active") val isActive: Boolean = true,
    val version: Int = 0,
    @Json(name = "updated_at") val updatedAt: String? = null,
    val products: List<MenuProductDto> = emptyList(),
)

@JsonClass(generateAdapter = true)
data class MenuProductDto(
    val id: String,
    @Json(name = "category_id") val categoryId: String,
    val name: String,
    val description: String? = null,
    val price: Long,
    @Json(name = "image_url") val imageUrl: String? = null,
    @Json(name = "kitchen_station_code") val kitchenStationCode: String,
    @Json(name = "prep_time_minutes") val prepTimeMinutes: Int? = null,
    @Json(name = "sort_order") val sortOrder: Int = 0,
    @Json(name = "is_active") val isActive: Boolean = true,
    @Json(name = "is_available") val isAvailable: Boolean = true,
    val version: Int = 0,
    @Json(name = "updated_at") val updatedAt: String? = null,
)
