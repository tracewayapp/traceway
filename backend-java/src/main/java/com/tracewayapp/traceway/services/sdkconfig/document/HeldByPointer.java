package com.tracewayapp.traceway.services.sdkconfig.document;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Go holds lists of the type as {@code []*T}, so a JSON null in one stays null instead of being an empty value. */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
@interface HeldByPointer {}
