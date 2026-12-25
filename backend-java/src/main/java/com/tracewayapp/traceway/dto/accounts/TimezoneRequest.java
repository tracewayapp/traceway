package com.tracewayapp.traceway.dto.accounts;

import jakarta.validation.constraints.NotEmpty;

public record TimezoneRequest(@NotEmpty String timezone) {}
