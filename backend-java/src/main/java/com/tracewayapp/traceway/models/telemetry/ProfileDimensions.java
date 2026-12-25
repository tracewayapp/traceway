package com.tracewayapp.traceway.models.telemetry;

import java.util.List;

/** The versions and servers a profile can be narrowed to. */
public record ProfileDimensions(List<String> appVersions, List<String> serverNames) {}
