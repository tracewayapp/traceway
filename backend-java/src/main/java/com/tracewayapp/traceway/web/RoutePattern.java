package com.tracewayapp.traceway.web;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.springframework.web.servlet.HandlerMapping;

/**
 * The pattern of the route a request matched, as {@code /api/slos/:id}. It is what the audit log
 * and the server's own monitoring have always called a route, so their history goes on under the same names.
 */
public final class RoutePattern {
    private static final Pattern VARIABLE = Pattern.compile("\\{\\*?(\\w+)}");
    private static final Map<String, String> NAMES = new ConcurrentHashMap<>();

    private RoutePattern() {}

    public static String of(HttpServletRequest request) {
        Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        return pattern == null ? "" : NAMES.computeIfAbsent(pattern.toString(), RoutePattern::named);
    }

    /** {@code /api/slos/:id} for {@code /api/slos/{id}}. */
    public static String named(String pattern) {
        return VARIABLE.matcher(pattern).replaceAll(":$1");
    }

    /** A variable of the path, {@code ""} when the route has none of that name. */
    @SuppressWarnings("unchecked")
    public static String variable(HttpServletRequest request, String name) {
        Object variables = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
        return variables == null ? "" : ((Map<String, String>) variables).getOrDefault(name, "");
    }
}
