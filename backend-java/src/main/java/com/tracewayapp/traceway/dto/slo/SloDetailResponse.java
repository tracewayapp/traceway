package com.tracewayapp.traceway.dto.slo;

import com.tracewayapp.traceway.dto.notifications.NotificationRuleResponse;
import java.util.List;

/** An objective and the alert rules that watch it. */
public record SloDetailResponse(List<NotificationRuleResponse> rules, SloResponse slo) {}
