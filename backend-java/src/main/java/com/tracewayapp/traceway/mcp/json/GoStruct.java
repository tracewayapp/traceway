package com.tracewayapp.traceway.mcp.json;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** The Go type a record stands for, which Go's decoding errors name ({@code mcp.CallToolParamsRaw}). */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface GoStruct {
    String value();
}
