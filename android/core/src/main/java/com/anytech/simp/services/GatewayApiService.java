package com.anytech.simp.services;

import com.anytech.simp.dtos.ApiResponse;
import com.anytech.simp.dtos.SMSDTO;
import com.anytech.simp.dtos.SMSForwardResponseDTO;
import com.anytech.simp.dtos.RegisterDeviceInputDTO;
import com.anytech.simp.dtos.RegisterDeviceResponseDTO;
import com.anytech.simp.dtos.SmsBatchMessageResponseDTO;

import retrofit2.Call;
import retrofit2.http.Body;
import retrofit2.http.Header;
import retrofit2.http.PATCH;
import retrofit2.http.POST;
import retrofit2.http.Path;
import retrofit2.http.GET;
import retrofit2.http.Query;

public interface GatewayApiService {
    @POST("devices")
    Call<RegisterDeviceResponseDTO> registerDevice(@Header("x-enrollment-token") String apiKey, @Body() RegisterDeviceInputDTO body);

    @PATCH("devices/{deviceId}")
    Call<RegisterDeviceResponseDTO> updateDevice(@Path("deviceId") String deviceId, @Header("x-api-key") String apiKey, @Body() RegisterDeviceInputDTO body);

    @POST("devices/{deviceId}/receive-sms")
    Call<SMSForwardResponseDTO> sendReceivedSMS(@Path("deviceId") String deviceId, @Header("x-api-key") String apiKey, @Body() SMSDTO body);

    @POST("devices/{deviceId}/receive-sms")
    Call<com.google.gson.JsonObject> sendReceivedMms(@Path("deviceId") String deviceId, @Header("x-api-key") String apiKey, @Body() com.google.gson.JsonObject body);

    @GET("devices/{deviceId}/media/{mediaId}")
    Call<ApiResponse<com.google.gson.JsonObject>> getMedia(@Path("deviceId") String deviceId, @Path("mediaId") String mediaId, @Header("x-api-key") String apiKey);

    @PATCH("devices/{deviceId}/sms-status")
    Call<SMSForwardResponseDTO> updateSMSStatus(@Path("deviceId") String deviceId, @Header("x-api-key") String apiKey, @Body() SMSDTO body);

    @GET("sms-batch/{smsBatchId}/message")
    Call<ApiResponse<SmsBatchMessageResponseDTO>> getSmsBatchMessage(
            @Path("smsBatchId") String smsBatchId,
            @Header("x-api-key") String apiKey,
            @Query("otp") String otp
    );
}
