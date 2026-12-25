package com.tracewayapp.traceway.dto.oncall;

import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.oncall.UserContactMethod;
import java.time.Instant;

/** A way to reach a user; an unverified one is never used. */
public record ContactMethodResponse(int id, int userId, String methodType, RawJson config, boolean enabled, boolean verified,
        Instant createdAt) {

    public static ContactMethodResponse of(UserContactMethod method) {
        return new ContactMethodResponse(method.id(), method.userId(), method.methodType(), method.config(), method.enabled(),
                method.verified(), method.createdAt());
    }
}
