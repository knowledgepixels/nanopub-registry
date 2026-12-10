package com.knowledgepixels.registry.store;

import io.vertx.ext.web.RoutingContext;

import java.nio.file.Path;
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
    private static volatile Map<String, String> labels = Map.of();
    private static volatile Map<String, StoreFile> files = Map.of();
    private static volatile Map<String, StoreCard> cards = Map.of();

    /**
     * The file a store of a directory is served from, with the size it had when it was taken
     * up: a file of another size is another file.
     */
    public record StoreFile(Path path, long size) {
    }

    /**
     * What the file of a store says about itself in its Dataset Card: the fields a person
     * reads, each null if the card has none. The card is part of the file, and of its content
     * hash, so it is the same wherever the file is served.
     */
    public record StoreCard(String title, String description, String license, String source) {

        /**
         * Whether it says anything.
         */
        public boolean isEmpty() {
            return title == null && description == null && license == null && source == null;
        }

    }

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
        setNamed(stores, Map.of());
    }

    /**
     * Sets the stores of a directory, with the labels of the ones whose name says nothing to
     * a reader: a store served from a file in a folder is named by the hash of the file, and
     * labelled with the name of the file.
     */
    public static void setNamed(Map<String, RegistryStore> stores, Map<String, String> storeLabels) {
        setNamed(stores, storeLabels, Map.of());
    }

    /**
     * Sets the stores of a directory, with their labels and with the files of the ones that
     * are served from a file this registry can read, which it then offers as they are.
     */
    public static void setNamed(Map<String, RegistryStore> stores, Map<String, String> storeLabels, Map<String, StoreFile> storeFiles) {
        setNamed(stores, storeLabels, storeFiles, Map.of());
    }

    /**
     * Sets the stores of a directory, with their labels, files, and what the cards of their
     * files say.
     */
    public static void setNamed(Map<String, RegistryStore> stores, Map<String, String> storeLabels, Map<String, StoreFile> storeFiles,
                                Map<String, StoreCard> storeCards) {
        labels = Map.copyOf(storeLabels);
        files = Map.copyOf(storeFiles);
        cards = Map.copyOf(storeCards);
        named = Collections.unmodifiableMap(new LinkedHashMap<>(stores));
    }

    /**
     * What the card of the file a store of a directory is served from says, or null if it
     * says nothing or this registry has not read it.
     */
    public static StoreCard card(String name) {
        return cards.get(name);
    }

    /**
     * The file a store of a directory is served from, or null if this registry has none for
     * it: a store behind an endpoint that is run elsewhere.
     */
    public static StoreFile file(String name) {
        return files.get(name);
    }

    /**
     * The label of a store of a directory, or null if it has none besides its name.
     */
    public static String label(String name) {
        return labels.get(name);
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
