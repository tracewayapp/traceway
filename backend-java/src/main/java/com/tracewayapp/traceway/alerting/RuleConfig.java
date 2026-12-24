package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.json.RawJson;
import java.io.IOException;

/** The settings of a rule, which every type has its own of. */
final class RuleConfig {
    private RuleConfig() {}

    static <T> T read(RawJson raw, Class<T> type, String ruleType) throws IOException {
        try {
            return RawJson.decode(raw, type);
        } catch (IOException e) {
            throw new IOException("invalid " + ruleType + " config: " + e.getMessage(), e);
        }
    }
}
