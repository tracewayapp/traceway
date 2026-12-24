package com.tracewayapp.traceway.alerting;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** What the evaluator remembers in memory: when each rule fired, what each rule already reported, impact sets. */
@Singleton
public final class Cooldowns {
    private final Map<Integer, Instant> fired = new ConcurrentHashMap<>();
    private final Map<String, Instant> seen = new ConcurrentHashMap<>();
    /** The endpoints over a rule's threshold at its last evaluation, by {@code ruleId:projectId}. */
    final Map<String, Set<String>> impact = new ConcurrentHashMap<>();

    @Inject
    Cooldowns() {
}

    boolean canFire(int ruleId, long cooldownMinutes) {
        Instant last = fired.get(ruleId);
        return last == null || Duration.between(last, Instant.now()).compareTo(Minutes.of(cooldownMinutes)) > 0;
    }

    void recordFire(int ruleId) {
        fired.put(ruleId, Instant.now());
    }

    void seed(Map<Integer, Instant> entries) {
        entries.forEach((id, at) -> fired.merge(id, at, (a, b) -> b.isAfter(a) ? b : a));
    }

    /** @param what an exception hash, or a prefixed subject such as {@code ai_cost:<trace>} */
    static String key(int ruleId, String what) {
        return ruleId + ":" + what;
    }

    boolean isDuplicate(String key, Duration cooldown) {
        Instant last = seen.get(key);
        return last != null && Duration.between(last, Instant.now()).compareTo(cooldown) < 0;
    }

    void record(String key) {
        seen.put(key, Instant.now());
    }

    void purge(Duration maxAge) {
        Instant oldest = Instant.now().minus(maxAge);
        seen.values().removeIf(at -> at.isBefore(oldest));
    }

    /** {@code notifications.ClearRuleState}: an edited, toggled or deleted rule starts over. */
    public void clearRule(int ruleId) {
        String prefix = ruleId + ":";
        fired.remove(ruleId);
        seen.keySet().removeIf(k -> k.startsWith(prefix));
        impact.keySet().removeIf(k -> k.startsWith(prefix));
    }
}
