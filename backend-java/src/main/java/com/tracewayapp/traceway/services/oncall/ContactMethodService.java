package com.tracewayapp.traceway.services.oncall;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.dto.oncall.ContactMethodListResponse;
import com.tracewayapp.traceway.dto.oncall.ContactMethodRequest;
import com.tracewayapp.traceway.dto.oncall.ContactMethodResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.accounts.User;
import com.tracewayapp.traceway.models.oncall.UserContactMethod;
import com.tracewayapp.traceway.repositories.transactional.ContactMethodRepository;
import com.tracewayapp.traceway.repositories.transactional.UserRepository;
import com.tracewayapp.traceway.services.email.MailAddress;
import com.tracewayapp.traceway.services.notifications.Adapters;
import com.tracewayapp.traceway.services.notifications.Egress;
import com.tracewayapp.traceway.services.notifications.Messages;
import com.tracewayapp.traceway.util.Strings;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;

/** How a user wants to be reached. The account's own email address needs no contact method. */
@Service
public class ContactMethodService {
    private static final Set<String> TYPES = Set.of(UserContactMethod.EMAIL, UserContactMethod.SLACK, UserContactMethod.PUSHOVER,
            UserContactMethod.TELEGRAM, UserContactMethod.SMS);
    private static final int MAX_EMAIL_LENGTH = 254;
    private static final String SMS_UNAVAILABLE =
            "SMS is not available on this Traceway instance because no Twilio credentials are configured.";

    private final Config config;
    private final ContactMethodRepository contactMethodRepository;
    private final UserRepository userRepository;
    private final PhoneVerification phoneVerification;
    private final Adapters adapters;
    private final Egress egress;

    ContactMethodService(Config config, ContactMethodRepository contactMethodRepository, UserRepository userRepository,
            PhoneVerification phoneVerification, Adapters adapters, Egress egress) {
        this.config = config;
        this.contactMethodRepository = contactMethodRepository;
        this.userRepository = userRepository;
        this.phoneVerification = phoneVerification;
        this.adapters = adapters;
        this.egress = egress;
    }

    public ContactMethodListResponse list(int userId) {
        List<UserContactMethod> methods = contactMethodRepository.findByUser(userId);
        return new ContactMethodListResponse(methods.stream().map(ContactMethodResponse::of).toList(), config.twilio().isSet());
    }

    /** A phone number is sent a code and not used before it is confirmed. */
    @Transactional
    public UserContactMethod create(int userId, ContactMethodRequest request) {
        boolean sms = request.methodType().equals(UserContactMethod.SMS);
        if (sms) {
            requireSms();
        }
        requireUsable(request.methodType(), request.config());
        if (contactMethodRepository.findByUser(userId).stream().anyMatch(known -> known.methodType().equals(request.methodType())
                && RawJson.sameValue(known.config(), request.config()))) {
            throw ApiException.invalid("You already have this contact method.");
        }
        UserContactMethod method = UserContactMethod.created(userId, request.methodType(),
                request.config() == null ? new RawJson("") : request.config(), request.enabled() == null || request.enabled());
        method = method.withId(contactMethodRepository.create(method));
        if (sms) {
            phoneVerification.begin(method);
        }
        return method;
    }

    /**
     * Another phone number has to be confirmed again.
     *
     * @param body read once the method is found
     */
    @Transactional
    public UserContactMethod update(int userId, int id, Supplier<ContactMethodRequest> body) {
        UserContactMethod before = get(userId, id);
        ContactMethodRequest request = body.get();
        UserContactMethod edited = before.edited(request.methodType().isEmpty() ? before.methodType() : request.methodType(),
                request.config() == null ? before.config() : request.config(),
                request.enabled() == null ? before.enabled() : request.enabled());
        if (request.config() != null || !edited.methodType().equals(before.methodType())) {
            requireUsable(edited.methodType(), edited.config());
        }
        boolean newNumber = edited.hasNewNumber(before);
        if (newNumber) {
            requireSms();
        }
        contactMethodRepository.update(edited);
        if (newNumber) {
            phoneVerification.begin(edited);
        }
        return edited;
    }

    @Transactional
    public void resendCode(int userId, int id) {
        UserContactMethod method = get(userId, id);
        if (!method.isSms()) {
            throw ApiException.invalid("Only phone numbers need verification.");
        }
        if (method.verified()) {
            throw ApiException.invalid("This phone number is already verified.");
        }
        requireSms();
        phoneVerification.begin(method);
    }

    /**
     * Not in a transaction, because a wrong code has to use up an attempt although it is refused.
     *
     * @param code read once the method is found
     */
    public void verify(int userId, int id, Supplier<String> code) {
        UserContactMethod method = get(userId, id);
        String entered = code.get();
        if (!method.verified()) {
            phoneVerification.confirm(method, entered);
        }
    }

    @Transactional
    public void delete(int userId, int id) {
        get(userId, id);
        contactMethodRepository.delete(id);
    }

    /** Sends a test message now, outside a transaction because it waits for somebody else's server. */
    public void test(int userId, int id) {
        UserContactMethod method = get(userId, id);
        if (method.isSms()) {
            requireSms();
            if (!method.verified()) {
                throw ApiException.invalid("Verify this phone number before testing it.");
            }
        }
        User user = userRepository.findById(userId).orElseThrow(ContactMethodService::notFound);
        Destination destination = Destination.of(user, method).orElseThrow(ContactMethodService::notFound);
        String problem = adapters.test(destination.type(), destination.config(), Messages.testContactMethod());
        if (problem != null) {
            throw ApiException.invalid(problem);
        }
    }

    private UserContactMethod get(int userId, int id) {
        return contactMethodRepository.findById(id).filter(method -> method.userId() == userId)
                .orElseThrow(ContactMethodService::notFound);
    }

    private static ApiException notFound() {
        return ApiException.notFound("Contact method not found");
    }

    /**
     * Stops a phone number from being set up where no SMS can be sent. Other edits and deletes still work, so that a method
     * left behind by a removed Twilio account can be cleaned up.
     */
    private void requireSms() {
        if (!config.twilio().isSet()) {
            throw ApiException.invalid(SMS_UNAVAILABLE);
        }
    }

    private void requireUsable(String type, @Nullable RawJson methodConfig) {
        String problem = TYPES.contains(type) ? problem(type, methodConfig)
                : "Method type must be one of: email, slack, pushover, telegram, sms.";
        if (problem != null) {
            throw ApiException.invalid(problem);
        }
    }

    private @Nullable String problem(String type, @Nullable RawJson methodConfig) {
        if (type.equals(UserContactMethod.EMAIL)) {
            return methodConfig == null ? null : emailProblem(methodConfig);
        }
        String problem = adapters.problem(type, methodConfig);
        return problem == null && type.equals(UserContactMethod.SLACK) ? slackProblem(methodConfig) : problem;
    }

    private static @Nullable String emailProblem(RawJson methodConfig) {
        record Email(String email) {}
        String address;
        try {
            address = RawJson.decode(methodConfig, Email.class).email;
        } catch (JacksonException e) {
            return "Invalid email configuration.";
        }
        if (!address.isEmpty() && MailAddress.parse(address) == null) {
            return "The email address is not valid.";
        }
        return Strings.utf8Length(address) > MAX_EMAIL_LENGTH ? "The email address is too long." : null;
    }

    /** The server calls this address for the user, so it must not lead into the server's own network. */
    private @Nullable String slackProblem(RawJson methodConfig) {
        record Slack(String webhookUrl) {}
        return egress.validateUrl(RawJson.decode(methodConfig, Slack.class).webhookUrl);
    }
}
