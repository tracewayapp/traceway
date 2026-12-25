package com.tracewayapp.traceway.config;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

/** Matches the databases the server was started with. */
abstract class OnStorage implements Condition {
    static final class Embedded extends OnStorage {
        @Override
        boolean matches(Storage storage) {
            return storage != Storage.PGCH;
        }
    }

    static final class Sqlite extends OnStorage {
        @Override
        boolean matches(Storage storage) {
            return storage == Storage.SQLITE;
        }
    }

    static final class DuckDb extends OnStorage {
        @Override
        boolean matches(Storage storage) {
            return storage == Storage.DUCKDB;
        }
    }

    static final class ClickHouse extends OnStorage {
        @Override
        boolean matches(Storage storage) {
            return storage == Storage.PGCH;
        }
    }

    abstract boolean matches(Storage storage);

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        return matches(context.getEnvironment().getProperty(Storage.PROPERTY, Storage.class, Storage.SQLITE));
    }
}
