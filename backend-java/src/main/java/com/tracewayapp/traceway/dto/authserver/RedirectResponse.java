package com.tracewayapp.traceway.dto.authserver;

/** Where the consent page sends the browser with the answer for the client. */
public record RedirectResponse(String redirectTo) {}
