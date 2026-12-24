package com.tracewayapp.traceway.oncall;

import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.oncall.OncallModels.UserContactMethod;
import com.tracewayapp.traceway.oncall.OncallModels.UserNotificationRule;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.jdbi.v3.core.Handle;

/** {@code user_notification_rule.controller.go}: the user's chain of contact methods per page urgency. */
@Singleton
final class UserNotificationRuleController {
    private static final int MAX_STEPS = 10;
    private static final int MAX_DELAY_MINUTES = 120;

    private final ContactMethodRepository contactMethodRepository;

    @Inject
    UserNotificationRuleController(ContactMethodRepository contactMethodRepository) {
        this.contactMethodRepository = contactMethodRepository;
    }

    record Step(@OmitEmpty int id, int contactMethodId, int delayMinutes) {}

    record Chains(List<Step> high, List<Step> low) {}

    void get(Ctx c) {
        Map<Boolean, List<Step>> steps = contactMethodRepository.findRules(Db.tx(c), AuthContext.userId(c)).stream()
                .collect(Collectors.partitioningBy(r -> r.urgency().equals(OncallModels.HIGH),
                        Collectors.mapping(r -> new Step(r.id(), r.contactMethodId(), r.delayMinutes()), Collectors.toList())));
        c.json(200, new Chains(steps.get(true), steps.get(false)));
    }

    /** Replaces both chains; a step's position is its place in the list. */
    void put(Ctx c) {
        Chains request = Bodies.bind(c, Chains.class, "Invalid request body");
        if (request == null) {
            return;
        }
        List<Step> high = OncallModels.nz(request.high);
        List<Step> low = OncallModels.nz(request.low);
        if (high.size() > MAX_STEPS || low.size() > MAX_STEPS) {
            c.json(422, GoJson.error("A chain can have at most 10 steps."));
            return;
        }
        Handle tx = Db.tx(c);
        int userId = AuthContext.userId(c);
        Map<Integer, UserContactMethod> methods = contactMethodRepository.findByUser(tx, userId).stream()
                .collect(Collectors.toMap(UserContactMethod::id, Function.identity()));
        List<UserNotificationRule> rules = new ArrayList<>();
        try {
            addChain(rules, userId, OncallModels.HIGH, high, methods);
            addChain(rules, userId, OncallModels.LOW, low, methods);
        } catch (InvalidException e) {
            c.json(422, GoJson.error(e.getMessage()));
            return;
        }
        contactMethodRepository.replaceRules(tx, userId, rules);
        get(c);
    }

    private static void addChain(List<UserNotificationRule> rules, int userId, String urgency, List<Step> steps,
                                 Map<Integer, UserContactMethod> methods) throws InvalidException {
        Instant now = Instant.now();
        for (int i = 0; i < steps.size(); i++) {
            Step step = steps.get(i) == null ? new Step(0, 0, 0) : steps.get(i);
            if (step.delayMinutes < 0 || step.delayMinutes > MAX_DELAY_MINUTES) {
                throw new InvalidException("Step delays must be between 0 and 120 minutes.");
            }
            UserContactMethod method = methods.get(step.contactMethodId);
            if (method == null) {
                throw new InvalidException("Every step must reference one of your own contact methods.");
            }
            if (!method.enabled()) {
                throw new InvalidException("A step references a disabled contact method. Enable it first.");
            }
            if (!method.verified()) {
                throw new InvalidException("Verify " + label(method) + " before using it in a rule.");
            }
            rules.add(new UserNotificationRule(0, userId, urgency, i, step.delayMinutes, step.contactMethodId, now));
        }
    }

    private static String label(UserContactMethod method) {
        if (!method.methodType().equals("sms")) {
            return "this contact method";
        }
        String number = Escalator.phoneNumber(method.config());
        return number.isEmpty() ? "this phone number" : number;
    }
}
