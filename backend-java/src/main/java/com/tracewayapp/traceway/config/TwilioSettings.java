package com.tracewayapp.traceway.config;

/** The account text messages are sent with, from a number or a messaging service. */
public record TwilioSettings(String accountSid, String authToken, String fromNumber, String messagingServiceSid) {
    static TwilioSettings of(Variables env) {
        return new TwilioSettings(env.text("TWILIO_ACCOUNT_SID"), env.text("TWILIO_AUTH_TOKEN"), env.text("TWILIO_FROM_NUMBER"),
                env.text("TWILIO_MESSAGING_SERVICE_SID"));
    }

    /** Without it nobody can be reached by text message, and it is not offered. */
    public boolean isSet() {
        return !accountSid.isEmpty() && !authToken.isEmpty() && (!fromNumber.isEmpty() || !messagingServiceSid.isEmpty());
    }
}
