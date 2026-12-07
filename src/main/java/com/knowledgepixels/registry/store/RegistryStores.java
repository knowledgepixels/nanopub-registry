package com.knowledgepixels.registry.store;

import io.vertx.ext.web.RoutingContext;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Holds the {@link RegistryStore}s the running registry serves from. {@code MainVerticle}
 * sets them at startup.
 *
 * <p>
 * A registry serves from one store: the MongoDB store, or in read-only mode a registry file
 * behind a SPARQL endpoint. Until one is set, and in tests that do not set one, it is the
 * MongoDB store, which resolves its client through {@code RegistryDB} on every use.
 *
 * <p>
 * A <em>directory</em> serves several read-only stores side by side, each a registry of its
 * own under the path {@code /r/<name>/}. The router puts the name of the store a request is
 * for into the routing context, and the pages take their store from there
 * ({@link #forRequest}).
 */
public final class RegistryStores {

    /**
     * The key under which the router puts the name of the store a request is for.
     */
    public static final String CONTEXT_STORE = "registry.store";

    private static volatile RegistryStore store = new MongoRegistryStore();
    private static volatile Map<String, RegistryStore> named = Map.of();

    private RegistryStores() {
    }

    /**
     * The store of a registry that serves from one.
     */
    public static RegistryStore get() {
        return store;
    }

    public static void set(RegistryStore s) {
        store = s;
    }

    /**
     * Sets the stores of a directory, by name, in the order they are listed in.
     */
    public static void setNamed(Map<String, RegistryStore> stores) {
        named = Collections.unmodifiableMap(new LinkedHashMap<>(stores));
    }

    /**
     * The stores of a directory, by name; empty for a registry that serves from one store.
     */
    public static Map<String, RegistryStore> named() {
        return named;
    }

    /**
     * The store a request is for: the one of a directory that the router named, or else the
     * one store.
     */
    public static RegistryStore forRequest(RoutingContext context) {
        String name = context.get(CONTEXT_STORE);
        RegistryStore s = name == null ? null : named.get(name);
        return s == null ? store : s;
    }

    /**
     * The path a request's store is served under: {@code /r/<name>} for a store of a
     * directory, and nothing for the one store, which is served at the root.
     */
    public static String basePath(RoutingContext context) {
        String name = context.get(CONTEXT_STORE);
        return name == null ? "" : "/r/" + name;
    }

    /**
     * Closes every store.
     */
    public static void closeAll() {
        store.close();
        for (RegistryStore s : named.values()) {
            s.close();
        }
    }

}
