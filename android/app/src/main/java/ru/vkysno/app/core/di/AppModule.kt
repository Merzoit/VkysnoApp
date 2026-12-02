package ru.vkysno.app.core.di

import android.content.Context
import androidx.room.Room
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory
import ru.vkysno.app.core.database.KitchenItemDao
import ru.vkysno.app.core.database.LocalOrderDao
import ru.vkysno.app.core.database.MenuCacheDao
import ru.vkysno.app.core.database.Migrations
import ru.vkysno.app.core.database.OutboxDao
import ru.vkysno.app.core.database.RegisteredDeviceDao
import ru.vkysno.app.core.database.SyncStateDao
import ru.vkysno.app.core.database.VkysnoDatabase
import ru.vkysno.app.core.sync.SyncClock
import ru.vkysno.app.core.sync.SystemSyncClock
import ru.vkysno.app.core.network.AuthInterceptor
import ru.vkysno.app.core.network.DynamicBaseUrlInterceptor
import ru.vkysno.app.core.network.JwtAuthInterceptor
import ru.vkysno.app.core.network.SafeHttpLoggingInterceptor
import ru.vkysno.app.core.network.ServerUrlPolicyInterceptor
import ru.vkysno.app.core.work.AndroidHeartbeatCoordinator
import ru.vkysno.app.core.work.AndroidSyncCoordinator
import ru.vkysno.app.core.work.HeartbeatCoordinator
import ru.vkysno.app.core.work.SyncCoordinator
import ru.vkysno.app.data.remote.VkysnoApi
import ru.vkysno.app.data.repository.AuthRepositoryImpl
import ru.vkysno.app.data.repository.DeviceRepositoryImpl
import ru.vkysno.app.data.repository.KitchenRepositoryImpl
import ru.vkysno.app.data.repository.MenuRepositoryImpl
import ru.vkysno.app.data.repository.KitchenUpdateItemStatusUseCaseImpl
import ru.vkysno.app.data.repository.OperatorConfirmPaymentUseCaseImpl
import ru.vkysno.app.data.repository.OperatorCreateOrderUseCaseImpl
import ru.vkysno.app.data.repository.OrderRepositoryImpl
import ru.vkysno.app.domain.kitchen.KitchenUpdateItemStatusUseCase
import ru.vkysno.app.domain.operator.OperatorConfirmPaymentUseCase
import ru.vkysno.app.domain.operator.OperatorCreateOrderUseCase
import ru.vkysno.app.domain.repository.AuthRepository
import ru.vkysno.app.domain.repository.DeviceRepository
import ru.vkysno.app.domain.repository.KitchenRepository
import ru.vkysno.app.domain.repository.MenuRepository
import ru.vkysno.app.domain.repository.OrderRepository
import java.util.concurrent.TimeUnit
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object NetworkModule {

    @Provides
    @Singleton
    fun provideMoshi(): Moshi =
        Moshi.Builder()
            .addLast(KotlinJsonAdapterFactory())
            .build()

    @Provides
    @Singleton
    fun provideOkHttpClient(
        dynamicBaseUrlInterceptor: DynamicBaseUrlInterceptor,
        serverUrlPolicyInterceptor: ServerUrlPolicyInterceptor,
        authInterceptor: AuthInterceptor,
        jwtAuthInterceptor: JwtAuthInterceptor,
        loggingInterceptor: SafeHttpLoggingInterceptor,
    ): OkHttpClient =
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            // Never follow redirects automatically: cross-host redirects must not
            // carry X-Device-Token / X-Device-Id to another host.
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(dynamicBaseUrlInterceptor)
            .addInterceptor(serverUrlPolicyInterceptor)
            .addInterceptor(authInterceptor)
            .addInterceptor(jwtAuthInterceptor)
            .addInterceptor(loggingInterceptor)
            .build()

    @Provides
    @Singleton
    fun provideRetrofit(client: OkHttpClient, moshi: Moshi): Retrofit =
        Retrofit.Builder()
            // Placeholder — DynamicBaseUrlInterceptor rewrites host from DataStore.
            .baseUrl("http://127.0.0.1/")
            .client(client)
            .addConverterFactory(MoshiConverterFactory.create(moshi))
            .build()

    @Provides
    @Singleton
    fun provideVkysnoApi(retrofit: Retrofit): VkysnoApi =
        retrofit.create(VkysnoApi::class.java)
}

@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {

    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): VkysnoDatabase =
        Room.databaseBuilder(context, VkysnoDatabase::class.java, "vkysno.db")
            .addMigrations(*Migrations.ALL)
            // No destructive fallback — missing migrations must fail loudly.
            .build()

    @Provides
    @Singleton
    fun provideRegisteredDeviceDao(db: VkysnoDatabase): RegisteredDeviceDao =
        db.registeredDeviceDao()

    @Provides
    @Singleton
    fun provideMenuCacheDao(db: VkysnoDatabase): MenuCacheDao = db.menuCacheDao()

    @Provides
    @Singleton
    fun provideLocalOrderDao(db: VkysnoDatabase): LocalOrderDao = db.localOrderDao()

    @Provides
    @Singleton
    fun provideOutboxDao(db: VkysnoDatabase): OutboxDao = db.outboxDao()

    @Provides
    @Singleton
    fun provideKitchenItemDao(db: VkysnoDatabase): KitchenItemDao = db.kitchenItemDao()

    @Provides
    @Singleton
    fun provideSyncStateDao(db: VkysnoDatabase): SyncStateDao = db.syncStateDao()

    @Provides
    @Singleton
    fun provideSyncClock(): SyncClock = SystemSyncClock
}

@Module
@InstallIn(SingletonComponent::class)
abstract class RepositoryModule {
    @Binds
    @Singleton
    abstract fun bindCustomerRepository(
        impl: ru.vkysno.app.data.repository.CustomerRepositoryImpl,
    ): ru.vkysno.app.domain.repository.CustomerRepository

    @Binds
    @Singleton
    abstract fun bindDeviceRepository(impl: DeviceRepositoryImpl): DeviceRepository

    @Binds
    @Singleton
    abstract fun bindHeartbeatCoordinator(impl: AndroidHeartbeatCoordinator): HeartbeatCoordinator

    @Binds
    @Singleton
    abstract fun bindSyncCoordinator(impl: AndroidSyncCoordinator): SyncCoordinator

    @Binds
    @Singleton
    abstract fun bindMenuRepository(impl: MenuRepositoryImpl): MenuRepository

    @Binds
    @Singleton
    abstract fun bindOrderRepository(impl: OrderRepositoryImpl): OrderRepository

    @Binds
    @Singleton
    abstract fun bindOperatorCreateOrderUseCase(
        impl: OperatorCreateOrderUseCaseImpl,
    ): OperatorCreateOrderUseCase

    @Binds
    @Singleton
    abstract fun bindOperatorConfirmPaymentUseCase(
        impl: OperatorConfirmPaymentUseCaseImpl,
    ): OperatorConfirmPaymentUseCase

    @Binds
    @Singleton
    abstract fun bindAuthRepository(impl: AuthRepositoryImpl): AuthRepository

    @Binds
    @Singleton
    abstract fun bindKitchenRepository(impl: KitchenRepositoryImpl): KitchenRepository

    @Binds
    @Singleton
    abstract fun bindKitchenUpdateItemStatusUseCase(
        impl: KitchenUpdateItemStatusUseCaseImpl,
    ): KitchenUpdateItemStatusUseCase
}
