package com.tracewayapp.traceway.net;

import java.io.EOFException;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.Locale;

/** A network failure whose message is the text Go's net, crypto/tls or net/http gives the same failure. */
public final class NetException extends IOException {
    public NetException(String message) {
        super(message);
    }

    public NetException(String message, Throwable cause) {
        super(message, cause);
    }

    /** {@code syscall.Errno.Error()} for the cause of a Java socket exception. */
    public static String errno(IOException e) {
        if (e instanceof SocketTimeoutException) {
            return "i/o timeout";
        }
        String text = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        int detail = text.indexOf(" (");
        if (detail > 0) {
            text = text.substring(0, detail);
        }
        text = text.toLowerCase(Locale.ROOT);
        return switch (text) {
            case "connection reset" -> "connection reset by peer";
            case "socket closed", "socket is closed" -> "use of closed network connection";
            default -> text;
        };
    }

    /** {@code err.Error()} of a failure raised anywhere in this package or by a Java stream over its sockets. */
    public static String text(IOException e) {
        return switch (e) {
            case NetException n -> n.getMessage();
            case EOFException eof -> "unexpected EOF";
            default -> errno(e);
        };
    }
}
