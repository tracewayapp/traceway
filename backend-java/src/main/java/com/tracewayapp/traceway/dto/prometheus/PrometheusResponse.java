package com.tracewayapp.traceway.dto.prometheus;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.tracewayapp.traceway.json.OmitEmpty;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * What the Prometheus API answers, the errors of a query included. {@link PrometheusRefusal} is for the others.
 *
 * @param data what was asked for, null in an error
 * @param infos remarks about a query that leave its result as good as it is
 */
public record PrometheusResponse<T>(String status, @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable T data,
        @OmitEmpty String errorType, @OmitEmpty String error, @OmitEmpty List<String> warnings,
        @OmitEmpty List<String> infos) {

    public static <T> PrometheusResponse<T> success(T data) {
        return success(data, List.of(), List.of());
    }

    public static <T> PrometheusResponse<T> success(T data, List<String> warnings, List<String> infos) {
        return new PrometheusResponse<>("success", data, "", "", warnings, infos);
    }

    public static PrometheusResponse<Void> failure(String errorType, String error) {
        return new PrometheusResponse<>("error", null, errorType, error, List.of(), List.of());
    }
}
