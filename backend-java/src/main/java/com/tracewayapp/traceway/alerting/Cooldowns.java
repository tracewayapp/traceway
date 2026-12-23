package com.tracewayapp.traceway.alerting;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** What the evaluator remembers in memory: when each rule fired, what each rule already reported, impact sets. */
public final class Cooldowns {
    private Cooldowns() {}

    private static final Map<Integer, Instant> FIRED = new ConcurrentHashMap<>();
    private static final Map<String, Instant> SEEN = new ConcurrentHashMap<>();
    /** The endpoints over a rule's threshold at its last evaluation, by {@code ruleId:projectId}. */
    static final Map<String, Set<String>> IMPACT = new ConcurrentHashMap<>();

    static boolean canFire(int ruleId, int cooldownMinutes) {
        Instant last = FIRED.get(ruleId);
        return last == null || Duration.between(last, Instant.now()).compareTo(Duration.ofMinutes(cooldownMinutes)) > 0;
    }

    static void recordFire(int ruleId) {
        FIRED.put(ruleId, Instant.now());
    }

    static void seed(Map<Integer, Instant> entries) {
        entries.forEach((id, at) -> FIRED.merge(id, at, (a, b) -> b.isAfter(a) ? b : a));
    }

    /** @param what an exception hash, or a prefixed subject such as {@code ai_cost:<trace>} */
    static String key(int ruleId, String what) {
        return ruleId + ":" + what;
    }

    static boolean isDuplicate(String key, Duration cooldown) {
        Instant last = SEEN.get(key);
        return last != null && Duration.between(last, Instant.now()).compareTo(cooldown) < 0;
    }

    static void record(String key) {
        SEEN.put(key, Instant.now());
    }

    static void purge(Duration maxAge) {
        Instant oldest = Instant.now().minus(maxAge);
        SEEN.values().removeIf(at -> at.isBefore(oldest));
    }

    /** {@code notifications.ClearRuleState}: an edited, toggled or deleted rule starts over. */
    public static void clearRule(int ruleId) {
        String prefix = ruleId + ":";
        FIRED.remove(ruleId);
        SEEN.keySet().removeIf(k -> k.startsWith(prefix));
        IMPACT.keySet().removeIf(k -> k.startsWith(prefix));
    }
}
