package com.tracewayapp.traceway.services.oncall;

import com.tracewayapp.traceway.dto.oncall.PersonalRulesRequest;
import com.tracewayapp.traceway.dto.oncall.PersonalRulesResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.oncall.Urgency;
import com.tracewayapp.traceway.models.oncall.UserContactMethod;
import com.tracewayapp.traceway.models.oncall.UserNotificationRule;
import com.tracewayapp.traceway.repositories.transactional.ContactMethodRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** In which order a user is reached through the contact methods, for each {@link Urgency}. */
@Service
public class PersonalRuleService {
    private static final int MAX_STEPS = 10;
    private static final int MAX_DELAY_MINUTES = 120;

    private final ContactMethodRepository contactMethodRepository;

    PersonalRuleService(ContactMethodRepository contactMethodRepository) {
        this.contactMethodRepository = contactMethodRepository;
    }

    public PersonalRulesResponse get(int userId) {
        return new PersonalRulesResponse(steps(userId, Urgency.HIGH), steps(userId, Urgency.LOW));
    }

    private List<PersonalRulesResponse.Step> steps(int userId, String urgency) {
        return contactMethodRepository.findRules(userId, urgency).stream().map(PersonalRulesResponse.Step::of).toList();
    }

    @Transactional
    public PersonalRulesResponse replace(int userId, PersonalRulesRequest request) {
        if (request.high().size() > MAX_STEPS || request.low().size() > MAX_STEPS) {
            throw ApiException.invalid("A chain can have at most " + MAX_STEPS + " steps.");
        }
        Map<Integer, UserContactMethod> methods = contactMethodRepository.findByUser(userId).stream()
                .collect(Collectors.toMap(UserContactMethod::id, Function.identity()));
        List<UserNotificationRule> rules = new ArrayList<>(chain(userId, Urgency.HIGH, request.high(), methods));
        rules.addAll(chain(userId, Urgency.LOW, request.low(), methods));
        contactMethodRepository.replaceRules(userId, rules);
        return get(userId);
    }

    private static List<UserNotificationRule> chain(int userId, String urgency, List<PersonalRulesRequest.@Nullable Step> steps,
            Map<Integer, UserContactMethod> methods) {
        Instant now = Instant.now();
        List<UserNotificationRule> rules = new ArrayList<>();
        for (PersonalRulesRequest.Step wanted : steps) {
            PersonalRulesRequest.Step step = wanted == null ? new PersonalRulesRequest.Step(0, 0) : wanted;
            if (step.delayMinutes() < 0 || step.delayMinutes() > MAX_DELAY_MINUTES) {
                throw ApiException.invalid("Step delays must be between 0 and " + MAX_DELAY_MINUTES + " minutes.");
            }
            requireUsable(methods.get(step.contactMethodId()));
            rules.add(new UserNotificationRule(0, userId, urgency, rules.size(), step.delayMinutes(),
                    step.contactMethodId(), now));
        }
        return rules;
    }

    private static void requireUsable(@Nullable UserContactMethod method) {
        if (method == null) {
            throw ApiException.invalid("Every step must reference one of your own contact methods.");
        }
        if (!method.enabled()) {
            throw ApiException.invalid("A step references a disabled contact method. Enable it first.");
        }
        if (!method.verified()) {
            throw ApiException.invalid("Verify " + name(method) + " before using it in a rule.");
        }
    }

    private static String name(UserContactMethod method) {
        if (!method.isSms()) {
            return "this contact method";
        }
        return method.phoneNumber().isEmpty() ? "this phone number" : method.phoneNumber();
    }
}
