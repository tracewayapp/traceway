package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.oncall.PersonalRulesRequest;
import com.tracewayapp.traceway.dto.oncall.PersonalRulesResponse;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.CurrentUser;
import com.tracewayapp.traceway.security.SignedIn;
import com.tracewayapp.traceway.services.oncall.PersonalRuleService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** In which order the signed-in user is reached. */
@RestController
@RequestMapping("/api/user-notification-rules")
@SignedIn
class PersonalRuleController {
    private final PersonalRuleService personalRuleService;

    PersonalRuleController(PersonalRuleService personalRuleService) {
        this.personalRuleService = personalRuleService;
    }

    @GetMapping
    @AgentAccess
    PersonalRulesResponse get(@CurrentUser int userId) {
        return personalRuleService.get(userId);
    }

    @PutMapping
    @AgentAccess(write = true)
    PersonalRulesResponse replace(@CurrentUser int userId, @RequestBody PersonalRulesRequest request) {
        return personalRuleService.replace(userId, request);
    }
}
