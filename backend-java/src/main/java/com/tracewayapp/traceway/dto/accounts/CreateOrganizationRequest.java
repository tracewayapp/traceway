package com.tracewayapp.traceway.dto.accounts;

/** @param timezone the name of a time zone; UTC when it is empty */
public record CreateOrganizationRequest(String name, String timezone) {}
