package com.tracewayapp.traceway.security;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks the annotations that say who may call an endpoint. Every endpoint has one, on its method or on its controller; one on
 * the method replaces the one on the controller. {@link AccessInterceptor} enforces them.
 */
@Target(ElementType.ANNOTATION_TYPE)
@Retention(RetentionPolicy.RUNTIME)
@interface Credential {}
