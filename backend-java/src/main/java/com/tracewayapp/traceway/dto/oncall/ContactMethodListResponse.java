package com.tracewayapp.traceway.dto.oncall;

import java.util.List;

/** The contact methods of a user, and whether the server can send SMS. */
public record ContactMethodListResponse(List<ContactMethodResponse> methods, boolean smsEnabled) {}
