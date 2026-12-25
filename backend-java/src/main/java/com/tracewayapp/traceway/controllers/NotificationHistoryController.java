package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.PageResponse;
import com.tracewayapp.traceway.dto.notifications.NotificationHistoryRequest;
import com.tracewayapp.traceway.dto.notifications.NotificationHistoryResponse;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.CurrentProject;
import com.tracewayapp.traceway.security.ProjectAccess;
import com.tracewayapp.traceway.services.notifications.NotificationHistoryService;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** What the alert rules of a project have sent. */
@RestController
class NotificationHistoryController {
    private final NotificationHistoryService notificationHistoryService;

    NotificationHistoryController(NotificationHistoryService notificationHistoryService) {
        this.notificationHistoryService = notificationHistoryService;
    }

    @PostMapping("/api/notification-history")
    @AgentAccess
    @ProjectAccess
    PageResponse<NotificationHistoryResponse> list(@CurrentProject UUID projectId,
            @Valid @RequestBody NotificationHistoryRequest request) {
        return notificationHistoryService.list(projectId, request);
    }
}
