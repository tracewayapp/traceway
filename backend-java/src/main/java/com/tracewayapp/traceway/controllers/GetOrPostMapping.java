package com.tracewayapp.traceway.controllers;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.springframework.core.annotation.AliasFor;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;

/** For reads that also come as a POST, whose form has room for a query that is too long for a URL. */
@RequestMapping(method = {RequestMethod.GET, RequestMethod.POST})
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@interface GetOrPostMapping {
    /** The path. */
    @AliasFor(annotation = RequestMapping.class, attribute = "path")
    String[] value();
}
