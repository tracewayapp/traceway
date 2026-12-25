package com.tracewayapp.traceway.security;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** A {@link SignedIn} member of the {@code organizationId} in the path. */
@SignedIn
@Credential
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
public @interface OrganizationAccess {
    /** Refuses everybody but owners and admins. */
    boolean admin() default false;
}
