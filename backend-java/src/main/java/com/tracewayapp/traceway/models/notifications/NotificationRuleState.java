package com.tracewayapp.traceway.models.notifications;

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.time.Instant;

public record NotificationRuleState(int id, int ruleId, boolean firing, Instant since, Instant updatedAt,
                                    @JsonIgnore String detail) {}
