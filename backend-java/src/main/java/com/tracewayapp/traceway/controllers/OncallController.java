package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.oncall.OncallNowResponse;
import com.tracewayapp.traceway.dto.oncall.ProjectOncallResponse;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.CurrentOrganization;
import com.tracewayapp.traceway.security.CurrentProject;
import com.tracewayapp.traceway.security.OrganizationAccess;
import com.tracewayapp.traceway.security.ProjectAccess;
import com.tracewayapp.traceway.services.oncall.OncallService;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Who is on call right now. */
@RestController
class OncallController {
    private final OncallService oncallService;

    OncallController(OncallService oncallService) {
        this.oncallService = oncallService;
    }

    @GetMapping("/api/organizations/{organizationId}/oncall/now")
    @AgentAccess
    @OrganizationAccess
    OncallNowResponse now(@CurrentOrganization int organizationId) {
        return oncallService.now(organizationId);
    }

    @GetMapping("/api/oncall/current")
    @AgentAccess
    @ProjectAccess
    ProjectOncallResponse current(@CurrentProject UUID projectId) {
        return oncallService.forProject(projectId);
    }
}
