package com.tracewayapp.traceway.validation;

import com.tracewayapp.traceway.dto.dashboards.WidgetRequest;
import com.tracewayapp.traceway.dto.telemetry.ListRequest;
import com.tracewayapp.traceway.dto.telemetry.RootListRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.json.Json;
import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RequestValidatorTest {
    private static String refusal(String json, Class<? extends Record> type) {
        try (ValidatorFactory validators = Validation.buildDefaultValidatorFactory()) {
            RequestValidator validator = new RequestValidator(validators.getValidator());
            ApiException refused = assertThrows(ApiException.class, () -> validator.check(Json.decode(json, type)));
            assertEquals(400, refused.status());
            return refused.getMessage();
        }
    }

    @Test
    void namesAFieldAsTheClientSentIt() {
        String page = "{\"pagination\": {\"page\": 1, \"pageSize\": 500}}";
        assertEquals("pagination.pageSize must be less than or equal to 100", refusal(page, ListRequest.class));
        assertEquals("pagination.pageSize must be less than or equal to 100", refusal(page, RootListRequest.class));
        assertEquals("pagination must not be null", refusal("{}", RootListRequest.class));
    }

    /** The title, which is a rule of the product, comes first in the request. */
    @Test
    void refusesTheShapeOfARequestFirst() {
        assertEquals("widgetType must not be empty", refusal("{}", WidgetRequest.class));
    }
}
