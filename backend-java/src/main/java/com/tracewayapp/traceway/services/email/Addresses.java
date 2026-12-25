package com.tracewayapp.traceway.services.email;

/** {@code headerAddress} / {@code envelopeAddresses}. */
final class Addresses {
    private Addresses() {}

    /** {@code (*mail.Address).String()} for a parsable address, else the sanitized raw value. */
    static String header(String raw) {
        MailAddress a = MailAddress.parse(raw);
        return a != null ? a.toString() : EmailService.sanitize(raw);
    }

    static String envelope(String raw) {
        MailAddress a = MailAddress.parse(raw);
        return a != null ? a.address() : raw.trim();
    }
}
