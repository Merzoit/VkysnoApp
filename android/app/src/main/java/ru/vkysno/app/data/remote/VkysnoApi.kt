package ru.vkysno.app.data.remote

import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.Query
import ru.vkysno.app.data.remote.dto.ConfirmPaymentRequestDto
import ru.vkysno.app.data.remote.dto.CreateOrderRequestDto
import ru.vkysno.app.data.remote.dto.HeartbeatRequestDto
import ru.vkysno.app.data.remote.dto.HealthResponseDto
import ru.vkysno.app.data.remote.dto.KitchenItemDto
import ru.vkysno.app.data.remote.dto.KitchenOrdersResponseDto
import ru.vkysno.app.data.remote.dto.KitchenStatusUpdateRequestDto
import ru.vkysno.app.data.remote.dto.LoginRequestDto
import ru.vkysno.app.data.remote.dto.LoginResponseDto
import ru.vkysno.app.data.remote.dto.MenuSnapshotResponseDto
import ru.vkysno.app.data.remote.dto.OrderDto
import ru.vkysno.app.data.remote.dto.PairDeviceRequestDto
import ru.vkysno.app.data.remote.dto.PairDeviceResponseDto

interface VkysnoApi {
    @POST("api/v1/customers/sync/")
    suspend fun syncCustomer(@Body body: okhttp3.RequestBody): Response<ru.vkysno.app.data.remote.dto.CustomerSyncDto>

    @GET("api/v1/customers/qr/display/")
    suspend fun customerQr(
        @retrofit2.http.Query("local_id") localId: String,
    ): Response<ru.vkysno.app.data.remote.dto.CustomerQrDto>

    @GET("api/health/")
    suspend fun health(): Response<HealthResponseDto>

    @POST("api/v1/devices/pair/")
    suspend fun pairDevice(@Body body: PairDeviceRequestDto): Response<PairDeviceResponseDto>

    @POST("api/v1/devices/heartbeat/")
    suspend fun heartbeat(@Body body: HeartbeatRequestDto): Response<Unit>

    @POST("api/v1/auth/login/")
    suspend fun login(@Body body: LoginRequestDto): Response<LoginResponseDto>

    @GET("api/v1/menu/")
    suspend fun menuSnapshot(): Response<MenuSnapshotResponseDto>

    @POST("api/v1/orders/")
    suspend fun createOrder(@Body body: CreateOrderRequestDto): Response<OrderDto>

    @GET("api/v1/orders/{orderId}/")
    suspend fun getOrder(@Path("orderId") orderId: String): Response<OrderDto>

    @POST("api/v1/orders/{orderId}/confirm-payment/")
    suspend fun confirmPayment(
        @Path("orderId") orderId: String,
        @Body body: ConfirmPaymentRequestDto,
    ): Response<OrderDto>

    @GET("api/v1/kitchen/orders/")
    suspend fun kitchenOrders(
        @Query("status") status: String? = null,
    ): Response<KitchenOrdersResponseDto>

    @GET("api/v1/kitchen/items/{itemId}/")
    suspend fun kitchenItem(
        @Path("itemId") itemId: String,
    ): Response<KitchenItemDto>

    @POST("api/v1/kitchen/items/{itemId}/status/")
    suspend fun updateKitchenItemStatus(
        @Path("itemId") itemId: String,
        @Body body: KitchenStatusUpdateRequestDto,
    ): Response<KitchenItemDto>

    @GET("api/v1/kitchen/tasks/{taskId}/")
    suspend fun kitchenTask(
        @Path("taskId") taskId: String,
    ): Response<KitchenItemDto>

    @POST("api/v1/kitchen/tasks/{taskId}/status/")
    suspend fun updateKitchenTaskStatus(
        @Path("taskId") taskId: String,
        @Body body: KitchenStatusUpdateRequestDto,
    ): Response<KitchenItemDto>
}
