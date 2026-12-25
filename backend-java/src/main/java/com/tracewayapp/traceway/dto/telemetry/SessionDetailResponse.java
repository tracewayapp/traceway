package com.tracewayapp.traceway.dto.telemetry;

import java.util.List;

/** A session and what went wrong in it. */
public record SessionDetailResponse(SessionResponse session, List<SessionExceptionResponse> exceptions) {}
