package com.tracewayapp.traceway.dto.accounts;

import com.tracewayapp.traceway.models.accounts.User;
import java.time.Instant;

/** An account as its owner sees it. */
public record UserResponse(int id, String email, String name, Instant createdAt) {
    public static UserResponse of(User user) {
        return new UserResponse(user.id(), user.email(), user.name(), user.createdAt());
    }
}
