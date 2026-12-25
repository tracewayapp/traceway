package com.tracewayapp.traceway.dto.accounts;

import com.tracewayapp.traceway.validation.EmailAddress;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Pattern;

public record InviteRequest(@NotEmpty @EmailAddress String email, @Pattern(regexp = "admin|user|readonly") String role) {}
