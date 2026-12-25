package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.DeletedResponse;
import com.tracewayapp.traceway.dto.notifications.NotificationRuleListResponse;
import com.tracewayapp.traceway.dto.notifications.NotificationRuleRequest;
import com.tracewayapp.traceway.dto.notifications.NotificationRuleResponse;
import com.tracewayapp.traceway.dto.notifications.RuleSnoozeRequest;
import com.tracewayapp.traceway.dto.notifications.RuleToggleRequest;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.CurrentProject;
import com.tracewayapp.traceway.security.CurrentUser;
import com.tracewayapp.traceway.security.ProjectAccess;
import com.tracewayapp.traceway.services.notifications.NotificationRuleService;
import com.tracewayapp.traceway.web.argument.DeferredBody;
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

/** When a project alerts. */
@RestController
@RequestMapping("/api/notification-rules")
@ProjectAccess(write = true)
class NotificationRuleController {
    private final NotificationRuleService notificationRuleService;

    NotificationRuleController(NotificationRuleService notificationRuleService) {
        this.notificationRuleService = notificationRuleService;
    }

    @GetMapping
    @AgentAccess
    @ProjectAccess
    NotificationRuleListResponse list(@CurrentProject UUID projectId) {
        return NotificationRuleListResponse.of(notificationRuleService.list(projectId));
    }

    @PostMapping
    @AgentAccess(write = true)
    @ResponseStatus(HttpStatus.CREATED)
    NotificationRuleResponse create(@CurrentProject UUID projectId, @CurrentUser int userId,
            @Valid @RequestBody NotificationRuleRequest request) {
        return NotificationRuleResponse.of(notificationRuleService.create(projectId, userId, request));
    }

    @PutMapping("/{id}")
    @AgentAccess(write = true)
    NotificationRuleResponse update(@CurrentProject UUID projectId, @PathId("rule id") int id,
            @Valid @RequestBody NotificationRuleRequest request) {
        return NotificationRuleResponse.of(notificationRuleService.update(projectId, id, request));
    }

    @DeleteMapping("/{id}")
    @AgentAccess(write = true)
    DeletedResponse delete(@CurrentProject UUID projectId, @PathId("rule id") int id) {
        notificationRuleService.delete(projectId, id);
        return DeletedResponse.DONE;
    }

    /** Without a body it flips the rule. */
    @PostMapping("/{id}/toggle")
    @AgentAccess(write = true)
    NotificationRuleResponse toggle(@CurrentProject UUID projectId, @PathId("rule id") int id,
            DeferredBody<RuleToggleRequest> body) {
        return NotificationRuleResponse.of(notificationRuleService.toggle(projectId, id,
                () -> body.isEmpty() ? null : body.get().enabled()));
    }

    @PostMapping("/{id}/snooze")
    @AgentAccess(write = true)
    NotificationRuleResponse snooze(@CurrentProject UUID projectId, @PathId("rule id") int id,
            @RequestBody RuleSnoozeRequest request) {
        return NotificationRuleResponse.of(notificationRuleService.snooze(projectId, id, request.durationMinutes()));
    }
}
