package com.knowledgepixels.registry;

import com.knowledgepixels.registry.utils.TestUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * How many read requests a store may be serving at a time.
 */
class ReadLoadTest {

    @AfterEach
    void resetEnv() {
        TestUtils.setupFakeEnv().reset();
    }

    @Test
    void aStoreServesNoMoreRequestsThanItMay() {
        ReadLoad load = new ReadLoad(2, 0);
        assertTrue(load.enter("a", false));
        assertTrue(load.enter("a", false));
        assertFalse(load.enter("a", false), "the third at a time is refused");
        assertEquals(2, load.requests("a"), "a refused request is not counted");

        load.leave("a", false);
        assertTrue(load.enter("a", false), "served again once one is done");
    }

    @Test
    void theLimitIsOfEachStoreAlone() {
        ReadLoad load = new ReadLoad(1, 0);
        assertTrue(load.enter("a", false));
        assertFalse(load.enter("a", false));
        assertTrue(load.enter("b", false), "another store is not held up");
        assertTrue(load.enter(ReadLoad.ROOT, false));
    }

    /**
     * Listings are the requests that take minutes. With fewer of them than requests at a
     * time, a single nanopub of the store can be fetched while they are under way.
     */
    @Test
    void listingsLeaveRoomForOtherRequests() {
        ReadLoad load = new ReadLoad(3, 1);
        assertTrue(load.enter("a", true));
        assertFalse(load.enter("a", true), "the second listing at a time is refused");
        assertTrue(load.enter("a", false), "a request that is no listing is served");
        assertTrue(load.enter("a", false));
        assertFalse(load.enter("a", false), "the limit on requests counts the listing too");
        assertEquals(3, load.requests("a"));
        assertEquals(1, load.listings("a"));

        load.leave("a", true);
        assertEquals(0, load.listings("a"));
        assertTrue(load.enter("a", true), "a listing again once the first is done");
    }

    @Test
    void zeroIsNoLimit() {
        ReadLoad load = new ReadLoad(0, 0);
        for (int i = 0; i < 1000; i++) {
            assertTrue(load.enter("a", i % 2 == 0));
        }
        assertEquals(1000, load.requests("a"));
        assertEquals(500, load.listings("a"));
    }

    @Test
    void aStoreThatServesNothingIsForgotten() {
        ReadLoad load = new ReadLoad(2, 1);
        assertTrue(load.enter("a", true));
        load.leave("a", true);
        assertEquals(0, load.requests("a"));
        assertEquals(0, load.listings("a"));
        load.leave("a", true);
        assertEquals(0, load.requests("a"), "counting out once too often does no harm");
        assertTrue(load.enter("a", true));
        assertFalse(load.enter("a", true));
    }

    /**
     * A registry on its own has one store, and no other to keep its threads free for. Its
     * listings leave half of the threads to everything else all the same: a listing of all
     * its nanopubs holds a thread for as long as its client takes to read it.
     */
    @Test
    void aRegistryLimitsOnlyItsListingsByDefault() {
        TestUtils.setupFakeEnv().build();
        ReadLoad registry = ReadLoad.fromEnvironment(false);
        assertEquals(0, registry.maxRequests());
        assertEquals(ReadLoad.DEFAULT_THREADS / 2, registry.maxListings());
        for (int i = 0; i < registry.maxListings(); i++) {
            assertTrue(registry.enter(ReadLoad.ROOT, true));
        }
        assertFalse(registry.enter(ReadLoad.ROOT, true), "a listing above the limit is refused");
        for (int i = 0; i < 1000; i++) {
            assertTrue(registry.enter(ReadLoad.ROOT, false), "anything else is not");
        }
    }

    @Test
    void theListingsOfARegistryFollowTheNumberOfThreads() {
        TestUtils.setupFakeEnv().addVariable(ReadLoad.THREADS_ENV, "32").build();
        assertEquals(16, ReadLoad.fromEnvironment(false).maxListings());
        assertEquals(ReadLoad.DEFAULT_DIRECTORY_LISTINGS, ReadLoad.fromEnvironment(true).maxListings(), "not those of a directory's stores");

        assertEquals(1, ReadLoad.registryListings(3));
        assertEquals(1, ReadLoad.registryListings(1), "never none: 0 would be no limit");

        TestUtils.setupFakeEnv().addVariable(ReadLoad.LISTINGS_ENV, "0").build();
        assertEquals(0, ReadLoad.fromEnvironment(false).maxListings(), "switched off by 0");
    }

    @Test
    void aDirectoryLimitsTheRequestsOfEachStoreByDefault() {
        TestUtils.setupFakeEnv().build();

        ReadLoad directory = ReadLoad.fromEnvironment(true);
        assertEquals(ReadLoad.DEFAULT_DIRECTORY_REQUESTS, directory.maxRequests());
        assertEquals(ReadLoad.DEFAULT_DIRECTORY_LISTINGS, directory.maxListings());
        assertTrue(3 * directory.maxRequests() < ReadLoad.threads(),
                "three stores that have stopped answering leave threads for the rest");
        assertEquals(ReadLoad.DEFAULT_THREADS, ReadLoad.threads());
    }

    @Test
    void theLimitsAreSetByTheEnvironment() {
        TestUtils.setupFakeEnv()
                .addVariable(ReadLoad.REQUESTS_ENV, "9")
                .addVariable(ReadLoad.LISTINGS_ENV, " 4 ")
                .addVariable(ReadLoad.THREADS_ENV, "32")
                .build();
        for (boolean directory : new boolean[]{true, false}) {
            ReadLoad load = ReadLoad.fromEnvironment(directory);
            assertEquals(9, load.maxRequests());
            assertEquals(4, load.maxListings());
        }
        assertEquals(32, ReadLoad.threads());
    }

    @Test
    void aValueThatIsNoNumberLeavesTheDefault() {
        TestUtils.setupFakeEnv()
                .addVariable(ReadLoad.REQUESTS_ENV, "many")
                .addVariable(ReadLoad.THREADS_ENV, "0")
                .build();
        assertEquals(ReadLoad.DEFAULT_DIRECTORY_REQUESTS, ReadLoad.fromEnvironment(true).maxRequests());
        assertEquals(1, ReadLoad.threads(), "never without a thread");
    }

}
