package com.tracewayapp.traceway.web.multipart;

import java.io.IOException;

/** A body that is not a readable multipart form. */
class MultipartException extends IOException {
    MultipartException(String message) {
        super(message);
    }

    /** More parts, headers or field bytes than a form may have. */
    static final class TooLarge extends MultipartException {
        TooLarge() {
            super("multipart: message too large");
        }
    }
}
