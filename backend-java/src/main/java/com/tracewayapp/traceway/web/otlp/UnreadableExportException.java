package com.tracewayapp.traceway.web.otlp;

import java.io.IOException;

/** An export that cannot be read. The message is what the sender is told. */
final class UnreadableExportException extends IOException {
    UnreadableExportException(String message, Throwable cause) {
        super(message, cause);
    }
}
