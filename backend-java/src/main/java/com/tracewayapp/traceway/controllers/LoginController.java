package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.accounts.LoginRequest;
import com.tracewayapp.traceway.dto.accounts.LoginResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.security.Anyone;
import com.tracewayapp.traceway.services.accounts.LoginService;
import com.tracewayapp.traceway.web.argument.InstanceAddress;
import com.tracewayapp.traceway.web.error.ApiExceptionHandler;
import com.tracewayapp.traceway.web.limits.MaxBody;
import com.tracewayapp.traceway.web.limits.RateLimited;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Signs in with a password. */
@RestController
class LoginController {
    private final LoginService loginService;

    LoginController(LoginService loginService) {
        this.loginService = loginService;
    }

    /** Runs before the body is read. */
    @ModelAttribute
    void requirePasswordLogin() {
        loginService.requirePasswordLogin();
    }

    @PostMapping("/api/login")
    @Anyone
    @RateLimited(calls = 10)
    @MaxBody(MaxBody.FORM)
    LoginResponse login(@InstanceAddress String backendUrl, @RequestBody LoginRequest request) {
        return loginService.login(request, backendUrl);
    }

    @ExceptionHandler
    ResponseEntity<Object> unreadable(HttpMessageNotReadableException error, HttpServletRequest request) {
        return ApiExceptionHandler.answer(refusal(error), request);
    }

    /** Credentials that make no sense are answered like wrong ones, unless they did not arrive whole. */
    static ApiException refusal(HttpMessageNotReadableException error) {
        return error.getCause() instanceof IOException ? ApiExceptionHandler.refusal(error) : LoginService.unknownCredentials();
    }
}
