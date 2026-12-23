package com.tracewayapp.traceway.mcp.tools;

import com.tracewayapp.traceway.json.OmitEmpty;

import java.util.Map;
import java.util.UUID;

/** A message captured during a request or a task run. */
record LinkedMessage(
        UUID id,
        String exceptionHash,
        String stackTrace,
        String recordedAt,
        @OmitEmpty Map<String, String> attributes) {}
