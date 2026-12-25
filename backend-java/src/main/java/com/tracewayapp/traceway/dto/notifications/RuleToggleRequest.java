package com.tracewayapp.traceway.dto.notifications;

import org.jspecify.annotations.Nullable;

/** Whether a rule should alert; null flips it. */
public record RuleToggleRequest(@Nullable Boolean enabled) {}
