package com.tracewayapp.traceway.db;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The repository registry: each module registers the implementation of its repository interfaces for the running
 * storage combination in {@code Module.init}, and code reaches them through the interface
 * ({@code Repositories.get(ProjectRepository.class)}, usually wrapped as {@code ProjectRepository.get()}).
 * This is the Java form of Go's tag-guarded facades ({@code transactional.ProjectRepository}).
 */
public final class Repositories {
    private Repositories() {}

    private static final Map<Class<?>, Object> REGISTRY = new ConcurrentHashMap<>();

    public static <T> void register(Class<T> type, T implementation) {
        REGISTRY.put(type, implementation);
    }

    public static <T> T get(Class<T> type) {
        Object impl = REGISTRY.get(type);
        if (impl == null) {
            throw new IllegalStateException("no " + type.getSimpleName() + " registered for this storage combination");
        }
        return type.cast(impl);
    }

    public static boolean has(Class<?> type) {
        return REGISTRY.containsKey(type);
    }
}
