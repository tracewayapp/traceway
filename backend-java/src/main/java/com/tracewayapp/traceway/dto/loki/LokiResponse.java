package com.tracewayapp.traceway.dto.loki;

/** What the Loki API answers. Errors are plain text. */
public record LokiResponse<T>(String status, T data) {
    public static <T> LokiResponse<T> success(T data) {
        return new LokiResponse<>("success", data);
    }
}
