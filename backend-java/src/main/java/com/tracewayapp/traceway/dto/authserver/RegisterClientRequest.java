package com.tracewayapp.traceway.dto.authserver;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import org.jspecify.annotations.Nullable;

public record RegisterClientRequest(
        @JsonProperty("client_name") String clientName,
        @JsonProperty("redirect_uris") @Nullable List<@Nullable String> redirectUris) {}
