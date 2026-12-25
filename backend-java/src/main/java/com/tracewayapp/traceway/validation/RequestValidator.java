package com.tracewayapp.traceway.validation;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.tracewayapp.traceway.error.ApiException;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * Checks the constraints of a request, for a service that has to look something up first: an edit of what does not exist
 * answers 404 whatever it says. A controller has {@code @Valid} for everything else.
 */
@Component
public class RequestValidator {
    private final Validator validator;

    RequestValidator(Validator validator) {
        this.validator = validator;
    }

    /** Refuses a request that breaks a rule. */
    public void check(Record request) {
        Collection<ConstraintViolation<Record>> broken = validator.validate(request);
        if (!broken.isEmpty()) {
            throw refusal(request.getClass(), broken);
        }
    }

    /**
     * What the client is told: the first broken rule in the order of the fields. A constraint with a message of its own is a
     * rule of the product, told to the person who filled in the form with a 422. One without is about the shape of the
     * request, a 400, and comes first.
     */
    public static ApiException refusal(Class<?> request, Collection<? extends ConstraintViolation<?>> broken) {
        List<String> order = request.isRecord()
                ? Arrays.stream(request.getRecordComponents()).map(component -> component.getName()).toList() : List.of();
        ConstraintViolation<?> first = broken.stream()
                .min(Comparator.comparing((ConstraintViolation<?> it) -> !isAboutShape(it))
                        .thenComparingInt(it -> order.indexOf(it.getPropertyPath().iterator().next().getName())))
                .orElseThrow();
        return isAboutShape(first)
                ? ApiException.badRequest(field(request, first) + " " + first.getMessage())
                : ApiException.invalid(first.getMessage());
    }

    private static boolean isAboutShape(ConstraintViolation<?> broken) {
        return broken.getMessageTemplate().startsWith("{");
    }

    /** The field as the client sent it: what is unwrapped has no name in the JSON. */
    private static String field(Class<?> request, ConstraintViolation<?> broken) {
        String path = broken.getPropertyPath().toString();
        String component = broken.getPropertyPath().iterator().next().getName();
        boolean unwrapped = request.isRecord() && Arrays.stream(request.getRecordComponents())
                .anyMatch(it -> it.getName().equals(component) && it.getAccessor().isAnnotationPresent(JsonUnwrapped.class));
        return unwrapped ? path.substring(component.length() + 1) : path;
    }
}
