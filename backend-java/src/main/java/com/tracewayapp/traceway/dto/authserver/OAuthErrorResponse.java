package com.tracewayapp.traceway.dto.authserver;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tracewayapp.traceway.json.OmitEmpty;

/** A refusal of the authorization server, as RFC 6749 section 5.2 writes it. */
public record OAuthErrorResponse(String error, @OmitEmpty @JsonProperty("error_description") String description) {
    public OAuthErrorResponse(String error) {
        this(error, "");
    }
}
