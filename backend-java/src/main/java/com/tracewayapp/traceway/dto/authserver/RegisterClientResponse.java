package com.tracewayapp.traceway.dto.authserver;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tracewayapp.traceway.models.authserver.OauthClient;
import java.util.List;

/** The registered client, which is public: it has no secret. */
public record RegisterClientResponse(
        @JsonProperty("client_id") String clientId,
        @JsonProperty("client_name") String clientName,
        @JsonProperty("redirect_uris") List<String> redirectUris,
        @JsonProperty("grant_types") List<String> grantTypes,
        @JsonProperty("response_types") List<String> responseTypes,
        @JsonProperty("token_endpoint_auth_method") String tokenEndpointAuthMethod,
        @JsonProperty("client_id_issued_at") long clientIdIssuedAt) {

    public static RegisterClientResponse of(OauthClient client) {
        return new RegisterClientResponse(client.id(), client.name(), client.redirectUris(),
                List.of("authorization_code", "refresh_token"), List.of("code"), "none", client.createdAt().getEpochSecond());
    }
}
