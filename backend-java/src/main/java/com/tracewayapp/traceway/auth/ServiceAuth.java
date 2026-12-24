package com.tracewayapp.traceway.auth;

import com.tracewayapp.traceway.http.HttpException;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Handler;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.projects.Project;
import com.tracewayapp.traceway.projects.ProjectCache;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** The non-user credentials: project ingest tokens, upload tokens and the operator health token. */
@Singleton
public final class ServiceAuth {
    private final ProjectCache projectCache;

    @Inject
    ServiceAuth(ProjectCache projectCache) {
        this.projectCache = projectCache;
    }

    /** {@code UseClientAuth}: the project of an ingest token, from the project cache. */
    public void requireIngestToken(Ctx c) throws Exception {
        String header = c.header("Authorization");
        if (!header.startsWith("Bearer ")) {
            throw HttpException.empty(401);
        }
        Project p = projectCache.getByToken(header.substring(7));
        if (p == null) {
            throw HttpException.empty(401);
        }
        c.set(AuthContext.PROJECT, p);
        c.set(AuthContext.PROJECT_ID, p.id());
        Monitoring.setAttribute("project_id", p.id());
        if (p.organizationId() != null) {
            Monitoring.setAttribute("organization_id", p.organizationId());
        }
        c.next();
    }

    /** {@code UseSourceMapAuth}: the project of an upload (source map / symbols) token. */
    public void requireUploadToken(Ctx c) throws Exception {
        String header = c.header("Authorization");
        if (!header.startsWith("Bearer ")) {
            throw HttpException.empty(401);
        }
        Project p = projectCache.getBySourceMapToken(header.substring(7));
        if (p == null) {
            throw HttpException.empty(401);
        }
        c.set(AuthContext.PROJECT, p);
        c.set(AuthContext.PROJECT_ID, p.id());
        c.next();
    }

    /** {@code UseHealthDeepToken}: HEALTH_DEEP_TOKEN as a bearer; unset disables the endpoint. */
    public static Handler useHealthDeepToken(Config cfg) {
        return c -> {
            String token = cfg.healthDeepToken;
            if (token.isEmpty()) {
                c.abortWithStatusJson(401, GoJson.error("The deep health endpoint is disabled: set HEALTH_DEEP_TOKEN"));
                return;
            }
            String header = c.header("Authorization");
            if (!header.startsWith("Bearer ") || !MessageDigest.isEqual(header.substring(7).getBytes(StandardCharsets.UTF_8),
                    token.getBytes(StandardCharsets.UTF_8))) {
                c.abortWithStatusJson(401, GoJson.error("Invalid health token"));
                return;
            }
            c.next();
        };
    }
}
