package ru.vkysno.app.domain.repository

import ru.vkysno.app.domain.model.MenuCategory

interface MenuRepository {
    suspend fun loadMenu(): Result<List<MenuCategory>>
}
