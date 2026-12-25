package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.dashboards.HomeLayoutRequest;
import com.tracewayapp.traceway.dto.dashboards.HomeLayoutResponse;
import com.tracewayapp.traceway.dto.dashboards.HomeOrderRequest;
import com.tracewayapp.traceway.dto.dashboards.HomeWidgetResponse;
import com.tracewayapp.traceway.dto.dashboards.ReorderedResponse;
import com.tracewayapp.traceway.dto.dashboards.StarResponse;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.CurrentProject;
import com.tracewayapp.traceway.security.CurrentUser;
import com.tracewayapp.traceway.security.ProjectAccess;
import com.tracewayapp.traceway.services.dashboards.StarredWidgetService;
import com.tracewayapp.traceway.web.argument.PathId;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The widgets on the home page of a project. */
@RestController
@RequestMapping("/api")
class StarredWidgetController {
    private final StarredWidgetService starredWidgetService;

    StarredWidgetController(StarredWidgetService starredWidgetService) {
        this.starredWidgetService = starredWidgetService;
    }

    @GetMapping("/dashboards/starred")
    @AgentAccess
    @ProjectAccess
    List<HomeWidgetResponse> list(@CurrentProject UUID projectId) {
        return starredWidgetService.list(projectId);
    }

    @PutMapping("/dashboards/{id}/widgets/{wid}/star")
    @ProjectAccess(write = true)
    StarResponse toggle(@CurrentUser int userId, @CurrentProject UUID projectId, @PathId("dashboard id") int id,
            @PathVariable String wid) {
        return new StarResponse(wid, starredWidgetService.toggle(userId, projectId, id, wid));
    }

    @PutMapping("/starred-widgets/reorder")
    @ProjectAccess(write = true)
    ReorderedResponse reorder(@CurrentProject UUID projectId, @Valid @RequestBody HomeOrderRequest request) {
        starredWidgetService.reorder(projectId, request.ids());
        return ReorderedResponse.DONE;
    }

    @PutMapping("/starred-widgets/{id}")
    @ProjectAccess(write = true)
    HomeLayoutResponse resize(@CurrentProject UUID projectId, @PathId("starred widget id") int id,
            @Valid @RequestBody HomeLayoutRequest request) {
        return HomeLayoutResponse.of(starredWidgetService.resize(projectId, id, request));
    }
}
