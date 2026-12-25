package com.tracewayapp.traceway.dto.authserver;

import com.fasterxml.jackson.annotation.JsonProperty;

public record DeviceDecisionRequest(@JsonProperty("user_code") String userCode) {}
