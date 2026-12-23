package com.tracewayapp.traceway.sdkconfig;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.sdkconfig.document.ActiveCapture;
import com.tracewayapp.traceway.sdkconfig.document.CaptureActions;
import com.tracewayapp.traceway.sdkconfig.document.Conditions;
import com.tracewayapp.traceway.sdkconfig.document.InvalidDocumentException;
import com.tracewayapp.traceway.sdkconfig.document.Rule;
import com.tracewayapp.traceway.sdkconfig.document.RuleSet;
import com.tracewayapp.traceway.sdkconfig.document.Settings;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Turns stored rows into what a poll evaluates. Rows were checked when they were written; one that no longer parses is
 * skipped and reported instead of failing every poll of the project.
 */
final class SdkConfigCompiler {
    private static final String RULE_ID_PREFIX = "rule:";

    private SdkConfigCompiler() {}

    static String ruleKey(long ruleId) {
        return RULE_ID_PREFIX + ruleId;
    }

    static RuleSet compile(List<SdkConfigRule> rules, List<SdkCapture> captures, Instant now) {
        List<Rule> compiledRules = new ArrayList<>();
        for (SdkConfigRule rule : rules) {
            if (!rule.enabled()) {
                continue;
            }
            try {
                compiledRules.add(new Rule(ruleKey(rule.id()), Conditions.parse(rule.conditions()), Settings.parse(rule.settings())));
            } catch (InvalidDocumentException e) {
                Log.error("skipping SDK config rule " + rule.id(), e);
            }
        }
        List<ActiveCapture> active = new ArrayList<>();
        for (SdkCapture capture : captures) {
            if (!capture.isActive(now)) {
                continue;
            }
            try {
                active.add(new ActiveCapture(capture.id().toString(), Conditions.parse(capture.conditions()),
                        capture.expiresAt(), actions(capture.actions())));
            } catch (InvalidDocumentException | IOException e) {
                Log.error("skipping SDK capture " + capture.id(), e);
            }
        }
        return new RuleSet(compiledRules, active);
    }

    private static CaptureActions actions(RawJson stored) throws IOException {
        return stored == null || stored.text().isEmpty() ? CaptureActions.NONE : RawJson.decode(stored, CaptureActions.class);
    }
}
