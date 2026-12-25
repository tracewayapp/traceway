package com.tracewayapp.traceway.web.argument;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The parameters of an OAuth request as a {@code TokenRequest}: JSON from our own clients, or as RFC 6749 has it a form, in the
 * body or the query string.
 */
@Target(ElementType.PARAMETER)
@Retention(RetentionPolicy.RUNTIME)
public @interface OAuthParameters {
    /** Whether parameters that cannot be read are refused with {@code invalid_request}. Otherwise they count as absent. */
    boolean required() default true;
}
