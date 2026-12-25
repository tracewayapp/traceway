package com.tracewayapp.traceway.dto.oncall;

import com.tracewayapp.traceway.models.oncall.UserNotificationRule;
import java.util.List;

/** How a user is reached for urgent pages and for the others, step by step. */
public record PersonalRulesResponse(List<Step> high, List<Step> low) {
    public record Step(int id, int contactMethodId, int delayMinutes) {
        public static Step of(UserNotificationRule rule) {
            return new Step(rule.id(), rule.contactMethodId(), rule.delayMinutes());
        }
    }
}
