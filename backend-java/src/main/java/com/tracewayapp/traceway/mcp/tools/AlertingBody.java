package com.tracewayapp.traceway.mcp.tools;

import com.tracewayapp.traceway.json.GoJson;

import com.tracewayapp.traceway.util.GoQuote;
import com.tracewayapp.traceway.util.GoStrings;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;

/**
 * The document an alerting request carries, checked before it is sent so that a misspelled field is refused instead of
 * dropped by the server.
 *
 * @param resource how the CLI names what the document describes
 * @param check    what one field alone cannot tell; answers the problem or null
 */
record AlertingBody(String resource, List<String> required, List<String> optional, Function<Map<String, Object>, String> check) {
    static final AlertingBody CHANNEL = of("channels", "name channelType config", "enabled");
    static final AlertingBody RULE = of("alerts", "channelId name ruleType config", "cooldownMinutes severity");
    static final AlertingBody TEAM = of("teams", "name", "description memberUserIds projectIds");
    static final AlertingBody TEAM_MEMBERS = of("teams", "userIds", "");
    static final AlertingBody TEAM_PROJECTS = of("teams", "projectIds", "");
    static final AlertingBody SCHEDULE = of("schedules", "teamId name timezone definition", "description");
    static final AlertingBody OVERRIDE = of("schedules", "userId startAt endAt", "", body ->
            ordered(body, "startAt", "endAt") ? null : "startAt/endAt must be ordered RFC3339 timestamps");
    static final AlertingBody POLICY = of("escalation-policies", "name definition", "");
    static final AlertingBody CONTACT_METHOD = of("contact-methods", "methodType config", "enabled");
    static final AlertingBody CONTACT_METHOD_CHANGES = of("contact-methods", "", "methodType config enabled");
    static final AlertingBody VERIFICATION = of("contact-methods", "code", "");
    static final AlertingBody CHAINS = of("notification-chains", "high low", "", AlertingBody::chainsProblem);
    static final AlertingBody HISTORY = of("notification-history", "pagination", "search fromDate toDate",
            AlertingBody::paginationProblem);
    static final AlertingBody MONITOR =
            of("monitors", "name intervalSeconds timeoutSeconds failureThreshold checkType config", "enabled");
    static final AlertingBody MONITOR_UPDATE =
            of("monitors", "name intervalSeconds timeoutSeconds failureThreshold", "checkType config enabled");
    static final AlertingBody SLO = of("slos", "name sliKind sliConfig targetPercent windowDays",
            "description bucketMinutes enabled", AlertingBody::indicatorProblem);
    static final AlertingBody SLO_PREVIEW = of("slos", "sliKind sliConfig", "bucketMinutes", AlertingBody::indicatorProblem);
    static final AlertingBody SLO_SERIES = of("slos", "fromDate toDate", "intervalMinutes", body ->
            ordered(body, "fromDate", "toDate") ? null : "fromDate/toDate must be ordered RFC3339 timestamps");
    static final AlertingBody STATUS_PAGE = of("status-pages", "name slug checkIds", "isPublic description customDomain");
    static final AlertingBody STATUS_PAGE_UPDATE =
            of("status-pages", "name slug checkIds expectedUpdatedAt", "isPublic description customDomain");

    /** The settings each kind of indicator knows: the server ignores others, so a misspelled filter would measure everything. */
    private static final Map<String, List<String>> INDICATOR_FIELDS = Map.of(
            "endpoint", List.of("endpoint", "good", "latencyThresholdMs"),
            "span", List.of("serviceName", "name", "kind", "attributes", "good", "latencyThresholdMs"),
            "task", List.of("taskName"),
            "monitor", List.of("checkIds"),
            "metric", List.of("metricName", "aggregation", "operator", "threshold", "tags", "missingIsBad", "type", "query"),
            "session", List.of("appVersion", "includeMessages"));

    private static AlertingBody of(String resource, String required, String optional) {
        return of(resource, required, optional, body -> null);
    }

