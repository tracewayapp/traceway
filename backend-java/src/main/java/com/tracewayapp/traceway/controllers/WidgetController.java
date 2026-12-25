package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.DeletedResponse;
import com.tracewayapp.traceway.dto.dashboards.ReorderedResponse;
import com.tracewayapp.traceway.dto.dashboards.WidgetOrderRequest;
import com.tracewayapp.traceway.dto.dashboards.WidgetRequest;
import com.tracewayapp.traceway.dto.dashboards.WidgetResponse;
import com.tracewayapp.traceway.security.CurrentUser;
import com.tracewayapp.traceway.security.SignedIn;
import com.tracewayapp.traceway.services.dashboards.WidgetService;
import com.tracewayapp.traceway.web.argument.PathId;
import com.tracewayapp.traceway.web.limits.MaxBody;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** The widgets of one dashboard. What is wrong with a widget is said before anything about the dashboard. */
@RestController
@RequestMapping("/api/dashboards/{id}/widgets")
@SignedIn
class WidgetController {
    private final WidgetService widgetService;

    WidgetController(WidgetService widgetService) {
        this.widgetService = widgetService;
    }

    @PostMapping
    @MaxBody(DashboardController.MAX_DOCUMENT_BYTES)
    @ResponseStatus(HttpStatus.CREATED)
    WidgetResponse add(@CurrentUser int userId, @Valid @RequestBody WidgetRequest request, @PathId("dashboard id") int id) {
        return WidgetResponse.of(widgetService.add(userId, id, request));
    }

    @PutMapping("/reorder")
    ReorderedResponse reorder(@CurrentUser int userId, @PathId("dashboard id") int id,
            @Valid @RequestBody WidgetOrderRequest request) {
        widgetService.reorder(userId, id, request.widgetIds());
        return ReorderedResponse.DONE;
    }

    @PutMapping("/{wid}")
    @MaxBody(DashboardController.MAX_DOCUMENT_BYTES)
    WidgetResponse update(@CurrentUser int userId, @Valid @RequestBody WidgetRequest request, @PathId("dashboard id") int id,
            @PathVariable String wid) {
        return WidgetResponse.of(widgetService.update(userId, id, wid, request));
    }

    @DeleteMapping("/{wid}")
    DeletedResponse delete(@CurrentUser int userId, @PathId("dashboard id") int id, @PathVariable String wid) {
        widgetService.delete(userId, id, wid);
        return DeletedResponse.DONE;
    }
}
