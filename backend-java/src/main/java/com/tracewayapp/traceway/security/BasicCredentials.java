package com.tracewayapp.traceway.security;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Takes the token of the user also as the password of Basic credentials, whatever their user name: the data sources of Grafana
 * and most Prometheus clients can send nothing else. For a controller whose endpoints are {@link SignedIn}.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
public @interface BasicCredentials {}
