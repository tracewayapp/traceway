package com.tracewayapp.traceway.web.argument;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The time in the query string that has the name of the parameter, null when it is missing or not an RFC 3339 time. For an
 * endpoint that says itself what is wrong, or does without; a plain {@code Instant} answers 400 {@code Invalid <name>}.
 */
@Target(ElementType.PARAMETER)
@Retention(RetentionPolicy.RUNTIME)
public @interface TimeParam {}
