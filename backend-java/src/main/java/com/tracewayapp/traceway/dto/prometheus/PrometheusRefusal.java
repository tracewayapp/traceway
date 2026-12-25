package com.tracewayapp.traceway.dto.prometheus;

/** What the Prometheus API answers to a request it did not try to evaluate, such as one without access. */
public record PrometheusRefusal(String error, String errorType, String status) {
    public static PrometheusRefusal of(String errorType, String error) {
        return new PrometheusRefusal(error, errorType, "error");
    }
}
