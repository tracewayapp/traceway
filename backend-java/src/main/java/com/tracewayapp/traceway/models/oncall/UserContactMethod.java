package com.tracewayapp.traceway.models.oncall;

import com.tracewayapp.traceway.json.RawJson;
import java.time.Instant;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;

/** A way to reach a user. {@code config} is what the adapter of its type needs and can hold secrets. */
public record UserContactMethod(int id, int userId, String methodType, RawJson config, boolean enabled, boolean verified,
        String verificationCodeHash, @Nullable Instant verificationExpiresAt, int verificationAttempts, Instant createdAt) {
    public static final String EMAIL = "email";
    public static final String SLACK = "slack";
    public static final String PUSHOVER = "pushover";
    public static final String TELEGRAM = "telegram";
    public static final String SMS = "sms";

    /** Only a phone number has to be verified. */
    public static UserContactMethod created(int userId, String methodType, RawJson config, boolean enabled) {
        return new UserContactMethod(0, userId, methodType, config, enabled, !methodType.equals(SMS), "", null, 0, Instant.now());
    }

    public UserContactMethod withId(int id) {
        return new UserContactMethod(id, userId, methodType, config, enabled, verified, verificationCodeHash,
                verificationExpiresAt, verificationAttempts, createdAt);
    }

    /** Another phone number voids the verification; the rest of the config says nothing about it. */
    public UserContactMethod edited(String methodType, RawJson config, boolean enabled) {
        boolean stillVerified = !methodType.equals(SMS) || verified && isSms() && phoneNumber().equals(phoneNumber(config));
        return new UserContactMethod(id, userId, methodType, config, enabled, stillVerified, verificationCodeHash,
                verificationExpiresAt, verificationAttempts, createdAt);
    }

    public boolean isSms() {
        return methodType.equals(SMS);
    }

    /** Whether it calls a phone number that the method did not call before the edit. */
    public boolean hasNewNumber(UserContactMethod before) {
        return isSms() && !(before.isSms() && before.phoneNumber().equals(phoneNumber()));
    }

    /** {@code ""} when the config has none. */
    public String phoneNumber() {
        return phoneNumber(config);
    }

    private static String phoneNumber(RawJson config) {
        record Sms(String phoneNumber) {}
        try {
            return RawJson.decode(config, Sms.class).phoneNumber;
        } catch (JacksonException e) {
            return "";
        }
    }

    /** The address an email method uses in place of the account's, or {@code ""}. */
    public String emailAddress() {
        record Email(String email) {}
        try {
            return RawJson.decode(config, Email.class).email;
        } catch (JacksonException e) {
            return "";
        }
    }
}
