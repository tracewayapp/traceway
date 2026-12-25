package com.tracewayapp.traceway.web.argument;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** The id in the path that has the name of the parameter. One that cannot be an id answers 400 {@code Invalid <value>}. */
@Target(ElementType.PARAMETER)
@Retention(RetentionPolicy.RUNTIME)
public @interface PathId {
    /** What the id is called to the client, such as {@code SLO id}. */
    String value();

    /** The smallest number that can be an id. */
    int min() default Integer.MIN_VALUE;
}
