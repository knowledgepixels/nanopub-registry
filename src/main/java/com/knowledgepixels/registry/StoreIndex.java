package com.knowledgepixels.registry;

import com.knowledgepixels.registry.store.CloseableIterator;
import com.knowledgepixels.registry.store.RegistryReader;
import com.knowledgepixels.registry.store.RegistryStore;
import com.knowledgepixels.registry.store.RegistryStores;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tells which store of a directory holds a nanopub, for requests to the directory itself
 * ({@code /np/<artifact code>} at its root).
 *
 * <p>
 * Asking every store costs a query each, for every nanopub that none of them holds. So per
 * store the first 64 bits of each of its artifact codes are kept in memory, sorted, at 8
 * bytes per nanopub. A store whose index does not have the bits of a code does not hold it.
 * One that has them is asked, as other codes start with the same bits, if rarely. A store
 * whose index is not built yet, or could not be built, is asked every time.
 */
public final class StoreIndex {

    private StoreIndex() {
    }

    private static final Logger logger = LoggerFactory.getLogger(StoreIndex.class);

    private static final Map<String, long[]> indexes = new ConcurrentHashMap<>();

    /**
     * Forgets all indexes. For tests.
     */
    static void clear() {
        indexes.clear();
    }

    /**
     * Forgets the index of a store that is not served any more, or whose file changed.
     */
    static void forget(String storeName) {
        indexes.remove(storeName);
    }

    /**
     * Whether the index of a store is built.
     */
    static boolean isBuilt(String storeName) {
        return indexes.containsKey(storeName);
    }

    /**
     * Builds the indexes of the stores that have none yet. A store that cannot be read now is
     * left without one, to be tried again by the next call.
     */
    static void buildMissing() {
        for (Map.Entry<String, RegistryStore> store : RegistryStores.named().entrySet()) {
            if (indexes.containsKey(store.getKey())) {
                continue;
            }
            try {
                long[] index = build(store.getValue());
                indexes.put(store.getKey(), index);
                logger.info("Indexed the {} nanopub(s) of store {}", index.length, store.getKey());
            } catch (RuntimeException ex) {
                logger.warn("Could not index store {}: {}; it is asked for every nanopub until it can be", store.getKey(), ex.getMessage());
            }
        }
    }

    private static long[] build(RegistryStore store) {
        long[] bits = new long[1024];
        int n = 0;
        try (RegistryReader reader = store.reader(); CloseableIterator<String> ids = reader.nanopubIdsByIdAsc("")) {
            while (ids.hasNext()) {
                Long b = bits(ids.next());
                if (b == null) {
                    continue;
                }
                if (n == bits.length) {
                    bits = Arrays.copyOf(bits, n * 2);
                }
                bits[n++] = b;
            }
        }
        bits = Arrays.copyOf(bits, n);
        Arrays.sort(bits);
        return bits;
    }

    /**
     * The first 64 bits of the hash in an artifact code, or null if it is not the artifact
     * code of a nanopub.
     */
    static Long bits(String artifactCode) {
        if (artifactCode == null || !artifactCode.matches("RA[A-Za-z0-9_\\-]{43}")) {
            return null;
        }
        byte[] hash = Base64.getUrlDecoder().decode(artifactCode.substring(2));
        long b = 0;
        for (int i = 0; i < 8; i++) {
            b = (b << 8) | (hash[i] & 0xff);
        }
        return b;
    }

    /**
     * The name of a store that holds the nanopub, or null if none does. Of several that hold
     * it, the one listed first.
     */
    public static String find(String artifactCode) {
        try {
            return find(artifactCode, null);
        } catch (ReadLoad.Busy ex) {
            throw new IllegalStateException(ex);  // not thrown without limits
        }
    }

    /**
     * As {@link #find(String)}, with each question to a store counted as one of the requests
     * the store is serving, and not asked if those are as many as it may serve at a time.
     *
     * @param load the requests that are being served and the limits on them, or null for none
     * @throws ReadLoad.Busy if no store that could be asked holds the nanopub, and a store
     *                       that may hold it could not be asked
     */
    static String find(String artifactCode, ReadLoad load) throws ReadLoad.Busy {
        Long b = bits(artifactCode);
        if (b == null) {
            return null;
        }
        String busy = null;
        for (Map.Entry<String, RegistryStore> store : RegistryStores.named().entrySet()) {
            long[] index = indexes.get(store.getKey());
            if (index != null && Arrays.binarySearch(index, b) < 0) {
                continue;
            }
            if (load != null && !load.enter(store.getKey(), false)) {
                if (busy == null) {
                    busy = store.getKey();
                }
                continue;
            }
            try (RegistryReader reader = store.getValue().reader()) {
                if (reader.hasNanopub(artifactCode)) {
                    return store.getKey();
                }
            } catch (RuntimeException ex) {
                logger.warn("Store {} could not be asked for nanopub {}: {}", store.getKey(), artifactCode, ex.getMessage());
            } finally {
                if (load != null) {
                    load.leave(store.getKey(), false);
                }
            }
        }
        if (busy != null) {
            throw new ReadLoad.Busy(busy);
        }
        return null;
    }

}
