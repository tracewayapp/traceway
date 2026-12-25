package com.tracewayapp.traceway.dto.authserver;

import com.tracewayapp.traceway.models.accounts.AgentGrantOrganization;
import java.util.List;

/**
 * The account an agent login is approved with and every organization of it: the login reaches all of them, which the
 * consent pages say.
 */
public record GranteeResponse(String name, String email, List<AgentGrantOrganization> organizations) {}
