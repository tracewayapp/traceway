package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.prometheus.PrometheusRefusal;
import com.tracewayapp.traceway.dto.prometheus.PrometheusResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.query.QueryError;
import com.tracewayapp.traceway.web.BodyErrors;
import com.tracewayapp.traceway.web.StatusText;
import com.tracewayapp.traceway.web.error.ApiExceptionHandler;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Answers every error of the {@link PrometheusController}, those of the access checks included, as Prometheus does. */
@RestControllerAdvice(assignableTypes = PrometheusController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
class PrometheusErrors {
    /** As nginx and Prometheus say that nobody waited for the answer. */
    private static final int CLIENT_CLOSED_REQUEST = 499;

    @ExceptionHandler
    ResponseEntity<PrometheusResponse<Void>> unanswered(QueryError error, HttpServletRequest request,
            HttpServletResponse response) {
        int status = switch (error.type()) {
            case BAD_DATA -> 400;
            case EXECUTION -> 422;
            case TIMEOUT -> 503;
            case CANCELED -> CLIENT_CLOSED_REQUEST;
            case INTERNAL -> 500;
        };
        String message = error.getMessage();
        if (error.type() == QueryError.Type.INTERNAL) {
            ApiExceptionHandler.report(new IllegalStateException("prometheus API: " + message, error), request, response);
            message = "the metrics could not be read";
        }
        return unanswered(new ApiException(status, message), error.type(), request);
    }

    @ExceptionHandler
    ResponseEntity<PrometheusResponse<Void>> tooLarge(BodyErrors.MaxBytesException error, HttpServletRequest request) {
        return unanswered(new ApiException(413, "the request body is too large"), QueryError.Type.BAD_DATA, request);
    }

    private static ResponseEntity<PrometheusResponse<Void>> unanswered(ApiException error, QueryError.Type type,
            HttpServletRequest request) {
        return ResponseEntity.status(error.status()).headers(ApiExceptionHandler.headers(error, request))
                .body(PrometheusResponse.failure(type.toString(), error.getMessage()));
    }

    @ExceptionHandler
    ResponseEntity<PrometheusRefusal> refused(ApiException error, HttpServletRequest request) {
        String message = error.body() == null ? StatusText.of(error.status()) : error.getMessage();
        return ResponseEntity.status(error.status()).headers(ApiExceptionHandler.headers(error, request))
                .body(PrometheusRefusal.of(typeOf(error.status()), message));
    }

    @ExceptionHandler
    ResponseEntity<PrometheusRefusal> failed(Throwable error, HttpServletRequest request, HttpServletResponse response) {
        ApiExceptionHandler.report(error, request, response);
        return response.isCommitted() ? null : refused(ApiException.empty(500), request);
    }

    private static String typeOf(int status) {
        return switch (status) {
            case 401 -> "unauthorized";
            case 403 -> "forbidden";
            case 404 -> "not_found";
            case 503 -> "unavailable";
            default -> status >= 500 ? "internal" : "bad_data";
        };
    }
}