    private static AlertingBody of(String resource, String required, String optional, Function<Map<String, Object>, String> check) {
        return new AlertingBody(resource, GoStrings.fields(required), GoStrings.fields(optional), check);
    }

    /** What is wrong with the document, or null. */
    String problem(Map<String, Object> body) {
        if (body == null) {
            return "body must be a JSON object";
        }
        if (body.isEmpty() && required.isEmpty()) {
            return "at least one field is required";
        }
        Map<String, Object> sorted = new TreeMap<>(body);
        for (String name : sorted.keySet()) {
            if (!required.contains(name) && !optional.contains(name)) {
                return "unknown " + resource + " field " + GoQuote.quote(name);
            }
        }
        for (String name : required) {
            if (body.get(name) == null) {
                return name + " is required";
            }
        }
        for (Map.Entry<String, Object> field : sorted.entrySet()) {
            String problem = AlertingField.problem(field.getKey(), field.getValue());
            if (problem != null) {
                return problem;
            }
        }
        return check.apply(body);
    }

    private static boolean ordered(Map<String, Object> body, String from, String to) {
        try {
            return GoJson.parseTime((String) body.get(from)).isBefore(GoJson.parseTime((String) body.get(to)));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static String indicatorProblem(Map<String, Object> body) {
        String kind = (String) body.get("sliKind");
        List<String> allowed = INDICATOR_FIELDS.get(kind);
        if (allowed == null) {
            return "sliKind must be one of: endpoint, span, task, monitor, metric, session";
        }
        if (kind.equals("metric") && !body.containsKey("bucketMinutes")) {
            return "bucketMinutes is required for a metric SLO (1, 5, 15 or 60)";
        }
        return new TreeMap<>((Map<?, ?>) body.get("sliConfig")).keySet().stream()
                .filter(name -> !allowed.contains(name)).findFirst()
                .map(name -> "unknown " + kind + " sliConfig field " + GoQuote.quote((String) name)
                        + " (allowed: " + String.join(", ", allowed) + ")")
                .orElse(null);
    }

    private static String chainsProblem(Map<String, Object> body) {
        for (String urgency : List.of("high", "low")) {
            String problem = chainProblem(urgency, body.get(urgency));
            if (problem != null) {
                return problem;
            }
        }
        return null;
    }

    private static String chainProblem(String urgency, Object value) {
        if (!(value instanceof List<?> steps) || !steps.stream().allMatch(step -> step == null || step instanceof Map)) {
            return urgency + " must be an array of notification steps";
        }
        List<String> known = List.of("id", "contactMethodId", "delayMinutes");
        for (Object step : steps) {
            for (Object name : step == null ? List.of() : new TreeMap<>((Map<?, ?>) step).keySet()) {
                if (!known.contains(name)) {
                    return "unknown notification step field " + GoQuote.quote((String) name);
                }
            }
        }
        boolean numbers = steps.stream().allMatch(step -> step == null
                || ((Map<?, ?>) step).values().stream().allMatch(n -> n == null || AlertingField.isInteger(n)));
        if (!numbers || steps.size() > 10) {
            return urgency + " must be an array of at most 10 notification steps";
        }
        for (Object step : steps) {
            double method = number(step, "contactMethodId");
            double delay = number(step, "delayMinutes");
            if (method < 1 || delay < 0 || delay > 120) {
                return urgency + " steps require positive contactMethodId and delayMinutes between 0 and 120";
            }
        }
        return null;
    }

    private static String paginationProblem(Map<String, Object> body) {
        Object pagination = body.get("pagination");
        double page = number(pagination, "page");
        double size = number(pagination, "pageSize");
        return page < 1 || size < 1 || size > 100 ? "pagination requires page >= 1 and pageSize between 1 and 100" : null;
    }

    /** The whole number under a name, or 0. */
    private static double number(Object object, String name) {
        return object instanceof Map<?, ?> map && AlertingField.isInteger(map.get(name)) ? (double) map.get(name) : 0;
    }
}
