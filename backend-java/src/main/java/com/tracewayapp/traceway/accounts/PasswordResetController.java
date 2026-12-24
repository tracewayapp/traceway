package com.tracewayapp.traceway.accounts;

import com.tracewayapp.traceway.accounts.Models.User;
import com.tracewayapp.traceway.accounts.Models.UserWithReset;
import com.tracewayapp.traceway.auth.Passwords;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.email.EmailService;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.binding.Binder;
import com.tracewayapp.traceway.http.binding.Email;
import com.tracewayapp.traceway.http.binding.Min;
import com.tracewayapp.traceway.http.binding.Required;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.middleware.Bodies;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jdbi.v3.core.Handle;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** {@code password_reset.controller.go}. */
@Singleton
public final class PasswordResetController {
    static final Duration TOKEN_EXPIRY = Duration.ofHours(1);
    static final Duration RATE_LIMIT_PERIOD = Duration.ofHours(1);
    static final String SENT = "If an account exists with this email, a password reset link will be sent to it.";



    private final Config config;
    private final UserRepository userRepository;
    private final EmailService emailService;
    private final Db db;

    @Inject
    PasswordResetController(Config config, UserRepository userRepository, EmailService emailService, Db db) {
        this.config = config;
        this.userRepository = userRepository;
        this.emailService = emailService;
        this.db = db;
    }

    public record ForgotPasswordRequest(@Required @Email String email) {}

    public record ResetPasswordRequest(@Required @Min(8) String password) {}

    public record PasswordResetTokenInfo(boolean valid, @OmitEmpty String email) {}

    private boolean disabled(Ctx c) {
        if (config.passwordLoginDisabled()) {
            c.json(403, GoJson.error(AuthController.PASSWORD_LOGIN_DISABLED));
            return true;
        }
        return false;
    }

    public void forgotPassword(Ctx c) {
        if (disabled(c)) {
            return;
        }
        Handle tx = Db.tx(c);
        ForgotPasswordRequest request;
        try {
            request = c.bindJson(ForgotPasswordRequest.class);
        } catch (Binder.BindException e) {
            Bodies.rejectBindError(c, e, "Invalid request body");
            return;
        }
        User user = userRepository.findByEmail(tx, request.email()).orElse(null);
        if (user == null) {
            c.json(200, GoJson.h("message", SENT));
            return;
        }
        // Go checks user.PasswordResetRequestedAt here, but FindByEmail never selects that column, so the
        // per-account limit never applies; the per-IP limiter on the route is what bounds the mails.
        String token = UUID.randomUUID().toString();
        userRepository.setPasswordResetToken(tx, user.id(), token, Instant.now().plus(TOKEN_EXPIRY));
        String email = user.email();
        Db.onCommit(c, () -> Thread.ofVirtual().start(() -> send(email, token)));
        c.json(200, GoJson.h("message", SENT));
    }

    void send(String to, String token) {
        String url = emailService.baseUrl() + "/reset-password?token=" + token;
        try {
            emailService.send(EmailService.Email.of(List.of(to), "Reset your Traceway password", """
                            Hello,

                            You requested to reset your password for your Traceway account.

                            Click the link below to reset your password:
                            %s

                            This link will expire in 1 hour.

                            If you did not request this password reset, you can safely ignore this email.

                            Best regards,
                            The Traceway Team
                            """.formatted(url), "password_reset", null, "Reset your password", url,
                    "This link expires in 1 hour. If you did not ask for a reset, you can safely ignore this email and your password stays unchanged."));
            Log.logf("Password reset email sent to %s", to);
        } catch (Exception e) {
            Log.logf("Failed to send password reset email to %s: %s", to, e.getMessage());
        }
    }

    public void validateToken(Ctx c) {
        if (disabled(c)) {
            return;
        }
        String token = c.param("token");
        UserWithReset user = db.transaction(tx -> userRepository.findByPasswordResetToken(tx, token).orElse(null));
        if (user == null || user.passwordResetExpiresAt() == null || Instant.now().isAfter(user.passwordResetExpiresAt())) {
            c.json(200, new PasswordResetTokenInfo(false, ""));
            return;
        }
        c.json(200, new PasswordResetTokenInfo(true, user.email()));
    }

    public void resetPassword(Ctx c) {
        if (disabled(c)) {
            return;
        }
        Handle tx = Db.tx(c);
        String token = c.param("token");
        ResetPasswordRequest request;
        try {
            request = c.bindJson(ResetPasswordRequest.class);
        } catch (Binder.BindException e) {
            Bodies.rejectBindError(c, e, "Invalid request body");
            return;
        }
        UserWithReset user = userRepository.findByPasswordResetToken(tx, token).orElse(null);
        if (user == null || user.passwordResetExpiresAt() == null || Instant.now().isAfter(user.passwordResetExpiresAt())) {
            c.json(400, GoJson.error("Invalid or expired reset token"));
            return;
        }
        String hashed;
        try {
            hashed = Passwords.hash(request.password());
        } catch (IllegalArgumentException e) {
            c.abortWithError(500, e);
            return;
        }
        userRepository.updatePassword(tx, user.id(), hashed);
        userRepository.clearPasswordResetToken(tx, user.id());
        c.json(200, GoJson.h("message", "Password has been reset successfully"));
    }
}
