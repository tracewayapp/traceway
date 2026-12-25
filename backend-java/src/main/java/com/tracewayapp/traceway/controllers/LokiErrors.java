package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.query.QueryError;
import com.tracewayapp.traceway.web.BodyErrors;
import com.tracewayapp.traceway.web.StatusText;
import com.tracewayapp.traceway.web.error.ApiExceptionHandler;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Answers every error of the {@link LokiController}, those of the access checks included, as Loki does: in plain text. */
@RestControllerAdvice(assignableTypes = LokiController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
class LokiErrors {
    private static final MediaType PLAIN_TEXT = MediaType.parseMediaType("text/plain; charset=utf-8");
    /** As nginx and Loki say that nobody waited for the answer. */
    private static final int CLIENT_CLOSED_REQUEST = 499;

    @ExceptionHandler
    ResponseEntity<String> unanswered(QueryError error, HttpServletRequest request, HttpServletResponse response) {
        int status = switch (error.type()) {
            case BAD_DATA, EXECUTION -> 400;
            case TIMEOUT -> 504;
            case CANCELED -> CLIENT_CLOSED_REQUEST;
            case INTERNAL -> 500;
        };
        String message = error.getMessage();
        if (error.type() == QueryError.Type.INTERNAL) {
            ApiExceptionHandler.report(new IllegalStateException("loki API: " + message, error), request, response);
            message = "the logs could not be read";
        }
        return refused(new ApiException(status, message), request);
    }

    @ExceptionHandler
    ResponseEntity<String> tooLarge(BodyErrors.MaxBytesException error, HttpServletRequest request) {
        return refused(new ApiException(413, "the request body is too large"), request);
    }

    @ExceptionHandler
    ResponseEntity<String> failed(Throwable error, HttpServletRequest request, HttpServletResponse response) {
        ApiExceptionHandler.report(error, request, response);
        return response.isCommitted() ? null : refused(ApiException.empty(500), request);
    }

    @ExceptionHandler
    ResponseEntity<String> refused(ApiException error, HttpServletRequest request) {
        String message = error.body() == null ? StatusText.of(error.status()) : error.getMessage();
        return ResponseEntity.status(error.status()).headers(ApiExceptionHandler.headers(error, request)).contentType(PLAIN_TEXT)
                .body(message);
    }
}
