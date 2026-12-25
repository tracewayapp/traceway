package com.tracewayapp.traceway.dto.notifications;

import com.tracewayapp.traceway.models.notifications.NotificationRuleWithChannel;
import java.util.List;

/** The alert rules of a project, the newest first. */
public record NotificationRuleListResponse(List<NotificationRuleResponse> rules) {
    public static NotificationRuleListResponse of(List<NotificationRuleWithChannel> rules) {
        return new NotificationRuleListResponse(rules.stream().map(NotificationRuleResponse::of).toList());
    }
}
