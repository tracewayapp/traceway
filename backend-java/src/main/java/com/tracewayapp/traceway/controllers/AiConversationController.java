package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.PageResponse;
import com.tracewayapp.traceway.dto.telemetry.AiConversationListRequest;
import com.tracewayapp.traceway.dto.telemetry.AiConversationListResponse;
import com.tracewayapp.traceway.dto.telemetry.AiConversationRequest;
import com.tracewayapp.traceway.dto.telemetry.AiConversationResponse;
import com.tracewayapp.traceway.dto.telemetry.ListRequest;
import com.tracewayapp.traceway.models.telemetry.AiUserStats;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.CurrentProject;
import com.tracewayapp.traceway.security.ProjectAccess;
import com.tracewayapp.traceway.services.telemetry.AiConversationService;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The conversations with LLMs, and the users who had them. */
@RestController
@RequestMapping("/api")
@ProjectAccess
class AiConversationController {
    private final AiConversationService aiConversationService;

    AiConversationController(AiConversationService aiConversationService) {
        this.aiConversationService = aiConversationService;
    }

    @PostMapping("/ai-conversations/grouped")
    @AgentAccess
    AiConversationListResponse list(@CurrentProject UUID projectId, @Valid @RequestBody AiConversationListRequest request) {
        return aiConversationService.list(projectId, request);
    }

    @PostMapping("/ai-conversations/conversation")
    @AgentAccess
    AiConversationResponse get(@CurrentProject UUID projectId, @RequestBody AiConversationRequest request) {
        return aiConversationService.get(projectId, request);
    }

    @PostMapping("/ai-users/grouped")
    @AgentAccess
    PageResponse<AiUserStats> users(@CurrentProject UUID projectId, @Valid @RequestBody ListRequest request) {
        return PageResponse.of(aiConversationService.users(projectId, request), request.pagination());
    }
}
