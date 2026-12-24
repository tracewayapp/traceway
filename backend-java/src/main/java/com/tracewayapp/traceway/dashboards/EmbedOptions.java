package com.tracewayapp.traceway.dashboards;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeType;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.HttpException;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.middleware.Bodies;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** The body of a request for a share link. It is optional, and a field it does not know is an error. */
record EmbedOptions(Instant from, Instant to, Map<String, String> tagFilters, Instant expiresAt, Long expiresInDays) {
    /** Keeps the signed view small enough to travel in a bearer header and an iframe URL. */
    private static final int MAX_BYTES = 2048;
    /** A link cannot be revoked on its own, so its lifetime is bounded like a write token's. */
    private static final int MAX_DAYS = 90;
    private static final Duration DEFAULT_LIFETIME = Duration.ofMinutes(5);
    private static final Set<String> FIELDS = Set.of("from", "to", "tagfilters", "expiresat", "expiresindays");
    private static final EmbedOptions NONE = new EmbedOptions(null, null, null, null, null);
    private static final String INVALID = "Invalid embed options";

    /** Null after the request was answered. */
    static EmbedOptions read(Ctx c) {
        c.limitBody(MAX_BYTES);
        String problem = INVALID;
        try (JsonParser parser = GoJson.MAPPER.createParser(c.requestBody().bufferJson())) {
            JsonNode options = parser.readValueAsTree();
            if (options == null || options.isMissingNode()) {
                return NONE;
            }
            if (options.isObject()) {
                options.fieldNames().forEachRemaining(name -> {
                    if (!FIELDS.contains(name.toLowerCase(Locale.ROOT))) {
                        throw HttpException.badRequest(INVALID);
                    }
                });
            }
            EmbedOptions decoded = GoJson.MAPPER.treeToValue(options, EmbedOptions.class);
            problem = "Expected a single embed options object";
            if (parser.nextToken() != null) {
                throw HttpException.badRequest(problem);
            }
            c.body();
            if (options.getNodeType() == JsonNodeType.NULL) {
                throw HttpException.badRequest("Expected an embed options object");
            }
            return new EmbedOptions(present(decoded.from), present(decoded.to), decoded.tagFilters, decoded.expiresAt,
                    decoded.expiresInDays);
        } catch (JsonProcessingException e) {
            throw HttpException.badRequest(problem);
        } catch (IOException e) {
            Bodies.rejectBindError(c, e, problem);
            return null;
        }
    }

    /** Go's zero time stands for an absent one. */
    private static Instant present(Instant time) {
        return time == null || time.equals(Instant.parse("0001-01-01T00:00:00Z")) ? null : time;
    }

    /** When the link ends, in whole seconds. */
    Instant expiry() {
        Instant now = Instant.now();
        if (expiresAt != null && expiresInDays != null) {
            throw HttpException.invalid("Send expiresAt or expiresInDays, not both");
        }
        if (expiresAt != null) {
            Instant end = expiresAt.truncatedTo(ChronoUnit.SECONDS);
            if (!end.isAfter(now) || end.isAfter(now.plus(Duration.ofDays(MAX_DAYS)))) {
                throw HttpException.invalid("expiresAt must be a future RFC 3339 timestamp at most " + MAX_DAYS + " days away");
            }
            return end;
        }
        if (expiresInDays != null) {
            if (expiresInDays < 1 || expiresInDays > MAX_DAYS) {
                throw HttpException.invalid("expiresInDays must be between 1 and " + MAX_DAYS);
            }
            return now.plus(Duration.ofDays(expiresInDays)).truncatedTo(ChronoUnit.SECONDS);
        }
        return now.plus(DEFAULT_LIFETIME).truncatedTo(ChronoUnit.SECONDS);
    }

    /** A link that lives for days shows the last hours before it is opened, not before it was made. */
    boolean rolling() {
        return from == null && (expiresAt != null || expiresInDays != null);
    }

    EmbedView view(List<String> timeframes) {
        return EmbedView.checked(from, to, tagFilters, timeframes);
    }
}
