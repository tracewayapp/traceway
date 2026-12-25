package com.tracewayapp.traceway.services.oncall;

import com.tracewayapp.traceway.db.AfterCommit;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.notifications.NotificationMessage;
import com.tracewayapp.traceway.models.notifications.OutboxDelivery;
import com.tracewayapp.traceway.models.oncall.UserContactMethod;
import com.tracewayapp.traceway.repositories.transactional.ContactMethodRepository;
import com.tracewayapp.traceway.services.outbox.Drain;
import com.tracewayapp.traceway.services.outbox.Outbox;
import com.tracewayapp.traceway.util.AuthTokens;
import com.tracewayapp.traceway.util.FixedWindow;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** Proves with a code sent by SMS that a phone number belongs to who entered it. */
@Component
class PhoneVerification {
    private static final Duration CODE_LIFETIME = Duration.ofMinutes(10);
    private static final int MAX_ATTEMPTS = 5;
    private static final SecureRandom RANDOM = new SecureRandom();

    /**
     * Codes per phone number, whoever asks: the limits of the endpoints alone would still let accounts point one method after
     * the other at a number and flood it.
     */
    private final FixedWindow sends = new FixedWindow(3, Duration.ofHours(1));
    private final ContactMethodRepository contactMethodRepository;
    private final Db db;
    private final Outbox outbox;
    private final Drain drain;

    PhoneVerification(ContactMethodRepository contactMethodRepository, Db db, Outbox outbox, Drain drain) {
        this.contactMethodRepository = contactMethodRepository;
        this.db = db;
        this.outbox = outbox;
        this.drain = drain;
    }

    /** Stores a new code in place of the one before and queues its SMS, in the caller's transaction. */
    void begin(UserContactMethod method) {
        if (!sends.take(method.phoneNumber()).isZero()) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS.value(),
                    "Too many verification codes were sent to this number recently. Try again in an hour.");
        }
        String code = "%06d".formatted(RANDOM.nextInt(1_000_000));
        String cancelKey = Outbox.verificationCancelKey(method.id());
        outbox.cancelByKey(cancelKey);
        contactMethodRepository.setVerification(method.id(), AuthTokens.hash(code), Instant.now().plus(CODE_LIFETIME));
        outbox.enqueue(new Outbox.Delivery(OutboxDelivery.KIND_VERIFICATION, UserContactMethod.SMS, method.config(),
                NotificationMessage.of("Your Traceway verification code is " + code, "", NotificationMessage.INFO, "", null),
                null, cancelKey, null, null, null, ""));
        AfterCommit.run(drain::wake);
    }

    /** Refuses a wrong code. The attempt is used up at once, not in a transaction that the refusal would roll back. */
    void confirm(UserContactMethod method, String code) {
        if (method.verificationExpiresAt() == null || Instant.now().isAfter(method.verificationExpiresAt())) {
            throw ApiException.invalid("The code has expired. Request a new one.");
        }
        if (!contactMethodRepository.incrementVerificationAttempts(method.id(), MAX_ATTEMPTS)) {
            throw ApiException.invalid("Too many attempts. Request a new code.");
        }
        if (!AuthTokens.hash(code).equals(method.verificationCodeHash())) {
            throw ApiException.invalid("The code is not correct.");
        }
        db.transaction(() -> {
            contactMethodRepository.markVerified(method.id());
            outbox.cancelByKey(Outbox.verificationCancelKey(method.id()));
            return null;
        });
    }
}
