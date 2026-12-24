package com.tracewayapp.traceway.http;

import com.tracewayapp.traceway.http.GoConnection.Verbatim;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** What Go makes of the head of a request where Jetty is lenient, or only says that something is wrong with it. */
final class RequestHead {
    private static final Pattern HOST = Pattern.compile("[0-9A-Za-z!$%&()*+,\\-.:;=\\['\\]_~]*");
    /** Exactly one space on each side of the target; the version in capitals. */
    private static final Pattern REQUEST_LINE = Pattern.compile("[^ ]++ [^ ]++ HTTP/([0-9])\\.[0-9]");
    private static final Pattern LINE_END = Pattern.compile("\r?\n");
    /** A space is let through at first, and refused by name later. */
    private static final Pattern NAME = Pattern.compile("[0-9A-Za-z!#$%&'*+\\-.^_`|~ ]+");
    private static final Pattern VALUE = Pattern.compile("[^\\x00-\\x08\\x0a-\\x1f\\x7f]*");
    /** How much of a first header line that starts with a space is read. */
    private static final int MAX_INDENTED_LINE = 80;

    static final Verbatim BAD_REQUEST = Verbatim.refusal(400, "400 Bad Request");
    static final Verbatim MISSING_HOST = badRequest("missing required Host header");
    static final Verbatim MALFORMED_HOST = badRequest("malformed Host header");
    static final Verbatim TOO_LARGE = Verbatim.refusal(431, "431 Request Header Fields Too Large");
    static final Verbatim UNSUPPORTED_VERSION = Verbatim.refusal(505, "505 HTTP Version Not Supported: unsupported protocol version");
    private static final Verbatim INVALID_NAME = badRequest("invalid header name");

    private RequestHead() {}

    private static Verbatim badRequest(String reason) {
        return Verbatim.refusal(400, "400 Bad Request: " + reason);
    }

    static boolean isHost(String value) {
        return HOST.matcher(value).matches();
    }

    /** The answer to a request line that Go does not take, else null. */
    static Verbatim refusedLine(String line) {
        Matcher parts = REQUEST_LINE.matcher(line.endsWith("\r") ? line.substring(0, line.length() - 1) : line);
        if (!parts.matches()) {
            return BAD_REQUEST;
        }
        return parts.group(1).equals("1") || line.startsWith("PRI * ") ? null : UNSUPPORTED_VERSION;
    }

    /** The answer to a head that cannot be read. Go reads all of it before it looks at the host and the names. */
    static Verbatim refused(String head) {
        String[] lines = LINE_END.split(head, -1);
        if (lines.length > 1 && indented(lines[1])) {
            return lines[1].length() > MAX_INDENTED_LINE ? TOO_LARGE : BAD_REQUEST;
        }
        int hosts = 0;
        boolean badHost = false;
        boolean badName = false;
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.isEmpty()) {
                return hosts == 0 && !lines[0].endsWith("HTTP/1.0") ? MISSING_HOST : hosts == 1 && badHost ? MALFORMED_HOST
                        : badName ? INVALID_NAME : BAD_REQUEST;
            }
            if (indented(line)) {
                continue;
            }
            int colon = line.indexOf(':');
            if (colon < 0 || !NAME.matcher(line.substring(0, colon)).matches() || !VALUE.matcher(line.substring(colon + 1)).matches()) {
                return BAD_REQUEST;
            }
            badName |= line.lastIndexOf(' ', colon) >= 0;
            if (line.substring(0, colon).equalsIgnoreCase("Host")) {
                hosts++;
                badHost = !isHost(line.substring(colon + 1).strip());
            }
        }
        return BAD_REQUEST;
    }

    private static boolean indented(String line) {
        return line.startsWith(" ") || line.startsWith("\t");
    }
}
