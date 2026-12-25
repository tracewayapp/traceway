package com.tracewayapp.traceway.json;

import java.util.Optional;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.ObjectReader;

/**
 * Reads the JSON body of an upload: its first value, whatever follows it. What is wrong with a body is worded as the SDKs have
 * always been told, which names the field and the type of the Go server.
 */
public final class BodyJson {
    private BodyJson() {}

    /** The body cannot be read; the message is for the client. */
    public static final class UnreadableBodyException extends Exception {
        public UnreadableBodyException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private static final ObjectReader BASE = Json.MAPPER.reader()
            .without(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    public static <T> T decode(byte[] body, Class<T> type) throws UnreadableBodyException {
        return decode(body, Json.MAPPER.constructType(type));
    }

    public static <T> T decode(byte[] body, JavaType type) throws UnreadableBodyException {
        int i = 0;
        while (i < body.length && (body[i] == ' ' || body[i] == '\t' || body[i] == '\n' || body[i] == '\r')) {
            i++;
        }
        if (i == body.length) {
            throw new UnreadableBodyException("EOF", null);
        }
        ObjectReader reader = BASE.forType(type);
        try (JsonParser parser = reader.createParser(body)) {
            T value;
            try {
                value = reader.readValue(parser);
            } catch (JacksonException e) {
                Optional<String> syntaxError = JsonSyntax.streamError(body);
                if (syntaxError.isPresent()) {
                    throw new UnreadableBodyException(syntaxError.get(), e);
                }
                byte[] readable = JsonSyntax.replaceUnreadable(body);
                if (readable != body) {
                    return decode(readable, type);
                }
                throw new UnreadableBodyException(TypeErrors.describe(e, parser, body, type), e);
            }
            // A null body counts as an empty object.
            return value != null || !type.isRecordType() ? value : reader.readValue("{}");
        } catch (JacksonException e) {
            throw new UnreadableBodyException(e.getMessage(), e);
        }
    }
}
