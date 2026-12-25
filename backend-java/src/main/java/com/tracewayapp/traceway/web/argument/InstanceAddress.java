package com.tracewayapp.traceway.web.argument;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** The URL that SDKs, upload tools and the CLI reach this server at, as a {@code String} without a slash at the end. */
@Target(ElementType.PARAMETER)
@Retention(RetentionPolicy.RUNTIME)
public @interface InstanceAddress {}
