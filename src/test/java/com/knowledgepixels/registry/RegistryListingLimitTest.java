package com.knowledgepixels.registry;

import com.knowledgepixels.registry.store.MongoRegistryStore;
import com.knowledgepixels.registry.store.RegistryReader;
import com.knowledgepixels.registry.store.RegistryStore;
import com.knowledgepixels.registry.store.RegistryStores;
import com.knowledgepixels.registry.store.SparqlRegistryStore;
import com.knowledgepixels.registry.utils.TestUtils;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.ext.web.Router;
import net.trustyuri.TrustyUriUtils;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.nanopub.Nanopub;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.knowledgepixels.registry.utils.ReadOnlyFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The read requests of a registry that is no directory, through a real router and over HTTP:
 * with nothing set but the number of threads, its listings take half of them at most, and
 * everything else is served while as many listings as it may serve are under way.
 */
@Timeout(60)
class RegistryListingLimitTest {

    private static final int THREADS = 4;
    private static final int LISTINGS = THREADS / 2;

    private static Vertx vertx;
    private static HttpServer server;
    private static String root;
    private static final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

    private static Nanopub nanopub;
    private static SparqlRegistryStore store;

    /**
     * Opened to let the listings go on.
     */
    private static volatile CountDownLatch held = new CountDownLatch(0);
    private static final AtomicInteger holding = new AtomicInteger();

    /**
     * A store that does not list its nanopubs until the test lets it.
     */
    private static RegistryStore holdingItsListings(RegistryStore store) {
        return new RegistryStore() {
            @Override
            public RegistryReader reader() {
                RegistryReader reader = store.reader();
                return (RegistryReader) Proxy.newProxyInstance(RegistryReader.class.getClassLoader(), new Class<?>[]{RegistryReader.class}, (proxy, method, args) -> {
                    if (method.getName().equals("nanopubIdsByCounterDesc") && held.getCount() > 0) {
                        holding.incrementAndGet();
                        try {
                            assertTrue(held.await(30, TimeUnit.SECONDS), "the test did not let the store go on");
                        } finally {
                            holding.decrementAndGet();
                        }
                    }
                    try {
                        return method.invoke(reader, args);
                    } catch (InvocationTargetException ex) {
                        throw ex.getCause();
                    }
                });
            }

            @Override
            public RegistryReader snapshotReader() {
                return reader();
            }

            @Override
            public void close() {
                store.close();
            }
        };
    }

    @BeforeAll
    static void setUp() throws Exception {
        TestUtils.setupFakeEnv()
                .addVariable(ReadOnlyMode.ENV, "http://rete:7878/sparql")
                .addVariable(ReadLoad.THREADS_ENV, String.valueOf(THREADS))
                .build();
        nanopub = simple(KEY1, "in the registry", TYPE_A);
        store = new SparqlRegistryStore(repository(build(options(2), List.of(nanopub))), 0);
        RegistryStores.set(holdingItsListings(store));

        vertx = Vertx.vertx();
        Router router = Router.router(vertx);
        Routes.registerRegistry(router);
        server = vertx.createHttpServer().requestHandler(router).listen(0).toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        root = "http://localhost:" + server.actualPort();
    }

    @AfterAll
    static void tearDown() throws Exception {
        held.countDown();
        server.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        RegistryStores.set(new MongoRegistryStore());
        store.close();
        TestUtils.setupFakeEnv().reset();
    }

    @AfterEach
    void letGo() throws Exception {
        held.countDown();
        waitUntil(() -> Routes.load().requests(ReadLoad.ROOT) == 0);
    }

