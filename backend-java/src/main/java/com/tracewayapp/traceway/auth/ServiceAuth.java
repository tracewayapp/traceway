package com.tracewayapp.traceway.auth;

import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.http.Handler;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.projects.Project;
import com.tracewayapp.traceway.projects.ProjectCache;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** The non-user credentials: project ingest tokens, upload tokens and the operator health token. */
public final class ServiceAuth {
    private ServiceAuth() {}

    /** {@code UseClientAuth}: the project of an ingest token, from the project cache. */
    public static void requireIngestToken(Ctx c) throws Exception {
        String header = c.header("Authorization");
        if (!header.startsWith("Bearer ")) {
            c.abortWithStatus(401);
            return;
        }
        Project p = ProjectCache.getByToken(header.substring(7));
        if (p == null) {
            c.abortWithStatus(401);
            return;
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
    public static void requireUploadToken(Ctx c) throws Exception {
        String header = c.header("Authorization");
        if (!header.startsWith("Bearer ")) {
            c.abortWithStatus(401);
            return;
        }
        Project p = ProjectCache.getBySourceMapToken(header.substring(7));
        if (p == null) {
            c.abortWithStatus(401);
            return;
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
