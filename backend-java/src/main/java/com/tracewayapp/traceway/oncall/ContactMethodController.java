package com.tracewayapp.traceway.oncall;

import com.tracewayapp.traceway.accounts.AuthTokens;
import com.tracewayapp.traceway.accounts.Models.User;
import com.tracewayapp.traceway.accounts.UserRepository;
import com.tracewayapp.traceway.alerting.Adapter;
import com.tracewayapp.traceway.alerting.Adapters;
import com.tracewayapp.traceway.alerting.Egress;
import com.tracewayapp.traceway.alerting.Messages;
import com.tracewayapp.traceway.alerting.NotificationMessage;
import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.email.MailAddress;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.middleware.RateLimit.FixedWindowLimiter;
import com.tracewayapp.traceway.oncall.OncallModels.UserContactMethod;
import com.tracewayapp.traceway.outbox.Drain;
import com.tracewayapp.traceway.outbox.Outbox;
import com.tracewayapp.traceway.outbox.OutboxDelivery;
import com.tracewayapp.traceway.util.GoFormat;
import com.tracewayapp.traceway.util.GoStrings;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.io.IOException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import org.jdbi.v3.core.Handle;

/** {@code contact_method.controller.go}: how a user is paged, and the code that proves a phone number. */
@Singleton
final class ContactMethodController {
    private static final Set<String> TYPES = Set.of("email", "slack", "pushover", "telegram", "sms");
    private static final Duration CODE_TTL = Duration.ofMinutes(10);
    private static final int MAX_ATTEMPTS = 5;
    private static final int MAX_EMAIL_LENGTH = 254;
    private static final String SMS_UNAVAILABLE =
            "SMS is not available on this Traceway instance because no Twilio credentials are configured.";
    private static final SecureRandom RANDOM = new SecureRandom();
    /**
     * Codes sent per phone number, across all users and methods: the limits of the routes alone would still let accounts
     * re-point methods in a loop and flood a number.
     */
    private static final FixedWindowLimiter SENDS = new FixedWindowLimiter(3, Duration.ofHours(1));



    private final Config config;
    private final ContactMethodRepository contactMethodRepository;
    private final Db db;
    private final UserRepository userRepository;
    private final Egress egress;
    private final Outbox outbox;
    private final Drain drain;
    private final Adapters adapters;

    @Inject
    ContactMethodController(Config config, ContactMethodRepository contactMethodRepository, Db db, UserRepository userRepository,
            Egress egress, Outbox outbox, Drain drain, Adapters adapters) {
        this.config = config;
        this.contactMethodRepository = contactMethodRepository;
        this.db = db;
        this.userRepository = userRepository;
        this.egress = egress;
        this.outbox = outbox;
        this.drain = drain;
        this.adapters = adapters;
    }

    record Request(String methodType, RawJson config, Boolean enabled) {}

    record VerifyRequest(String code) {}

    /**
     * SMS that could not be delivered at all. It stops a phone number from being set up, not plain edits or deletes, so a
     * method left behind by a removed Twilio configuration can still be cleaned up.
     */
    private boolean smsUnavailable(String type) {
        return type.equals("sms") && !config.twilioEnabled();
    }

    void list(Ctx c) {
        c.json(200, GoJson.h("methods", contactMethodRepository.findByUser(Db.tx(c), AuthContext.userId(c)),
                "smsEnabled", config.twilioEnabled()));
    }

    void create(Ctx c) {
        Request request = Bodies.bind(c, Request.class, "Invalid request body");
        if (request == null) {
            return;
        }
        Handle tx = Db.tx(c);
        int userId = AuthContext.userId(c);
        String problem = smsUnavailable(request.methodType) ? SMS_UNAVAILABLE : problem(request.methodType, request.config);
        if (problem == null && contactMethodRepository.findByUser(tx, userId).stream()
                .anyMatch(m -> m.methodType().equals(request.methodType) && RawJson.sameValue(m.config(), request.config))) {
            problem = "You already have this contact method.";
        }
        if (problem != null) {
            c.json(422, GoJson.error(problem));
            return;
        }
        // Only a phone number has to be proven.
        boolean sms = request.methodType.equals("sms");
        UserContactMethod method = new UserContactMethod(0, userId, request.methodType,
                request.config == null ? new RawJson("") : request.config, request.enabled == null || request.enabled, !sms,
                "", null, 0, Instant.now());
        method = method.withId(contactMethodRepository.create(tx, method));
        if (!sms || beginVerification(c, tx, method)) {
            c.json(201, method);
        }
    }

