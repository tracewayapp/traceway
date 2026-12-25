package com.tracewayapp.traceway.services.sdkconfig.document;

/** A problem with a settings or conditions document someone wrote; the message is what a 422 answers with. */
public final class InvalidDocumentException extends Exception {
    public InvalidDocumentException(String message) {
        super(message, null, false, false);
    }

    InvalidDocumentException within(String place) {
        return new InvalidDocumentException(place + ": " + getMessage());
    }
}
