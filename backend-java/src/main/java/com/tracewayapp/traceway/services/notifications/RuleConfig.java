package com.tracewayapp.traceway.services.notifications;

import com.tracewayapp.traceway.json.RawJson;
import java.io.IOException;
import tools.jackson.core.JacksonException;

/** The settings of a rule, which every type has its own of. */
final class RuleConfig {
    private RuleConfig() {}

    static <T> T read(RawJson raw, Class<T> type, String ruleType) throws IOException {
        try {
            return RawJson.decode(raw, type);
        } catch (JacksonException e) {
            throw new IOException("invalid " + ruleType + " config: " + e.getMessage(), e);
        }
    }
}
