package com.knowledgepixels.registry;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The read-only mode switch. A read-only registry serves from static registry files through
 * SPARQL endpoints instead of MongoDB. It accepts no nanopubs, runs no tasks and syncs with
 * no peers. There are two forms of it:
 *
 * <ul>
 *   <li>With {@code REGISTRY_READ_ONLY_SPARQL_URL} set, it serves one file, at the root, as a
 *       registry like any other.</li>
 *   <li>With {@code REGISTRY_READ_ONLY_STORES} set, or {@code REGISTRY_READ_ONLY_STORE_DIR}
 *       (see {@link StoreFolder}) or {@code REGISTRY_READ_ONLY_STORE_COPY_DIR} (see
 *       {@link StoreCopies}), it is a <em>directory</em>: it serves several files, each
 *       as a registry of its own under {@code /r/<name>/}, and at the root lists them and
 *       answers for single nanopubs from whichever of them holds one.</li>
 * </ul>
 */
public final class ReadOnlyMode {

    private ReadOnlyMode() {
    }

    public static final String ENV = "REGISTRY_READ_ONLY_SPARQL_URL";

    /**
     * The stores of a directory: {@code name=sparqlUrl} pairs separated by whitespace.
     */
    public static final String STORES_ENV = "REGISTRY_READ_ONLY_STORES";

    /**
     * What a store of a directory may be called. The name is part of its URL.
     */
    public static final Pattern STORE_NAME = Pattern.compile("[a-z0-9][a-z0-9-]{0,62}");

    public static boolean isEnabled() {
        String url = sparqlUrl();
        return (url != null && !url.isBlank()) || isDirectory();
    }

    /**
     * Whether this registry is a directory of stores.
     */
    public static boolean isDirectory() {
        String stores = Utils.getEnv(STORES_ENV, null);
        return (stores != null && !stores.isBlank()) || !StoreFolder.configuredDirs().isEmpty();
    }

    /**
     * The SPARQL endpoint URL of the one file, or null when there is none.
     */
    public static String sparqlUrl() {
        return Utils.getEnv(ENV, null);
    }

    /**
     * The stores of a directory with their SPARQL endpoint URLs, by name, in the order given.
     *
     * @throws IllegalArgumentException if the setting is not made of {@code name=url} pairs
     *                                  with names matching {@link #STORE_NAME}, or names a
     *                                  store twice
     */
    public static Map<String, String> storeUrls() {
        Map<String, String> stores = new LinkedHashMap<>();
        String setting = Utils.getEnv(STORES_ENV, null);
        if (setting == null || setting.isBlank()) {
            return stores;
        }
        for (String pair : setting.trim().split("\\s+")) {
            int eq = pair.indexOf('=');
            String name = eq < 0 ? "" : pair.substring(0, eq);
            String url = eq < 0 ? "" : pair.substring(eq + 1);
            if (!STORE_NAME.matcher(name).matches() || url.isBlank()) {
                throw new IllegalArgumentException(STORES_ENV + ": '" + pair + "' is not a name=url pair with a name of lower-case letters, digits and hyphens");
            }
            if (stores.put(name, url) != null) {
                throw new IllegalArgumentException(STORES_ENV + ": the store '" + name + "' is given twice");
            }
        }
        return stores;
    }

}