    void update(Ctx c) {
        Handle tx = Db.tx(c);
        UserContactMethod method = load(c, id -> contactMethodRepository.findById(tx, id).orElse(null));
        Request request = method == null ? null : Bodies.bind(c, Request.class, "Invalid request body");
        if (request == null) {
            return;
        }
        String type = request.methodType.isEmpty() ? method.methodType() : request.methodType;
        RawJson cfg = request.config == null ? method.config() : request.config;
        boolean typeChanged = !type.equals(method.methodType());
        if (request.config != null || typeChanged) {
            String problem = problem(type, cfg);
            if (problem != null) {
                c.json(422, GoJson.error(problem));
                return;
            }
        }
        // Another number voids the verification; the rest of the document says nothing about it.
        boolean reverify = type.equals("sms")
                && (typeChanged || !Escalator.phoneNumber(method.config()).equals(Escalator.phoneNumber(cfg)));
        if (reverify && smsUnavailable(type)) {
            c.json(422, GoJson.error(SMS_UNAVAILABLE));
            return;
        }
        boolean verified = !type.equals("sms") || method.verified() && !reverify;
        UserContactMethod updated = new UserContactMethod(method.id(), method.userId(), type, cfg,
                request.enabled == null ? method.enabled() : request.enabled, verified, method.verificationCodeHash(),
                method.verificationExpiresAt(), method.verificationAttempts(), method.createdAt());
        contactMethodRepository.update(tx, updated);
        if (!reverify || beginVerification(c, tx, updated)) {
            c.json(200, updated);
        }
    }

    /** Stores a fresh hashed code and queues its SMS. False when the number got too many codes, which is then answered. */
    private boolean beginVerification(Ctx c, Handle tx, UserContactMethod method) {
        if (SENDS.take(Escalator.phoneNumber(method.config())) != 0) {
            c.json(429, GoJson.error("Too many verification codes were sent to this number recently. Try again in an hour."));
            return false;
        }
        String code = String.format("%06d", RANDOM.nextInt(1_000_000));
        String cancelKey = Outbox.verificationCancelKey(method.id());
        outbox.cancelByKey(tx, cancelKey);
        contactMethodRepository.setVerification(tx, method.id(), AuthTokens.hash(code), Instant.now().plus(CODE_TTL));
        outbox.enqueue(tx, new Outbox.Delivery(OutboxDelivery.KIND_VERIFICATION, "sms", method.config(),
                NotificationMessage.of("Your Traceway verification code is " + code, "", NotificationMessage.INFO, "", null),
                null, cancelKey, null, null, null, ""));
        // Not before the commit: the worker would find nothing and sleep out its interval.
        Db.onCommit(c, drain::wake);
        return true;
    }

    /** Runs without the transactional middleware: using up an attempt must survive the 422 a wrong code is answered with. */
    void verify(Ctx c) {
        ContactMethodRepository repo = contactMethodRepository;
        UserContactMethod method = load(c, id -> db.transaction(tx -> repo.findById(tx, id)).orElse(null));
        VerifyRequest request = method == null ? null : Bodies.bind(c, VerifyRequest.class, "Invalid request body");
        if (request == null) {
            return;
        }
        if (method.verified()) {
            c.json(200, GoJson.h("verified", true));
            return;
        }
        String problem = null;
        if (method.verificationExpiresAt() == null || Instant.now().isAfter(method.verificationExpiresAt())) {
            problem = "The code has expired. Request a new one.";
        } else if (!db.transaction(tx -> repo.incrementVerificationAttempts(tx, method.id(), MAX_ATTEMPTS))) {
            problem = "Too many attempts. Request a new code.";
        } else if (!AuthTokens.hash(GoStrings.trimSpace(request.code)).equals(method.verificationCodeHash())) {
            problem = "The code is not correct.";
        }
        if (problem != null) {
            c.json(422, GoJson.error(problem));
            return;
        }
        db.transaction(tx -> {
            repo.markVerified(tx, method.id());
            outbox.cancelByKey(tx, Outbox.verificationCancelKey(method.id()));
            return null;
        });
        c.json(200, GoJson.h("verified", true));
    }

