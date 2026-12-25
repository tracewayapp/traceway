package com.tracewayapp.traceway.models.notifications;

import java.time.Instant;
import java.util.UUID;

public record FiredNotification(UUID projectId, int ruleId, String ruleType, String ruleName, String channelType,
                                String channelName, String severity, String subject, String body, String status,
                                String errorMsg, String endpoint, String url, Instant firedAt) {}
