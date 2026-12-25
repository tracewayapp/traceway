package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.CountResponse;
import com.tracewayapp.traceway.dto.DeletedResponse;
import com.tracewayapp.traceway.dto.notifications.NotificationRuleResponse;
import com.tracewayapp.traceway.dto.slo.SloDetailResponse;
import com.tracewayapp.traceway.dto.slo.SloListResponse;
import com.tracewayapp.traceway.dto.slo.SloPreviewRequest;
import com.tracewayapp.traceway.dto.slo.SloPreviewResponse;
import com.tracewayapp.traceway.dto.slo.SloRequest;
import com.tracewayapp.traceway.dto.slo.SloResponse;
import com.tracewayapp.traceway.dto.slo.SloSeriesRequest;
import com.tracewayapp.traceway.dto.slo.SloSeriesResponse;
import com.tracewayapp.traceway.models.slo.Slo;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.CurrentProject;
import com.tracewayapp.traceway.security.CurrentUser;
import com.tracewayapp.traceway.security.ProjectAccess;
import com.tracewayapp.traceway.services.slo.SloService;
import com.tracewayapp.traceway.web.argument.ClientConnection;
import com.tracewayapp.traceway.web.argument.PathId;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Service level objectives of a project. */
@RestController
@RequestMapping("/api/slos")
@ProjectAccess
class SloController {
    private final SloService sloService;

    SloController(SloService sloService) {
        this.sloService = sloService;
    }

    @GetMapping
    @AgentAccess
    SloListResponse list(@CurrentProject UUID projectId) {
        return SloListResponse.of(sloService.list(projectId));
    }

    @PostMapping
    @AgentAccess(write = true)
    @ProjectAccess(write = true)
    @ResponseStatus(HttpStatus.CREATED)
    SloResponse create(@CurrentProject UUID projectId, @CurrentUser int userId, @Valid @RequestBody SloRequest request) {
        return SloResponse.of(sloService.create(projectId, userId, request));
    }

    @GetMapping("/breached-count")
    @AgentAccess
    CountResponse breachedCount(@CurrentProject UUID projectId) {
        return new CountResponse(sloService.countBreached(projectId));
    }

    @PostMapping("/preview")
    @AgentAccess
    SloPreviewResponse preview(@CurrentProject UUID projectId, @RequestBody SloPreviewRequest request, ClientConnection client) {
        return sloService.preview(projectId, request, client::isGone);
    }

    @GetMapping("/{id}")
    @AgentAccess
    SloDetailResponse get(@CurrentProject UUID projectId, @PathId(value = "SLO id", min = 1) int id) {
        Slo slo = sloService.get(projectId, id);
        return new SloDetailResponse(sloService.rules(projectId, id).stream().map(NotificationRuleResponse::of).toList(),
                SloResponse.of(slo));
    }

    @PutMapping("/{id}")
    @AgentAccess(write = true)
    @ProjectAccess(write = true)
    SloResponse update(@CurrentProject UUID projectId, @PathId(value = "SLO id", min = 1) int id, @RequestBody SloRequest request) {
        return SloResponse.of(sloService.update(projectId, id, request));
    }

    @DeleteMapping("/{id}")
    @AgentAccess(write = true)
    @ProjectAccess(write = true)
    DeletedResponse delete(@CurrentProject UUID projectId, @PathId(value = "SLO id", min = 1) int id) {
        sloService.delete(projectId, id);
        return DeletedResponse.DONE;
    }

    @PostMapping("/{id}/series")
    @AgentAccess
    SloSeriesResponse series(@CurrentProject UUID projectId, @PathId(value = "SLO id", min = 1) int id, @RequestBody SloSeriesRequest request) {
        return new SloSeriesResponse(sloService.series(projectId, id, request));
    }
}
