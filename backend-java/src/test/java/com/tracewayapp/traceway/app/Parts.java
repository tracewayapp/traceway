package com.tracewayapp.traceway.app;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.ingest.IngestSlots;
import com.tracewayapp.traceway.storage.ObjectStore;
import dagger.Binds;
import dagger.Component;
import jakarta.inject.Inject;
import jakarta.inject.Provider;

import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * Parts of the server for a test, wired by the bindings of the server itself. In contrast to the component Dagger generates it
 * gives out every part, whatever its package, and a test can put its own in place of one.
 */
public final class Parts {
    private final Map<Class<?>, Object> made = new HashMap<>();
    private final Map<Class<?>, Method> bindings = new HashMap<>();

    private Parts(Class<?> component) {
        for (Class<?> module : component.getAnnotation(Component.class).modules()) {
            Arrays.stream(module.getDeclaredMethods()).filter(method -> method.getAnnotations().length > 0)
                    .forEach(method -> bindings.put(method.getReturnType(), method));
        }
    }

    public static Parts of(Config config, Db db) {
        return new Parts(config.storage == Storage.PGCH ? ClickHouseServer.class : EmbeddedServer.class)
                .with(Config.class, config).with(Db.class, db).with(IngestSlots.class, IngestSlots.DEFAULT);
    }

    /** With the default settings. */
    public static Parts of(Db db) {
        return of(new Config(db.storage(), _ -> ""), db);
    }

    /** Uses this one, which has to come before anything asked for the part it stands in for. */
    public <T> Parts with(Class<T> type, T part) {
        if (made.putIfAbsent(type, part) != null) {
            throw new IllegalStateException(type + " is in use already");
        }
        return this;
    }

    public Db db() {
        return get(Db.class);
    }

    public <T> T get(Class<T> type) {
        Object part = made.get(type);
        if (part == null) {
            part = make(type);
            made.put(type, part);
        }
        return type.cast(part);
    }

    private Object make(Class<?> type) {
        Method binding = bindings.get(type);
        if (binding != null) {
            return binding.isAnnotationPresent(Binds.class) ? get(binding.getParameterTypes()[0]) : call(binding);
        }
        if (type == ObjectStore.class) {
            return ObjectStore.open(get(Config.class));
        }
        return call(Arrays.stream(type.getDeclaredConstructors()).filter(maker -> maker.isAnnotationPresent(Inject.class)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException(type + " is not a part of this server")));
    }

    private Object call(Executable maker) {
        Object[] arguments = Arrays.stream(maker.getGenericParameterTypes()).map(this::argument).toArray();
        maker.setAccessible(true);
        try {
            return maker instanceof Method method ? method.invoke(null, arguments) : ((Constructor<?>) maker).newInstance(arguments);
        } catch (InvocationTargetException e) {
            throw new IllegalStateException(maker + " failed", e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private Object argument(Type type) {
        if (type instanceof ParameterizedType generic && generic.getRawType() == Provider.class) {
            Class<?> provided = (Class<?>) generic.getActualTypeArguments()[0];
            return (Provider<Object>) () -> get(provided);
        }
        return get((Class<?>) type);
    }
}
