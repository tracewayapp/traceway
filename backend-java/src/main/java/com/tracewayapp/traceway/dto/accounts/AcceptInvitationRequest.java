package com.tracewayapp.traceway.dto.accounts;

import com.tracewayapp.traceway.validation.Characters;
import jakarta.validation.constraints.NotEmpty;

/** The account to make for the invited address. */
public record AcceptInvitationRequest(@NotEmpty String name, @Characters(min = 8) String password) {}
