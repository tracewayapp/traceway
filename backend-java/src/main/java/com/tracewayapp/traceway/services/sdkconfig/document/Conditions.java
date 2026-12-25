package com.tracewayapp.traceway.services.sdkconfig.document;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.json.RawJson;
import java.util.List;
import java.util.Map;

/** Who a rule is for: clients for which every condition holds and that fall inside the rollout. Empty conditions match all. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Conditions(@OmitEmpty List<Condition> all, Rollout rollout) {
    public static final Conditions NONE = new Conditions(null, null);

    /** Reads and checks the conditions part of a rule, with numeric comparisons holding numbers. */
    public static Conditions parse(RawJson raw) throws InvalidDocumentException {
        if (raw == null || raw.text().isBlank()) {
            return NONE;
        }
        Conditions conditions;
        try {
            conditions = DocumentDecoder.decode(raw.text(), Conditions.class);
        } catch (InvalidDocumentException e) {
            throw new InvalidDocumentException("conditions are not a valid document: " + e.getMessage());
        }
        ConditionValidator.validate(conditions);
        List<Condition> all = conditions.all;
        return new Conditions(all == null ? null : all.stream().map(Condition::canonical).toList(), conditions.rollout);
    }

    /** @param salt hashed with the client by the rollout, normally the rule id, so that rules sample independent cohorts */
    public boolean match(Map<String, String> attributes, byte[] instanceUid, String salt) {
        return (all == null || all.stream().allMatch(condition -> condition.matches(attributes)))
                && (rollout == null || rollout.includes(attributes, instanceUid, salt));
    }

    public RawJson toJson() {
        return new RawJson(Json.encodeString(this));
    }
}
