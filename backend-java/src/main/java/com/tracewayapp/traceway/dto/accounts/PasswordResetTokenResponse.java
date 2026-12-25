package com.tracewayapp.traceway.dto.accounts;

import com.tracewayapp.traceway.json.OmitEmpty;

/** Whether a password reset link still works, and for which address. */
public record PasswordResetTokenResponse(boolean valid, @OmitEmpty String email) {
    public static final PasswordResetTokenResponse INVALID = new PasswordResetTokenResponse(false, "");
}
