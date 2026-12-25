package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.DeletedResponse;
import com.tracewayapp.traceway.dto.SuccessResponse;
import com.tracewayapp.traceway.dto.notifications.NotificationChannelListResponse;
import com.tracewayapp.traceway.dto.notifications.NotificationChannelRequest;
import com.tracewayapp.traceway.dto.notifications.NotificationChannelResponse;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.CurrentProject;
import com.tracewayapp.traceway.security.CurrentUser;
import com.tracewayapp.traceway.security.ProjectAccess;
import com.tracewayapp.traceway.services.notifications.NotificationChannelService;
import com.tracewayapp.traceway.web.argument.PathId;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Where the alerts of a project go. */
@RestController
@RequestMapping("/api/notification-channels")
@ProjectAccess(write = true)
class NotificationChannelController {
    private final NotificationChannelService notificationChannelService;

    NotificationChannelController(NotificationChannelService notificationChannelService) {
        this.notificationChannelService = notificationChannelService;
    }

    @GetMapping
    @AgentAccess
    @ProjectAccess
    NotificationChannelListResponse list(@CurrentProject UUID projectId) {
        return NotificationChannelListResponse.of(notificationChannelService.list(projectId));
    }

    @PostMapping
    @AgentAccess(write = true)
    @ResponseStatus(HttpStatus.CREATED)
    NotificationChannelResponse create(@CurrentProject UUID projectId, @CurrentUser int userId,
            @Valid @RequestBody NotificationChannelRequest request) {
        return NotificationChannelResponse.of(notificationChannelService.create(projectId, userId, request));
    }

    @PutMapping("/{id}")
    @AgentAccess(write = true)
    NotificationChannelResponse update(@CurrentProject UUID projectId, @PathId("channel id") int id,
            @Valid @RequestBody NotificationChannelRequest request) {
        return NotificationChannelResponse.of(notificationChannelService.update(projectId, id, request));
    }

    @DeleteMapping("/{id}")
    @AgentAccess(write = true)
    DeletedResponse delete(@CurrentProject UUID projectId, @PathId("channel id") int id) {
        notificationChannelService.delete(projectId, id);
        return DeletedResponse.DONE;
    }

    @PostMapping("/{id}/test")
    @AgentAccess(write = true)
    SuccessResponse test(@CurrentProject UUID projectId, @PathId("channel id") int id) throws Exception {
        notificationChannelService.test(projectId, id);
        return SuccessResponse.DONE;
    }
}
