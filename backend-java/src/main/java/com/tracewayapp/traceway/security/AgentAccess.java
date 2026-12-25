package com.tracewayapp.traceway.security;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Opens an endpoint to agent credentials: personal access tokens, the CLI and MCP clients. Without it they are refused, so a new
 * endpoint is never exposed to them by accident.
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface AgentAccess {
    /**
     * The endpoint changes something: an agent needs the write scope, a {@code ?projectId=} whose organization allows agents to
     * write, and is recorded. An organization in the path is compared when its variable is called {@code organizationId}.
     */
    boolean write() default false;
}
