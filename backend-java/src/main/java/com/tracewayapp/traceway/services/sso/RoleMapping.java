package com.tracewayapp.traceway.services.sso;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.json.Json;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import tools.jackson.core.JacksonException;

/** {@code OIDC_ROLE_CLAIM} and {@code OIDC_ROLE_MAP}: the organization role a provider's claim stands for. */
record RoleMapping(String claimPath, Map<String, String> roles) {
    private static final List<String> STRONGEST_FIRST = List.of("admin", "user", "readonly");

    static RoleMapping parse(String claimPath, String roleMapJson) {
        Map<String, String> roles = new HashMap<>();
        if (!claimPath.isEmpty() && !roleMapJson.isEmpty()) {
            try {
                boolean allStrings = true;
                for (var e : Json.MAPPER.readTree(roleMapJson).properties()) {
                    allStrings &= e.getValue().isString();
                    roles.put(e.getKey(), e.getValue().stringValue(null));
                }
                if (!allStrings) {
                    Log.error("OIDC_ROLE_MAP has values that are not strings; they are ignored", null);
                }
            } catch (JacksonException e) {
                Log.error("OIDC_ROLE_MAP is not valid JSON, role mapping disabled", e);
            }
        }
        return new RoleMapping(claimPath, roles);
    }

    boolean enabled() {
        return !claimPath.isEmpty() && !roles.isEmpty();
    }

    /** The strongest role any of the claim's values maps to; {@code ""} for none. */
    String resolve(Map<String, Object> claims) {
        List<String> mapped = strings(claim(claims, claimPath)).stream().filter(roles::containsKey).map(roles::get).toList();
        return STRONGEST_FIRST.stream().filter(mapped::contains).findFirst().orElse("");
    }

    /** Follows a dotted path such as {@code realm_access.roles}; null when it leads nowhere. */
    static Object claim(Map<String, Object> claims, String path) {
        Object current = claims;
        for (String part : path.split("\\.", -1)) {
            if (!(current instanceof Map<?, ?> object)) {
                return null;
            }
            current = object.get(part);
        }
        return current;
    }

    static List<String> strings(Object claim) {
        return switch (claim) {
            case String s -> List.of(s);
            case List<?> list -> list.stream().flatMap(v -> v instanceof String s ? Stream.of(s) : Stream.empty()).toList();
            case null, default -> List.of();
        };
    }
}
