package ru.vkysno.app.data.remote

import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.Path
import ru.vkysno.app.data.remote.dto.ConfirmPaymentRequestDto
import ru.vkysno.app.data.remote.dto.CreateOrderRequestDto
import ru.vkysno.app.data.remote.dto.HeartbeatRequestDto
import ru.vkysno.app.data.remote.dto.HealthResponseDto
import ru.vkysno.app.data.remote.dto.LoginRequestDto
import ru.vkysno.app.data.remote.dto.LoginResponseDto
import ru.vkysno.app.data.remote.dto.MenuSnapshotResponseDto
import ru.vkysno.app.data.remote.dto.OrderDto
import ru.vkysno.app.data.remote.dto.PairDeviceRequestDto
import ru.vkysno.app.data.remote.dto.PairDeviceResponseDto

interface VkysnoApi {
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
}
