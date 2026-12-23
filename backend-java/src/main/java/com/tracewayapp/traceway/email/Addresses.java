package com.tracewayapp.traceway.email;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** {@code headerAddress} / {@code envelopeAddresses}: a reduced {@code net/mail.ParseAddress}. */
final class Addresses {
    private Addresses() {}

    private static final Pattern NAMED = Pattern.compile("^\\s*\"?([^\"<]*?)\"?\\s*<([^<>\\s]+@[^<>\\s]+)>\\s*$");
    private static final Pattern BARE = Pattern.compile("^\\s*<?([^<>\\s]+@[^<>\\s]+?)>?\\s*$");

    /** {@code (*mail.Address).String()} for a parsable address, else the sanitized raw value. */
    static String header(String raw) {
        Matcher m = NAMED.matcher(raw);
        if (m.matches()) {
            String name = m.group(1).trim();
            if (name.isEmpty()) {
                return "<" + m.group(2) + ">";
            }
            return (name.chars().allMatch(ch -> ch >= ' ' && ch <= '~') ? "\"" + name.replace("\"", "\\\"") + "\"" : Mime.qEncode(name))
                    + " <" + m.group(2) + ">";
        }
        m = BARE.matcher(raw);
        if (m.matches()) {
            return "<" + m.group(1) + ">";
        }
        return EmailService.sanitize(raw);
    }

    static String envelope(String raw) {
        Matcher m = NAMED.matcher(raw);
        if (m.matches()) {
            return m.group(2);
        }
        m = BARE.matcher(raw);
        if (m.matches()) {
            return m.group(1);
        }
        return raw.trim();
    }
}
