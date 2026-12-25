package com.tracewayapp.traceway.services.sdkconfig.document;

import com.fasterxml.jackson.annotation.JsonValue;

/** What the SDK does with a signal: drop it, keep it on the device until a trigger or capture uploads it, or send it. */
public record Mode(@JsonValue String value) {
    public static final Mode OFF = new Mode("off");
    public static final Mode BUFFER = new Mode("buffer");
    public static final Mode STREAM = new Mode("stream");

    static boolean isValidOrUnset(Mode mode) {
        return mode == null || mode.equals(OFF) || mode.equals(BUFFER) || mode.equals(STREAM);
    }
}
