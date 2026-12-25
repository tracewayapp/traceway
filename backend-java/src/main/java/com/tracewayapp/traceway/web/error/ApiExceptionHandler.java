package com.tracewayapp.traceway.web.error;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.error.UnavailableException;
import com.tracewayapp.traceway.validation.RequestValidator;
import com.tracewayapp.traceway.web.ApiRequest;
import com.tracewayapp.traceway.web.BodyErrors;
import com.tracewayapp.traceway.web.RoutePattern;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.ConstraintViolation;
import java.util.List;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/**
 * Turns exceptions into the answers of the API: {@code {"error": message}} for what the client did wrong, and an empty 500
 * for everything else, which is logged and reported instead.
 */
@RestControllerAdvice
public class ApiExceptionHandler {
    private static final String MALFORMED = "Invalid request body";
    private static final String RETRY_SECONDS = "2";

    @ExceptionHandler
    ResponseEntity<Object> refused(ApiException error, HttpServletRequest request) {
        return answer(error, request);
    }

    @ExceptionHandler
    ResponseEntity<Object> unreadable(HttpMessageNotReadableException error, HttpServletRequest request) {
        return answer(refusal(error), request);
    }

    /** What a client is told about a body that could not be read. */
    public static ApiException refusal(Throwable error) {
        BodyErrors.Rejection rejection = BodyErrors.classify(error);
        return rejection == null ? ApiException.badRequest(MALFORMED) : new ApiException(rejection.status(), rejection.message());
    }

    @ExceptionHandler
    ResponseEntity<Object> invalid(MethodArgumentNotValidException error, HttpServletRequest request) {
        List<ConstraintViolation<?>> broken = error.getBindingResult().getFieldErrors().stream()
                .<ConstraintViolation<?>>map(field -> field.unwrap(ConstraintViolation.class)).toList();
        return answer(RequestValidator.refusal(error.getParameter().getParameterType(), broken), request);
    }

    @ExceptionHandler
    ResponseEntity<Object> mistyped(MethodArgumentTypeMismatchException error, HttpServletRequest request) {
        return answer(ApiException.badRequest("Invalid " + error.getName()), request);
    }

    @ExceptionHandler
    ResponseEntity<Object> unknown(HttpRequestMethodNotSupportedException error, HttpServletRequest request) {
        return answer(ApiException.notFound("Not found"), request);
    }

    @ExceptionHandler
    ResponseEntity<Object> unavailable(UnavailableException error, HttpServletRequest request, HttpServletResponse response) {
        report(503, error.getCause(), request, response);
        return answer(ApiException.empty(503).with(HttpHeaders.RETRY_AFTER, RETRY_SECONDS), request);
    }

    @ExceptionHandler
    ResponseEntity<Object> failed(Throwable error, HttpServletRequest request, HttpServletResponse response) {
        if (error instanceof ErrorResponse known && known.getStatusCode().is4xxClientError()) {
            return answer(new ApiException(known.getStatusCode().value(), known.getBody().getDetail()), request);
        }
        report(error, request, response);
        return response.isCommitted() ? null : answer(ApiException.empty(500), request);
    }

    /** Logs what the server got wrong and keeps it for the span of the request. */
    public static void report(Throwable error, HttpServletRequest request, HttpServletResponse response) {
        report(500, error, request, response);
    }

    private static void report(int status, Throwable error, HttpServletRequest request, HttpServletResponse response) {
        ApiRequest api = ApiRequest.of(request);
        // The pattern of the route: a path can hold a secret, such as an invitation or a password reset token.
        String route = request.getMethod() + " " + RoutePattern.of(request);
        Log.localError(response.isCommitted() ? route + " failed after it had answered " + response.getStatus()
                : route + " answered " + status + " after " + api.elapsedNanos() / 1_000_000 + " ms", error);
        api.failed(error);
    }

    /** The answer a client gets for a refusal. */
    public static ResponseEntity<Object> answer(ApiException error, HttpServletRequest request) {
        return ResponseEntity.status(error.status()).headers(headers(error, request)).body(error.body());
    }

    /** The headers of a refusal, which ends the connection when the client is still sending a body nobody will read. */
    public static HttpHeaders headers(ApiException error, HttpServletRequest request) {
        HttpHeaders headers = new HttpHeaders();
        error.headers().forEach(headers::set);
        if (ApiRequest.of(request).closing()) {
            headers.setConnection("close");
        }
        return headers;
    }
}
