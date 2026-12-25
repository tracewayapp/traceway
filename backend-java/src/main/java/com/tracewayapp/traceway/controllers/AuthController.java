package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.MessageResponse;
import com.tracewayapp.traceway.dto.accounts.ForgotPasswordRequest;
import com.tracewayapp.traceway.dto.accounts.PasswordResetTokenResponse;
import com.tracewayapp.traceway.dto.accounts.RegisterRequest;
import com.tracewayapp.traceway.dto.accounts.RegisterResponse;
import com.tracewayapp.traceway.dto.accounts.ResetPasswordRequest;
import com.tracewayapp.traceway.security.Anyone;
import com.tracewayapp.traceway.services.accounts.LoginService;
import com.tracewayapp.traceway.services.accounts.PasswordResetService;
import com.tracewayapp.traceway.services.accounts.RegistrationService;
import com.tracewayapp.traceway.web.argument.ClientAddress;
import com.tracewayapp.traceway.web.argument.InstanceAddress;
import com.tracewayapp.traceway.web.limits.MaxBody;
import com.tracewayapp.traceway.web.limits.RateLimited;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Accounts with a password: registration, and a new password for one that was forgotten. */
@RestController
@RequestMapping("/api")
@Anyone
class AuthController {
    private final LoginService loginService;
    private final RegistrationService registrationService;
    private final PasswordResetService passwordResetService;

    AuthController(LoginService loginService, RegistrationService registrationService,
            PasswordResetService passwordResetService) {
        this.loginService = loginService;
        this.registrationService = registrationService;
        this.passwordResetService = passwordResetService;
    }

    /** Runs before the body is read. */
    @ModelAttribute
    void requirePasswordLogin() {
        loginService.requirePasswordLogin();
    }

    @PostMapping("/register")
    @RateLimited(calls = 10)
    @MaxBody(MaxBody.FORM)
    @ResponseStatus(HttpStatus.CREATED)
    RegisterResponse register(@ClientAddress String clientAddress, @InstanceAddress String backendUrl,
            @Valid @RequestBody RegisterRequest request) {
        return registrationService.register(request, clientAddress, backendUrl);
    }

    @PostMapping("/forgot-password")
    @RateLimited(calls = 5)
    @MaxBody(MaxBody.FORM)
    MessageResponse forgotPassword(@Valid @RequestBody ForgotPasswordRequest request) {
        passwordResetService.request(request.email());
        return new MessageResponse("If an account exists with this email, a password reset link will be sent to it.");
    }

    @GetMapping("/password-reset/{token}")
    @RateLimited(calls = 30)
    PasswordResetTokenResponse checkResetToken(@PathVariable String token) {
        return passwordResetService.check(token);
    }

    @PostMapping("/password-reset/{token}")
    @RateLimited(calls = 10)
    @MaxBody(MaxBody.FORM)
    MessageResponse resetPassword(@PathVariable String token, @Valid @RequestBody ResetPasswordRequest request) {
        passwordResetService.reset(token, request.password());
        return new MessageResponse("Password has been reset successfully");
    }
}
