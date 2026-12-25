package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.telemetry.ServiceMap;
import com.tracewayapp.traceway.net.Url;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/** What the attributes of a call say about the other side. */
record ServiceMapTarget(String database, String databaseName, String queueSystem, String queueName, String address, String peer,
        String url) {
    private static final Set<String> LOOPBACK = Set.of("localhost", "127.0.0.1", "::1");

    /** @param system the database or messaging system; empty for a host */
    record Dependency(ServiceMap.Kind kind, String system, String name) {
        String id() {
            return kind.text() + "|" + system + "|" + name;
        }
    }

    /** Empty when nothing names the other side. */
    Optional<Dependency> dependency() {
        if (!queueSystem.isEmpty()) {
            return Optional.of(new Dependency(ServiceMap.Kind.QUEUE, queueSystem, first(queueName, address, queueSystem)));
        }
        if (!database.isEmpty()) {
            // Every service has a localhost of its own.
            String host = LOOPBACK.contains(address) ? first(databaseName, address) : address;
            return Optional.of(new Dependency(ServiceMap.Kind.DATABASE, database, first(host, databaseName, database)));
        }
        String name = first(peer, address, hostOfUrl());
        return name.isEmpty() ? Optional.empty() : Optional.of(new Dependency(ServiceMap.Kind.HOST, "", name));
    }

    private String hostOfUrl() {
        try {
            return Url.parse(url).hostname();
        } catch (Url.ParseException e) {
            return "";
        }
    }

    private static String first(String... values) {
        return Stream.of(values).filter(value -> !value.isEmpty()).findFirst().orElse("");
    }
}
