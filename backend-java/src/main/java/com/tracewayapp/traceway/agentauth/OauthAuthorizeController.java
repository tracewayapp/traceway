package com.tracewayapp.traceway.agentauth;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tracewayapp.traceway.accounts.OrganizationRepository;
import com.tracewayapp.traceway.accounts.UserRepository;
import com.tracewayapp.traceway.agentauth.OauthClientRepository.OauthClient;
import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.HttpException;
import com.tracewayapp.traceway.http.binding.Binder;
import com.tracewayapp.traceway.json.GoJson;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.util.List;

/** {@code oauth_authorize.controller.go}: client registration and the consent page's calls. */
@Singleton
final class OauthAuthorizeController {
    private final AuthorizationFlow authorizationFlow;
    private final OauthClientRepository oauthClientRepository;
    private final UserRepository userRepository;
    private final OrganizationRepository organizationRepository;
    private final Issuer issuer;
    private final Db db;

    @Inject
    OauthAuthorizeController(AuthorizationFlow authorizationFlow, OauthClientRepository oauthClientRepository,
            UserRepository userRepository, OrganizationRepository organizationRepository, Issuer issuer, Db db) {
        this.authorizationFlow = authorizationFlow;
        this.oauthClientRepository = oauthClientRepository;
        this.userRepository = userRepository;
        this.organizationRepository = organizationRepository;
        this.issuer = issuer;
        this.db = db;
    }

    record RegisterRequest(@JsonProperty("client_name") String clientName,
                           @JsonProperty("redirect_uris") List<String> redirectUris) {}

    /** {@code models.RegisterClientResponse}. */
    record RegisterResponse(@JsonProperty("client_id") String clientId,
                            @JsonProperty("client_name") String clientName,
                            @JsonProperty("redirect_uris") List<String> redirectUris,
                            @JsonProperty("grant_types") List<String> grantTypes,
                            @JsonProperty("response_types") List<String> responseTypes,
                            @JsonProperty("token_endpoint_auth_method") String tokenEndpointAuthMethod,
                            @JsonProperty("client_id_issued_at") long clientIdIssuedAt) {}

    record DenyRequest(@JsonProperty("client_id") String clientId, @JsonProperty("redirect_uri") String redirectUri, String state) {}

    record ClientLookupResponse(String clientName, Grantee grantee) {}

    record RedirectResponse(String redirectTo) {}

    void register(Ctx c) {
        DeviceAuthController.forbidCaching(c);
        try {
            RegisterRequest req = c.bindJson(RegisterRequest.class);
            OauthClient client = authorizationFlow.register(Db.tx(c), req.clientName(), req.redirectUris());
            c.json(201, new RegisterResponse(client.id(), client.name(), client.redirectUris(),
                    List.of("authorization_code", "refresh_token"), List.of("code"), "none", client.createdAt().getEpochSecond()));
        } catch (Binder.BindException e) {
            c.json(400, metadataError("body must be a JSON object with client_name and redirect_uris"));
        } catch (OAuthError e) {
            c.json(400, metadataError(e.getMessage()));
        }
    }

    private static Object metadataError(String description) {
        return GoJson.h("error", OAuthError.INVALID_CLIENT_METADATA, "error_description", description);
    }

    void lookup(Ctx c) {
        String clientId = c.query("client_id");
        if (clientId.isEmpty()) {
            throw HttpException.badRequest("client_id is required");
        }
        OauthClient client = db.main().withHandle(h -> oauthClientRepository.findById(h, clientId)).orElse(null);
        if (client == null) {
            throw HttpException.notFound("not_found");
        }
        c.json(200, new ClientLookupResponse(client.name(), Grantee.of(userRepository, organizationRepository, db, AuthContext
                .userId(c))));
    }

    void approve(Ctx c) {
        try {
            var req = c.bindJson(AuthorizationFlow.ApproveRequest.class);
            c.json(200, new RedirectResponse(authorizationFlow.approve(Db.tx(c), AuthContext.userId(c), req, issuer.baseUrl(c))));
        } catch (Binder.BindException e) {
            c.json(400, GoJson.error(OAuthError.INVALID_REQUEST));
        } catch (OAuthError e) {
            DeviceAuthController.refuse(c, e);
        }
    }

    void deny(Ctx c) {
        try {
            DenyRequest req = c.bindJson(DenyRequest.class);
            String redirectTo = db.main().withHandle(h -> authorizationFlow.deny(h, req.clientId(), req.redirectUri(), req
                    .state()));
            c.json(200, new RedirectResponse(redirectTo));
        } catch (Binder.BindException e) {
            c.json(400, GoJson.error(OAuthError.INVALID_REQUEST));
        } catch (OAuthError e) {
            DeviceAuthController.refuse(c, e);
        }
    }
}
