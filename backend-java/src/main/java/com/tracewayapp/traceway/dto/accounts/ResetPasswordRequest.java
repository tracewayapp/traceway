package com.tracewayapp.traceway.dto.accounts;

import com.tracewayapp.traceway.validation.Characters;

public record ResetPasswordRequest(@Characters(min = 8) String password) {}
