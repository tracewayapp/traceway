package com.tracewayapp.traceway.services.sdkconfig.document;

import com.tracewayapp.traceway.util.Quoting;
import com.tracewayapp.traceway.util.Strings;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** The rules of a key/op/value condition, which targets rules at clients and trigger steps at records. */
final class ConditionValidator {
    static final int MAX_KEY_BYTES = 128;
    private static final int MAX_TEXT_BYTES = 256;
    private static final int MAX_VALUES = 100;
    private static final int MAX_CONDITIONS = 20;
    private static final List<String> OPS = List.of("eq", "neq", "in", "not_in", "contains", "icontains", "starts_with",
            "glob", "exists", "not_exists", "gt", "gte", "lt", "lte", "version");
    private static final Set<String> OPS_WITHOUT_VALUE = Set.of("exists", "not_exists");
    private static final Set<String> OPS_WITH_VALUES = Set.of("in", "not_in");

    private ConditionValidator() {}

    static void validate(Conditions conditions) throws InvalidDocumentException {
        List<Condition> all = Objects.requireNonNullElse(conditions.all(), List.of());
        if (all.size() > MAX_CONDITIONS) {
            throw new InvalidDocumentException("a rule may have at most " + MAX_CONDITIONS + " conditions");
        }
        for (int i = 0; i < all.size(); i++) {
            Condition condition = all.get(i);
            String place = "conditions[" + i + "]";
            if (condition.key().isEmpty()) {
                throw new InvalidDocumentException(place + ".key is required");
            }
            try {
                validate(condition.key(), condition.op(), condition.value(), condition.values());
            } catch (InvalidDocumentException e) {
                throw e.within(place);
            }
            if (condition.isNumeric() && Condition.numberOf(condition.value()) == null) {
                throw new InvalidDocumentException(place + ": " + condition.op() + " needs a number");
            }
        }
        Rollout rollout = conditions.rollout();
        if (rollout != null && (rollout.percent() < 0 || rollout.percent() > 100)) {
            throw new InvalidDocumentException("rollout.percent must be between 0 and 100");
        }
        if (rollout != null && Strings.utf8Length(rollout.by()) > MAX_KEY_BYTES) {
            throw new InvalidDocumentException("rollout.by must be at most " + MAX_KEY_BYTES + " characters");
        }
    }

    static void validate(String key, String op, Object value, List<Object> list) throws InvalidDocumentException {
        List<Object> values = Objects.requireNonNullElse(list, List.of());
        if (Strings.utf8Length(key) > MAX_KEY_BYTES) {
            throw new InvalidDocumentException("key must be at most " + MAX_KEY_BYTES + " characters");
        }
        if (!OPS.contains(op)) {
            throw new InvalidDocumentException("op " + Quoting.quote(op) + " is not one of " + String.join(", ", OPS));
        }
        if (values.size() > MAX_VALUES) {
            throw new InvalidDocumentException("at most " + MAX_VALUES + " values");
        }
        if (values.stream().anyMatch(Objects::isNull)) {
            throw new InvalidDocumentException("values cannot contain null");
        }
        requireScalar(value);
        for (Object item : values) {
            requireScalar(item);
        }
        if (OPS_WITH_VALUES.contains(op)) {
            if (values.isEmpty()) {
                throw new InvalidDocumentException(op + " needs values");
            }
        } else if (value == null && !OPS_WITHOUT_VALUE.contains(op)) {
            throw new InvalidDocumentException(op + " needs a value");
        }
    }

    private static void requireScalar(Object value) throws InvalidDocumentException {
        if (value instanceof String text && Strings.utf8Length(text) > MAX_TEXT_BYTES) {
            throw new InvalidDocumentException("values must be at most " + MAX_TEXT_BYTES + " characters");
        }
        if (value != null && !(value instanceof String || value instanceof Double || value instanceof Boolean)) {
            throw new InvalidDocumentException("values must be strings, numbers or booleans");
        }
    }
}
