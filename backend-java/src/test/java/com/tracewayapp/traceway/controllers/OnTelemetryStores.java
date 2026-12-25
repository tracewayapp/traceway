package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.config.Storage;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Runs a test class on SQLite, on DuckDB and, with a server at {@code TEST_CLICKHOUSE_URL}, on ClickHouse; its constructor
 * takes the {@link Storage}.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@ParameterizedClass(name = "{0}")
@MethodSource("com.tracewayapp.traceway.controllers.OnTelemetryStores$Stores#all")
public @interface OnTelemetryStores {
    final class Stores {
        private Stores() {}

        static Stream<Storage> all() {
            return Stream.of(Storage.values())
                    .filter(storage -> storage != Storage.PGCH || System.getenv("TEST_CLICKHOUSE_URL") != null);
        }
    }
}
