package com.tracewayapp.traceway.http.binding;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The Go type a decode error names, where it is not the one the Java type suggests ({@code int} for an int, {@code
 * controllers.Name} for a record).
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.RECORD_COMPONENT, ElementType.TYPE})
public @interface GoType {
    String value();
}
