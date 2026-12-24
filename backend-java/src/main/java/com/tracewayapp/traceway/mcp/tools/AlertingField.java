package com.tracewayapp.traceway.mcp.tools;

import com.tracewayapp.traceway.json.GoJson;

import com.tracewayapp.traceway.util.GoStrings;
import java.util.List;
import java.util.Map;

/** The fields of alerting documents; one name means the same in all of them. */
final class AlertingField {
    private AlertingField() {}

    /** What is wrong with a field's value, or null. */
    static String problem(String name, Object value) {
        return switch (name) {
            case "code" -> value instanceof String code && !code.matches("[0-9]{6}")
                    ? "code must contain exactly six ASCII digits" : textProblem(name, value, true);
            case "description", "search", "severity", "fromDate", "toDate", "customDomain" -> textProblem(name, value, false);
            case "name", "checkType", "channelType", "ruleType", "methodType", "timezone", "startAt", "endAt", "sliKind", "slug" ->
                    textProblem(name, value, true);
            case "config", "definition", "sliConfig" -> unless(value instanceof Map, name + " must be a JSON object");
            case "channelId", "teamId", "userId" -> unless(within(value, 1, Long.MAX_VALUE), name + " must be a positive integer");
            case "cooldownMinutes" -> unless(within(value, 0, Long.MAX_VALUE), name + " must be a non-negative integer");
            case "intervalSeconds" -> rangeProblem(name, value, 30, 86400);
            case "timeoutSeconds" -> rangeProblem(name, value, 1, 120);
            case "failureThreshold" -> rangeProblem(name, value, 1, 10);
            case "targetPercent" -> unless(value instanceof Double percent && percent > 0 && percent < 100,
                    "targetPercent must be a number above 0 and below 100");
            case "windowDays" -> unless(oneOf(value, 7, 30, 90), "windowDays must be 7, 30 or 90");
            case "bucketMinutes" -> unless(oneOf(value, 1, 5, 15, 60), "bucketMinutes must be 1, 5, 15 or 60");
            case "intervalMinutes" -> unless(within(value, 1, Long.MAX_VALUE), "intervalMinutes must be a positive integer");
            case "enabled", "isPublic" -> unless(value instanceof Boolean, name + " must be a boolean");
            case "expectedUpdatedAt" -> unless(isTime(value),
                    "expectedUpdatedAt must be an RFC3339 timestamp from the status page list");
            case "checkIds" -> checkIdsProblem(name, value);
            case "userIds", "memberUserIds" -> !isIntegers(value) ? name + " must be an array of positive integers"
                    : unless(allPositive(value), name + " must contain positive integers");
            case "projectIds" -> projectIdsProblem(value);
            default -> null;
        };
    }

    private static String unless(boolean fine, String problem) {
        return fine ? null : problem;
    }

    private static String textProblem(String name, Object value, boolean needed) {
        if (!(value instanceof String text)) {
            return name + " must be a string";
        }
        return unless(!needed || !GoStrings.trimSpace(text).isEmpty(), name + " must not be empty");
    }

    private static String rangeProblem(String name, Object value, long min, long max) {
        return unless(within(value, min, max), name + " must be an integer between " + min + " and " + max);
    }

    /** The server stores at most 50 monitors on a page. */
    private static String checkIdsProblem(String name, Object value) {
        if (!isIntegers(value) || ((List<?>) value).isEmpty() || ((List<?>) value).size() > 50) {
            return name + " must be an array of 1 to 50 monitor IDs";
        }
        return unless(allPositive(value), name + " must contain positive monitor IDs");
    }

    private static String projectIdsProblem(Object value) {
        if (!(value instanceof List<?> ids) || !ids.stream().allMatch(id -> id == null || id instanceof String)) {
            return "projectIds must be an array of project IDs";
        }
        return unless(ids.stream().allMatch(id -> id != null && !GoStrings.trimSpace((String) id).isEmpty()),
                "projectIds must not contain empty IDs");
    }

    /** Whether Go reads the number into an {@code int}. */
    static boolean isInteger(Object value) {
        return value instanceof Double number && number % 1 == 0 && Math.abs(number) < 0x1p63;
    }

    private static boolean within(Object value, long min, long max) {
        return isInteger(value) && (double) value >= min && (double) value <= max;
    }

    private static boolean oneOf(Object value, long... allowed) {
        for (long candidate : allowed) {
            if (within(value, candidate, candidate)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isIntegers(Object value) {
        return value instanceof List<?> list && list.stream().allMatch(item -> item == null || isInteger(item));
    }

    private static boolean allPositive(Object integers) {
        return ((List<?>) integers).stream().allMatch(item -> within(item, 1, Long.MAX_VALUE));
    }

    private static boolean isTime(Object value) {
        try {
            return value instanceof String text && GoJson.parseTime(text) != null;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
