package com.tracewayapp.traceway.dto.accounts;

import com.tracewayapp.traceway.validation.EmailAddress;
import jakarta.validation.constraints.NotEmpty;

public record ForgotPasswordRequest(@NotEmpty @EmailAddress String email) {}
