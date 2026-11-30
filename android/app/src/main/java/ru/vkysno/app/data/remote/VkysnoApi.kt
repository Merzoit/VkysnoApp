package ru.vkysno.app.data.remote

import ru.vkysno.app.data.remote.dto.HeartbeatRequestDto
import ru.vkysno.app.data.remote.dto.HealthResponseDto
import ru.vkysno.app.data.remote.dto.PairDeviceRequestDto
import ru.vkysno.app.data.remote.dto.PairDeviceResponseDto
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.POST

interface VkysnoApi {
    @GET("api/health/")
    suspend fun health(): Response<HealthResponseDto>

    @POST("api/v1/devices/pair/")
    suspend fun pairDevice(@Body body: PairDeviceRequestDto): Response<PairDeviceResponseDto>

    @POST("api/v1/devices/heartbeat/")
    suspend fun heartbeat(@Body body: HeartbeatRequestDto): Response<Unit>
}
