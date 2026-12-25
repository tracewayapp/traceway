package com.tracewayapp.traceway.security;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** A {@link SignedIn} member of the organization that owns the project named by the path or by {@code ?projectId=}. */
@SignedIn
@Credential
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
public @interface ProjectAccess {
    /** Refuses members whose role in the project is read-only. */
    boolean write() default false;
}
