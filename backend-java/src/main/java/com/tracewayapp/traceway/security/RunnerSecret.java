package com.tracewayapp.traceway.security;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** The secret the operator gave to the remote browser runners. */
@Credential
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
public @interface RunnerSecret {
    /** What a runner calls itself. */
    String NAME_HEADER = "X-Traceway-Runner-Name";
    String VERSION_HEADER = "X-Traceway-Runner-Version";
}
