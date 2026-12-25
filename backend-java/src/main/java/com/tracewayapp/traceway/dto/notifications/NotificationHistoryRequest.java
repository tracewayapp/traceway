package com.tracewayapp.traceway.dto.notifications;

import com.tracewayapp.traceway.dto.PageRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;

/** Which notifications of a project to list. The dates are RFC 3339, {@code ""} for no bound. */
public record NotificationHistoryRequest(@NotNull @Valid PageRequest pagination, String search, String fromDate, String toDate) {}
