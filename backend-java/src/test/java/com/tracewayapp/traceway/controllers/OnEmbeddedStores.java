package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.config.Storage;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.EnumSource;

/** Runs a test class on SQLite and on DuckDB; its constructor takes the {@link Storage}. */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@ParameterizedClass(name = "{0}")
@EnumSource(value = Storage.class, names = {"SQLITE", "DUCKDB"})
public @interface OnEmbeddedStores {}
