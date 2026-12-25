package com.tracewayapp.traceway.services.accounts;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.AfterCommit;
import com.tracewayapp.traceway.models.accounts.Invitation;
import com.tracewayapp.traceway.services.email.EmailService;
import com.tracewayapp.traceway.services.email.EmailService.Email;
import java.io.IOException;
import java.util.List;
import org.springframework.stereotype.Service;

/**
 * The emails with a link to an account. They go out once what they link to is saved, and no request waits for them: one that
 * fails is only logged, since the person can ask for another.
 */
@Service
class AccountEmails {
    private final EmailService emailService;

    AccountEmails(EmailService emailService) {
        this.emailService = emailService;
    }

    /** What the {@code invitation} template shows. */
    public record InvitationData(String inviterName, String orgName) {}

    void sendInvitation(Invitation invitation, String inviterName, String organizationName) {
        String url = emailService.baseUrl() + "/accept-invitation?token=" + invitation.token();
        String text = """
                Hello,

                %s has invited you to join %s on Traceway.

                Click the link below to accept the invitation:
                %s

                This invitation will expire in 7 days.

                If you did not expect this invitation, you can safely ignore this email.

                Best regards,
                The Traceway Team
                """.formatted(inviterName, organizationName, url);
        sendLater(Email.of(List.of(invitation.email()), "You've been invited to join " + organizationName + " on Traceway", text,
                "invitation", new InvitationData(inviterName, organizationName), "Join " + organizationName + " on Traceway", url,
                "This invitation expires in 7 days. If you did not expect it, you can safely ignore this email."));
    }

    void sendPasswordReset(String address, String token) {
        String url = emailService.baseUrl() + "/reset-password?token=" + token;
        String text = """
                Hello,

                You requested to reset your password for your Traceway account.

                Click the link below to reset your password:
                %s

                This link will expire in 1 hour.

                If you did not request this password reset, you can safely ignore this email.

                Best regards,
                The Traceway Team
                """.formatted(url);
        sendLater(Email.of(List.of(address), "Reset your Traceway password", text,
                "password_reset", null, "Reset your password", url,
                "This link expires in 1 hour. If you did not ask for a reset, you can safely ignore this email and your password"
                        + " stays unchanged."));
    }

    private void sendLater(Email email) {
        AfterCommit.run(() -> Thread.ofVirtual().name("account-email").start(() -> send(email)));
    }

    private void send(Email email) {
        String address = email.to().getFirst();
        try {
            emailService.send(email);
            Log.info("Email \"%s\" sent to %s", email.title(), address);
        } catch (IOException | RuntimeException e) {
            Log.failure("Failed to send the email \"%s\" to %s: %s", email.title(), address, e.getMessage());
        }
    }
}
