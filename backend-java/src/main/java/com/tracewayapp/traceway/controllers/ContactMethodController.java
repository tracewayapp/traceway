package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.MessageResponse;
import com.tracewayapp.traceway.dto.SuccessResponse;
import com.tracewayapp.traceway.dto.oncall.ContactMethodListResponse;
import com.tracewayapp.traceway.dto.oncall.ContactMethodRequest;
import com.tracewayapp.traceway.dto.oncall.ContactMethodResponse;
import com.tracewayapp.traceway.dto.oncall.VerifiedResponse;
import com.tracewayapp.traceway.dto.oncall.VerifyContactMethodRequest;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.CurrentUser;
import com.tracewayapp.traceway.security.SignedIn;
import com.tracewayapp.traceway.services.oncall.ContactMethodService;
import com.tracewayapp.traceway.web.argument.DeferredBody;
import com.tracewayapp.traceway.web.argument.PathId;
import com.tracewayapp.traceway.web.limits.RateLimited;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** How the signed-in user is reached. */
@RestController
@RequestMapping("/api/contact-methods")
@SignedIn
class ContactMethodController {
    private final ContactMethodService contactMethodService;

    ContactMethodController(ContactMethodService contactMethodService) {
        this.contactMethodService = contactMethodService;
    }

    @GetMapping
    @AgentAccess
    ContactMethodListResponse list(@CurrentUser int userId) {
        return contactMethodService.list(userId);
    }

    @PostMapping
    @AgentAccess(write = true)
    @ResponseStatus(HttpStatus.CREATED)
    @RateLimited(calls = 20, minutes = 10, by = RateLimited.Client.USER)
    ContactMethodResponse create(@CurrentUser int userId, @RequestBody ContactMethodRequest request) {
        return ContactMethodResponse.of(contactMethodService.create(userId, request));
    }

    @PutMapping("/{id}")
    @AgentAccess(write = true)
    @RateLimited(calls = 30, minutes = 10, by = RateLimited.Client.USER)
    ContactMethodResponse update(@CurrentUser int userId, @PathId("contact method ID") int id,
            DeferredBody<ContactMethodRequest> body) {
        return ContactMethodResponse.of(contactMethodService.update(userId, id, body));
    }

    @DeleteMapping("/{id}")
    @AgentAccess(write = true)
    MessageResponse delete(@CurrentUser int userId, @PathId("contact method ID") int id) {
        contactMethodService.delete(userId, id);
        return new MessageResponse("Contact method deleted");
    }

    @PostMapping("/{id}/test")
    @AgentAccess(write = true)
    @RateLimited(calls = 10, minutes = 10, by = RateLimited.Client.USER)
    SuccessResponse test(@CurrentUser int userId, @PathId("contact method ID") int id) {
        contactMethodService.test(userId, id);
        return SuccessResponse.DONE;
    }

    @PostMapping("/{id}/verify")
    @AgentAccess(write = true)
    @RateLimited(calls = 10, by = RateLimited.Client.USER)
    VerifiedResponse verify(@CurrentUser int userId, @PathId("contact method ID") int id,
            DeferredBody<VerifyContactMethodRequest> body) {
        contactMethodService.verify(userId, id, () -> body.get().code());
        return VerifiedResponse.DONE;
    }

    @PostMapping("/{id}/resend-code")
    @AgentAccess(write = true)
    @RateLimited(calls = 3, minutes = 5, by = RateLimited.Client.USER)
    MessageResponse resendCode(@CurrentUser int userId, @PathId("contact method ID") int id) {
        contactMethodService.resendCode(userId, id);
        return new MessageResponse("Verification code sent");
    }
}
