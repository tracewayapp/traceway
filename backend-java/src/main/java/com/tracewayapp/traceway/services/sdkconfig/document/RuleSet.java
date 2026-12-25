package com.tracewayapp.traceway.services.sdkconfig.document;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** A project's enabled rules in order and its active captures. */
public record RuleSet(List<Rule> rules, List<ActiveCapture> captures) {
    private static final DateTimeFormatter RFC_3339_SECONDS = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss'Z'");

    /**
     * Lays every matching rule over the previous ones, then adds the captures aimed at the client. A client nothing matches
     * gets an empty overlay and runs on the SDK's defaults.
     *
     * @param instanceUid the client's 16-byte OpAMP instance uid
     */
    public Evaluation evaluate(Map<String, String> attributes, byte[] instanceUid, Instant now) {
        Settings settings = Settings.EMPTY;
        List<String> matchedRules = new ArrayList<>();
        for (Rule rule : rules) {
            if (rule.conditions().match(attributes, instanceUid, rule.id())) {
                settings = settings.overlaidWith(rule.settings());
                matchedRules.add(rule.id());
            }
        }
        List<Capture> matched = captures.stream()
                .filter(capture -> capture.expiresAt().isAfter(now)
                        && capture.conditions().match(attributes, instanceUid, capture.id()))
                .map(RuleSet::forClient)
                .toList();
        return new Evaluation(settings.withCaptures(matched), matchedRules, matched.stream().map(Capture::id).toList());
    }

    private static Capture forClient(ActiveCapture capture) {
        CaptureActions actions = capture.actions();
        return new Capture(capture.id(), RFC_3339_SECONDS.format(capture.expiresAt().atOffset(ZoneOffset.UTC)),
                actions.lookbackSeconds(), actions.signals(), actions.replay());
    }
}
