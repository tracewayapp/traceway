package com.tracewayapp.traceway.http.multipart;

import com.tracewayapp.traceway.util.GoStrings;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * A {@code Content-Type} or {@code Content-Disposition} value, read as leniently as Go's {@code mime} package does.
 *
 * @param parameters in the order they came, their names in lowercase
 */
record MediaType(String type, List<Parameter> parameters) {
    record Parameter(String name, String value) {}

    private static final String TOKEN_SYMBOLS = "!#$%&'*+-.^_`{|}~";
    private static final String SPECIALS = "()<>@,;:\\\"/[]?=";

    static MediaType parse(String value) throws MultipartException {
        int semicolon = value.indexOf(';');
        String type = GoStrings.trimSpace(GoStrings.toLower(semicolon < 0 ? value : value.substring(0, semicolon)));
        int slash = type.indexOf('/');
        if (!isToken(slash < 0 ? type : type.substring(0, slash)) || (slash >= 0 && !isToken(type.substring(slash + 1)))) {
            throw new MultipartException("mime: invalid media type");
        }
        return new MediaType(type, semicolon < 0 ? List.of() : new Parameters(value.substring(semicolon)).read());
    }

    /**
     * The value of a parameter, "" without one. A repeated parameter has to repeat its value. The numbered pieces of
     * RFC 2231 ({@code name*0=...}) are other parameters here, as for Go's HTTP server.
     *
     * @param extended {@code name*=charset'language'value} (RFC 5987) counts too, and wins
     */
    String parameter(String name, boolean extended) throws MultipartException {
        String plain = only(name);
        String encoded = extended ? only(name + "*") : null;
        String decoded = encoded == null ? null : decode(encoded);
        if (decoded != null) {
            return decoded;
        }
        return plain == null ? "" : plain;
    }

    private String only(String name) throws MultipartException {
        List<String> values = parameters.stream().filter(p -> p.name.equals(name)).map(Parameter::value).distinct().toList();
        if (values.size() > 1) {
            throw new MultipartException("mime: duplicate parameter name");
        }
        return values.isEmpty() ? null : values.getFirst();
    }

    /** Null for a character set other than UTF-8 and ASCII, or a broken escape. */
    private static String decode(String value) {
        String[] parts = value.split("'", 3);
        if (parts.length < 3 || !(parts[0].equalsIgnoreCase("utf-8") || parts[0].equalsIgnoreCase("us-ascii"))) {
            return null;
        }
        byte[] text = parts[2].getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream decoded = new ByteArrayOutputStream(text.length);
        for (int i = 0; i < text.length; i++) {
            if (text[i] != '%') {
                decoded.write(text[i]);
                continue;
            }
            int escaped = Hex.pair(text, i + 1);
            if (escaped < 0) {
                return null;
            }
            decoded.write(escaped);
            i += 2;
        }
        return decoded.toString(StandardCharsets.UTF_8);
    }

    static boolean isToken(String text) {
        return !text.isEmpty() && text.chars().allMatch(MediaType::isTokenCharacter);
    }

    static boolean isTokenCharacter(int c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || TOKEN_SYMBOLS.indexOf(c) >= 0;
    }

    /** Reads {@code ; name=value} pairs. */
    private static final class Parameters {
        private final String text;
        private int at;

        Parameters(String text) {
            this.text = text;
        }

        List<Parameter> read() throws MultipartException {
            List<Parameter> parameters = new ArrayList<>();
            while (true) {
                skipSpace();
                if (at == text.length()) {
                    return parameters;
                }
                expect(';');
                skipSpace();
                if (at == text.length()) {
                    return parameters;
                }
                String name = GoStrings.toLower(token());
                skipSpace();
                expect('=');
                skipSpace();
                parameters.add(new Parameter(name, at < text.length() && text.charAt(at) == '"' ? quoted() : token()));
            }
        }

        private void skipSpace() {
            while (at < text.length() && GoStrings.isSpace(text.charAt(at))) {
                at++;
            }
        }

        private void expect(char wanted) throws MultipartException {
            if (at == text.length() || text.charAt(at) != wanted) {
                throw invalid();
            }
            at++;
        }

        private String token() throws MultipartException {
            int from = at;
            while (at < text.length() && isTokenCharacter(text.charAt(at))) {
                at++;
            }
            if (at == from) {
                throw invalid();
            }
            return text.substring(from, at);
        }

        /** A backslash only escapes what would otherwise need quoting: Windows paths are sent with single ones. */
        private String quoted() throws MultipartException {
            StringBuilder value = new StringBuilder();
            for (at++; at < text.length(); at++) {
                char c = text.charAt(at);
                if (c == '"') {
                    at++;
                    return value.toString();
                }
                if (c == '\\' && at + 1 < text.length() && SPECIALS.indexOf(text.charAt(at + 1)) >= 0) {
                    c = text.charAt(++at);
                } else if (c == '\r' || c == '\n') {
                    break;
                }
                value.append(c);
            }
            throw invalid();
        }

        private static MultipartException invalid() {
            return new MultipartException("mime: invalid media parameter");
        }
    }
}
