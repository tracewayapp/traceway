package com.tracewayapp.traceway.http.multipart;

import java.io.IOException;

/** A body that is not a readable multipart form. */
public class MultipartException extends IOException {
    MultipartException(String message) {
        super(message);
    }

    /** {@code multipart.ErrMessageTooLarge}: more parts, headers or field bytes than a form may have. */
    public static final class TooLarge extends MultipartException {
        TooLarge() {
            super("multipart: message too large");
        }
    }
}