    void resendCode(Ctx c) {
        Handle tx = Db.tx(c);
        UserContactMethod method = load(c, id -> contactMethodRepository.findById(tx, id).orElse(null));
        if (method == null) {
            return;
        }
        String problem = null;
        if (!method.methodType().equals("sms")) {
            problem = "Only phone numbers need verification.";
        } else if (method.verified()) {
            problem = "This phone number is already verified.";
        } else if (smsUnavailable("sms")) {
            problem = SMS_UNAVAILABLE;
        }
        if (problem != null) {
            c.json(422, GoJson.error(problem));
            return;
        }
        if (beginVerification(c, tx, method)) {
            c.json(200, GoJson.h("message", "Verification code sent"));
        }
    }

    void delete(Ctx c) {
        Handle tx = Db.tx(c);
        UserContactMethod method = load(c, id -> contactMethodRepository.findById(tx, id).orElse(null));
        if (method != null) {
            contactMethodRepository.delete(tx, method.id());
            c.json(200, GoJson.h("message", "Contact method deleted"));
        }
    }

    /** Sends a test message through one method, without a transaction held open. */
    void test(Ctx c) {
        User user = db.transaction(tx -> userRepository.findById(tx, AuthContext.userId(c))).orElse(null);
        UserContactMethod method = load(c, id -> user == null ? null
                : db.transaction(tx -> contactMethodRepository.findById(tx, id)).orElse(null));
        if (method == null) {
            return;
        }
        if (smsUnavailable(method.methodType())) {
            c.json(422, GoJson.error(SMS_UNAVAILABLE));
            return;
        }
        if (method.methodType().equals("sms") && !method.verified()) {
            c.json(422, GoJson.error("Verify this phone number before testing it."));
            return;
        }
        RawJson cfg = method.methodType().equals("email")
                ? Escalator.email(user.email(), Escalator.emailOverride(method.config())).config() : method.config();
        String error = adapters.test(method.methodType(), cfg, Messages.testContactMethod());
        if (error == null) {
            c.json(200, GoJson.h("success", true));
        } else {
            c.json(422, GoJson.error(error));
        }
    }

    private interface Finder {
        UserContactMethod find(int id);
    }

    /** The caller's own method, or null when the request was answered. */
    private static UserContactMethod load(Ctx c, Finder finder) {
        Integer id = GoFormat.atoi(c.param("id"));
        if (id == null) {
            c.json(400, GoJson.error("Invalid contact method ID"));
            return null;
        }
        UserContactMethod method = finder.find(id);
        if (method == null || method.userId() != AuthContext.userId(c)) {
            c.json(404, GoJson.error("Contact method not found"));
            return null;
        }
        return method;
    }

    /** What is wrong with a method, or null. */
    private String problem(String type, RawJson cfg) {
        if (!TYPES.contains(type)) {
            return "Method type must be one of: email, slack, pushover, telegram, sms.";
        }
        if (type.equals("email")) {
            record Email(String email) {}
            String email = "";
            if (cfg != null) {
                try {
                    email = RawJson.decode(cfg, Email.class).email;
                } catch (IOException e) {
                    return "Invalid email configuration.";
                }
            }
            if (!email.isEmpty() && MailAddress.parse(email) == null) {
                return "The email address is not valid.";
            }
            return GoStrings.utf8Length(email) > MAX_EMAIL_LENGTH ? "The email address is too long." : null;
        }
        String problem = adapters.problem(type, cfg);
        if (problem == null && type.equals("slack")) {
            record Slack(String webhookUrl) {}
            try {
                problem = egress.validateUrl(RawJson.decode(cfg, Slack.class).webhookUrl);
            } catch (IOException e) {
                // Adapter.problem decoded it already.
            }
        }
        return problem;
    }
}
