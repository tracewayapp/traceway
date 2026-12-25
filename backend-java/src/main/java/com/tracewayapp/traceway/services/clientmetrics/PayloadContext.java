package com.tracewayapp.traceway.services.clientmetrics;

import com.tracewayapp.traceway.util.FloatText;
import io.opentelemetry.proto.common.v1.KeyValue;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * What a payload says about itself as a whole.
 *
 * @param weight one over the sample rate of the client
 * @param clockOffset what to add to the device's times to put them on the server's clock
 */
record PayloadContext(Map<String, String> resource, double weight, Duration clockOffset, Client client) {
    private static final double MAX_WEIGHT = 1000;
    private static final Duration MAX_PAST = Duration.ofHours(72);
    private static final Duration MAX_FUTURE = Duration.ofMinutes(5);

    static PayloadContext of(Map<String, String> attributes, Client client, Instant now) {
        Map<String, String> resource = attributes;
        String service = attributes.getOrDefault("service.name", "");
        if (!service.isEmpty()) {
            // A copy: the caller's map may be a stored record's resource attributes.
            resource = new HashMap<>(attributes);
            resource.put("server_name", service);
        }
        double weight = 1;
        Double rate = FloatText.tryParse(attributes.getOrDefault("traceway.sample_rate", ""));
        if (rate != null && rate > 0 && rate < 1) {
            weight = Math.min(1 / rate, MAX_WEIGHT);
        }
        // A device clock can be hours off. The payload says when the device sent it, by its own clock, so the difference to
        // the receive time corrects every sample.
        Duration offset = Duration.ZERO;
        Double sentAt = FloatText.tryParse(attributes.getOrDefault("traceway.sent_at", ""));
        if (sentAt != null && sentAt > 0) {
            offset = Duration.between(Instant.ofEpochMilli(sentAt.longValue()), now);
        }
        return new PayloadContext(resource, weight, offset, client);
    }

    /** The sample's time on the server's clock, or null when it is too old or too far ahead to keep. */
    Instant sampleTime(long unixNanos, Instant now) {
        if (unixNanos == 0) {
            return now;
        }
        Instant at = Instant.ofEpochSecond(0, unixNanos).plus(clockOffset);
        return isRecent(at, now) ? at : null;
    }

    static boolean isRecent(Instant at, Instant now) {
        return Duration.between(at, now).compareTo(MAX_PAST) <= 0 && Duration.between(now, at).compareTo(MAX_FUTURE) <= 0;
    }

    static Map<String, String> attributes(List<KeyValue> sent) {
        Map<String, String> out = HashMap.newHashMap(sent.size());
        for (KeyValue attribute : sent) {
            switch (attribute.getValue().getValueCase()) {
                case STRING_VALUE -> out.put(attribute.getKey(), attribute.getValue().getStringValue());
                case BOOL_VALUE -> out.put(attribute.getKey(), Boolean.toString(attribute.getValue().getBoolValue()));
                case INT_VALUE -> out.put(attribute.getKey(), Long.toString(attribute.getValue().getIntValue()));
                case DOUBLE_VALUE -> out.put(attribute.getKey(), FloatText.f(attribute.getValue().getDoubleValue()));
                default -> { }
            }
        }
        return out;
    }
}
