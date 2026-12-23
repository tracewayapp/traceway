package com.tracewayapp.traceway.sdkconfig.document;

import java.time.Instant;

public record ActiveCapture(String id, Conditions conditions, Instant expiresAt, CaptureActions actions) {}