    private static HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(root + path)).timeout(java.time.Duration.ofSeconds(10)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private interface Condition {
        boolean holds() throws Exception;
    }

    private static void waitUntil(Condition condition) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (!condition.holds()) {
            assertTrue(System.currentTimeMillis() < deadline, "did not happen within 10s");
            Thread.sleep(5);
        }
    }

    /**
     * Has the registry hold as many listings as it may serve at a time.
     */
    private static List<CompletableFuture<HttpResponse<String>>> asManyListingsAsItMayServe() throws Exception {
        held = new CountDownLatch(1);
        List<CompletableFuture<HttpResponse<String>>> listings = new ArrayList<>();
        for (int i = 0; i < LISTINGS; i++) {
            listings.add(http.sendAsync(HttpRequest.newBuilder(URI.create(root + "/nanopubs.json")).build(), HttpResponse.BodyHandlers.ofString()));
        }
        waitUntil(() -> holding.get() == LISTINGS);
        return listings;
    }

    @Test
    void theListingsOfARegistryTakeHalfOfTheThreadsAtMost() throws Exception {
        assertEquals(LISTINGS, Routes.load().maxListings());
        assertEquals(0, Routes.load().maxRequests());
        List<CompletableFuture<HttpResponse<String>>> listings = asManyListingsAsItMayServe();
        assertEquals(LISTINGS, Routes.load().listings(ReadLoad.ROOT));

        HttpResponse<String> refused = get("/nanopubs.json");
        assertEquals(503, refused.statusCode());
        assertEquals(String.valueOf(Routes.RETRY_AFTER_SECONDS), refused.headers().firstValue("Retry-After").orElse(null));
        assertTrue(refused.body().contains("This registry") && refused.body().contains("listings"), refused.body());
        assertEquals(LISTINGS, holding.get(), "a refused listing does not reach the store");

        held.countDown();
        for (CompletableFuture<HttpResponse<String>> listing : listings) {
            HttpResponse<String> resp = listing.get(10, TimeUnit.SECONDS);
            assertEquals(200, resp.statusCode());
            assertTrue(resp.body().contains(TrustyUriUtils.getArtifactCode(nanopub.getUri().stringValue())), "the listing is whole in the end");
        }
        waitUntil(() -> Routes.load().listings(ReadLoad.ROOT) == 0);
        assertEquals(200, get("/nanopubs.json").statusCode(), "served again once the others are done");
    }

    /**
     * What the limit is for: a single nanopub and the registry's own page are served,
     * however many listings are asked for.
     */
    @Test
    void everythingElseIsServedWhileTheListingsAreUnderWay() throws Exception {
        List<CompletableFuture<HttpResponse<String>>> listings = asManyListingsAsItMayServe();
        String ac = TrustyUriUtils.getArtifactCode(nanopub.getUri().stringValue());

        // More at a time than there are threads left, and more often than once.
        for (int round = 0; round < 3; round++) {
            assertEquals(200, get("/np/" + ac).statusCode(), "a single nanopub");
            assertEquals(200, get("/").statusCode(), "the registry's own page");
            assertEquals(200, get("/.json").statusCode());
            assertEquals(200, get("/style.css").statusCode());
        }
        for (CompletableFuture<HttpResponse<String>> listing : listings) {
            assertFalse(listing.isDone(), "all of that while the listings were held");
        }
    }

    /**
     * Listings are what reads a whole collection or a whole list. Looking up one agent reads
     * one entry, and is asked for as a single nanopub is.
     */
    @Test
    void whatCountsAsAListing() throws Exception {
        asManyListingsAsItMayServe();

        assertEquals(503, get("/nanopubs.jelly").statusCode());
        assertEquals(503, get("/nanopubs").statusCode());
        assertEquals(503, get("/pubkeys.json").statusCode());
        assertEquals(503, get("/list.json").statusCode());
        assertEquals(503, get("/agents.json").statusCode());
        assertEquals(503, get("/agentAccounts.json?id=https://orcid.org/0000-0000-0000-0001").statusCode());
        assertEquals(503, get("/debug/accounts").statusCode(), "a page that reads a whole collection");

        assertNotEquals(503, get("/agent.json?id=https://orcid.org/0000-0000-0000-0001").statusCode(), "one agent");
        assertNotEquals(503, get("/agent?id=https://orcid.org/0000-0000-0000-0001").statusCode());
        assertNotEquals(503, get("/trust-state/abc.json").statusCode());
    }

    @Test
    void whichPathsUnderAgentAreListings() {
        assertFalse(Routes.isAgentListing("/agent"));
        assertFalse(Routes.isAgentListing("/agent.json"));
        assertFalse(Routes.isAgentListing("/agent.json.txt"));
        assertFalse(Routes.isAgentListing("/r/one/agent.html"));
        assertTrue(Routes.isAgentListing("/agents"));
        assertTrue(Routes.isAgentListing("/agents.json"));
        assertTrue(Routes.isAgentListing("/agentAccounts"));
        assertTrue(Routes.isAgentListing("/r/one/agentAccounts.json.txt"));
        assertTrue(Routes.isAgentListing("/agent/x"), "no page of this registry, and so not let past the limit");
    }

}
