package com.knowledgepixels.registry;

import java.util.HashMap;
import java.util.Map;

/**
 * The read requests that are being served, by store, and how many of them a store may have at
 * a time.
 * <p>
 * Read requests are served by a fixed number of threads ({@link #THREADS_ENV}). A request to
 * a store holds one of them for as long as the store takes to answer, and a full listing of a
 * large store takes minutes. Without a limit, a few such listings, or one store that has
 * stopped answering, hold all the threads, and nothing else is served: not the other stores of
 * a directory, and not the directory's own page.
 * <p>
 * So a store is given a part of the threads ({@link #REQUESTS_ENV}), and its listings a part
 * of that ({@link #LISTINGS_ENV}), so that a single nanopub of a store can still be fetched
 * while listings of it are under way. A request above a limit is refused at once, with a 503,
 * and not queued: the client is told in milliseconds and can ask another registry.
 * <p>
 * A registry on its own has one store, and so no limit on its requests unless one is set. Its
 * listings are by default given half of the threads ({@link #registryListings}): a listing
 * of all its nanopubs takes a thread for as long as the client takes to read it, and with no
 * limit, as many of them as there are threads keep every single nanopub from being fetched.
 */
final class ReadLoad {

    /**
     * The number of threads that serve read requests.
     */
    static final String THREADS_ENV = "REGISTRY_READ_THREADS";

    /**
     * The number of read requests a store may be serving at a time; 0 for no limit.
     */
    static final String REQUESTS_ENV = "REGISTRY_READ_MAX_PER_STORE";

    /**
     * The number of listings a store may be serving at a time; 0 for no limit.
     */
    static final String LISTINGS_ENV = "REGISTRY_READ_MAX_LISTINGS_PER_STORE";

    static final int DEFAULT_THREADS = 20;
    static final int DEFAULT_DIRECTORY_REQUESTS = 6;
    static final int DEFAULT_DIRECTORY_LISTINGS = 3;

    /**
     * The name under which the one store of a registry at the root is counted.
     */
    static final String ROOT = "";

    /**
     * A store that could not be asked, as it is serving as many requests as it may.
     */
    static final class Busy extends Exception {

        private final String store;

        Busy(String store) {
            super("store '" + store + "' is serving as many requests as it may at a time", null, false, false);
            this.store = store;
        }

        String store() {
            return store;
        }
    }

    private final int maxRequests;
    private final int maxListings;

    /**
     * By store, the requests in flight and how many of them are listings.
     */
    private final Map<String, int[]> inFlight = new HashMap<>();

    /**
     * @param maxRequests the requests a store may be serving at a time; 0 for no limit
     * @param maxListings the listings a store may be serving at a time; 0 for no limit
     */
    ReadLoad(int maxRequests, int maxListings) {
        this.maxRequests = Math.max(0, maxRequests);
        this.maxListings = Math.max(0, maxListings);
    }

    /**
     * The limits as the environment sets them.
     *
     * @param directory whether this is a directory of stores, which has limits by default
     */
    static ReadLoad fromEnvironment(boolean directory) {
        return new ReadLoad(
                envInt(REQUESTS_ENV, directory ? DEFAULT_DIRECTORY_REQUESTS : 0),
                envInt(LISTINGS_ENV, directory ? DEFAULT_DIRECTORY_LISTINGS : registryListings(threads())));
    }

    /**
     * The listings a registry on its own may be serving at a time by default: half of the
     * threads that serve read requests, so that the other half is there for everything else.
     *
     * @param threads the number of threads that serve read requests
     */
    static int registryListings(int threads) {
        return Math.max(1, threads / 2);
    }

    /**
     * The number of threads that serve read requests, as the environment sets it.
     */
    static int threads() {
        return Math.max(1, envInt(THREADS_ENV, DEFAULT_THREADS));
    }

    private static int envInt(String name, int defaultValue) {
        String value = Utils.getEnv(name, "");
        if (value.isBlank()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException ex) {
            return defaultValue;
        }
    }

    /**
     * Counts a request in, unless its store is serving as many as it may.
     *
     * @param store   the name of the store, {@link #ROOT} for the store of a registry
     * @param listing whether the request is for a listing
     * @return whether it may be served; if so, {@link #leave} has to follow
     */
    synchronized boolean enter(String store, boolean listing) {
        int[] counts = inFlight.get(store);
        int requests = counts == null ? 0 : counts[0];
        int listings = counts == null ? 0 : counts[1];
        if (maxRequests > 0 && requests >= maxRequests) {
            return false;
        }
        if (listing && maxListings > 0 && listings >= maxListings) {
            return false;
        }
        if (counts == null) {
            counts = new int[2];
            inFlight.put(store, counts);
        }
        counts[0]++;
        if (listing) {
            counts[1]++;
        }
        return true;
    }

    /**
     * Counts out a request that {@link #enter} has counted in.
     */
    synchronized void leave(String store, boolean listing) {
        int[] counts = inFlight.get(store);
        if (counts == null) {
            return;
        }
        counts[0]--;
        if (listing) {
            counts[1]--;
        }
        if (counts[0] <= 0) {
            inFlight.remove(store);
        }
    }

    /**
     * The requests a store is serving now.
     */
    synchronized int requests(String store) {
        int[] counts = inFlight.get(store);
        return counts == null ? 0 : counts[0];
    }

    /**
     * The listings a store is serving now.
     */
    synchronized int listings(String store) {
        int[] counts = inFlight.get(store);
        return counts == null ? 0 : counts[1];
    }

    int maxRequests() {
        return maxRequests;
    }

    int maxListings() {
        return maxListings;
    }

}
