package com.tracewayapp.traceway.services.oncall;

import com.tracewayapp.traceway.dto.oncall.ContactMethodRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.oncall.UserContactMethod;
import com.tracewayapp.traceway.repositories.transactional.ContactMethodRepository;
import com.tracewayapp.traceway.services.notifications.ClosesDatabases;
import com.tracewayapp.traceway.services.notifications.TestServer;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ExtendWith(ClosesDatabases.class)
class ContactMethodServiceTest {
    private static final ContactMethodRequest PHONE = phone("+12025550123");
    private static final String WRONG = "The code is not correct.";

    private TestServer server;
    private ContactMethodService contactMethods;

    @BeforeEach
    void start(@TempDir Path directory) throws Exception {
        server = new TestServer(directory, Map.of("TWILIO_ACCOUNT_SID", "ACtest", "TWILIO_AUTH_TOKEN", "test-token",
                "TWILIO_FROM_NUMBER", "+15005550006"));
        contactMethods = server.parts.get(ContactMethodService.class);
    }

    private static ContactMethodRequest phone(String number) {
        return new ContactMethodRequest(UserContactMethod.SMS, new RawJson("{\"phoneNumber\":\"" + number + "\"}"), null);
    }

    private UserContactMethod stored(UserContactMethod method) {
        return server.parts.get(ContactMethodRepository.class).findById(method.id()).orElseThrow();
    }

    /** The status and code of each queued SMS, oldest first. */
    private List<String> queued() {
        return server.db.main().jdbc().sql("SELECT status || ' ' || message FROM notification_outbox ORDER BY id").query(String.class)
                .list().stream().map(row -> row.replaceAll("^(\\w+) .*code is (\\d{6}).*$", "$1 $2")).toList();
    }

    private String sentCode() {
        return queued().getLast().replaceAll("\\D", "");
    }

    private static String wrongFor(String code) {
        return code.equals("000000") ? "111111" : "000000";
    }

    private static void refused(int status, String message, Executable call) {
        ApiException refusal = assertThrows(ApiException.class, call);
        assertEquals(message, refusal.getMessage());
        assertEquals(status, refusal.status());
    }

    @Test
    void aWrongCodeUsesUpAnAttemptAlthoughItIsRefused() {
        UserContactMethod method = contactMethods.create(server.alice, PHONE);
        String code = sentCode();
        for (int attempt = 1; attempt <= 5; attempt++) {
            refused(422, WRONG, () -> contactMethods.verify(server.alice, method.id(), () -> wrongFor(code)));
            assertEquals(attempt, stored(method).verificationAttempts());
        }
        refused(422, "Too many attempts. Request a new code.", () -> contactMethods.verify(server.alice, method.id(), () -> code));
        assertFalse(stored(method).verified());
    }

    @Test
    void theRightCodeVerifiesAndCancelsWhatIsStillQueued() {
        UserContactMethod method = contactMethods.create(server.alice, PHONE);
        String code = sentCode();
        contactMethods.verify(server.alice, method.id(), () -> code);
        assertTrue(stored(method).verified());
        assertEquals(List.of("cancelled " + code), queued());
    }

    @Test
    void aNewCodeReplacesTheOneBefore() {
        UserContactMethod method = contactMethods.create(server.alice, PHONE);
        refused(422, WRONG, () -> contactMethods.verify(server.alice, method.id(), () -> wrongFor(sentCode())));
        contactMethods.resendCode(server.alice, method.id());
        assertEquals(0, stored(method).verificationAttempts());
        assertEquals(List.of("cancelled", "pending"), queued().stream().map(row -> row.split(" ")[0]).toList());
    }

    @Test
    void aNumberGetsThreeCodesAnHourWhoeverAsks() {
        UserContactMethod method = contactMethods.create(server.alice, PHONE);
        contactMethods.resendCode(server.alice, method.id());
        contactMethods.create(server.bob, PHONE);
        List<String> before = queued();
        refused(429, "Too many verification codes were sent to this number recently. Try again in an hour.",
                () -> contactMethods.resendCode(server.alice, method.id()));
        assertEquals(before, queued());
    }

    @Test
    void anotherNumberHasToBeConfirmedAgain() {
        UserContactMethod method = contactMethods.create(server.alice, PHONE);
        contactMethods.verify(server.alice, method.id(), this::sentCode);
        contactMethods.update(server.alice, method.id(), () -> new ContactMethodRequest("", null, false));
        assertTrue(stored(method).verified());
        contactMethods.update(server.alice, method.id(), () -> phone("+12025550199"));
        assertFalse(stored(method).verified());
    }

    @Test
    void somebodyElsesMethodIsNotFound() {
        UserContactMethod method = contactMethods.create(server.alice, PHONE);
        refused(404, "Contact method not found", () -> contactMethods.delete(server.bob, method.id()));
        refused(404, "Contact method not found", () -> contactMethods.verify(server.bob, method.id(), this::sentCode));
        assertEquals(0, stored(method).verificationAttempts());
    }
}
