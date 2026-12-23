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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.knowledgepixels.registry.utils.ReadOnlyFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Read requests through a real router and over HTTP, with a store that holds its listings for
 * as long as the test says: what else is served meanwhile, and what is refused.
 * <p>
 * On 23 December 2026 full listings of a large store, of minutes each, kept a directory from
 * answering anything at all for half an hour.
 */
@Timeout(60)
class ReadRoutesTest {

    private static final int MAX_REQUESTS = 3;
    private static final int MAX_LISTINGS = 1;

    private static Vertx vertx;
    private static HttpServer server;
    private static String root;
    private static final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

    private static Nanopub inSlow, inOther;
    private static SparqlRegistryStore slowStore, otherStore, manyStore;
    private static final int MANY = 60;
    private static List<Nanopub> many;

    /**
     * Opened to let the listings of the slow store go on.
     */
    private static volatile CountDownLatch held = new CountDownLatch(0);

    /**
     * What makes the slow store hold a request: the listing of its nanopubs, or every question.
     */
    private static volatile boolean holdEverything;

    private static final String LINE = "\"RA0123456789abcdefghijklmnopqrstuvwxyzABCDEFG\"";
    private static final int LINES = 40 * 1024 * 1024 / (LINE.length() + 2);
    private static final int LARGE_CHUNK = 64 * 1024;
    private static final int LARGE_CHUNKS = 2000;
    private static final AtomicInteger largeWritten = new AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicBoolean largeGivenUp = new java.util.concurrent.atomic.AtomicBoolean();

    private static final AtomicInteger holding = new AtomicInteger();
    private static final Set<String> servingThreads = ConcurrentHashMap.newKeySet();

    /**
     * A store that does not answer what the test has it hold until the test lets it.
     */
    private static RegistryStore slow(RegistryStore store) {
        return new RegistryStore() {
            @Override
            public RegistryReader reader() {
                RegistryReader reader = store.reader();
                return (RegistryReader) Proxy.newProxyInstance(RegistryReader.class.getClassLoader(), new Class<?>[]{RegistryReader.class}, (proxy, method, args) -> {
                    servingThreads.add(Thread.currentThread().getName());
                    boolean hold = method.getName().equals("nanopubIdsByCounterDesc") || (holdEverything && !method.getName().equals("close"));
                    if (hold && held.getCount() > 0) {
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
                .addVariable(ReadOnlyMode.STORES_ENV, "slow=http://rete-slow:7878/sparql other=http://rete-other:7878/sparql")
                .addVariable(ReadLoad.REQUESTS_ENV, String.valueOf(MAX_REQUESTS))
                .addVariable(ReadLoad.LISTINGS_ENV, String.valueOf(MAX_LISTINGS))
                .build();
        inSlow = simple(KEY1, "in the slow store", TYPE_A);
        inOther = simple(KEY2, "in the other store", TYPE_A);
        slowStore = new SparqlRegistryStore(repository(build(options(2), List.of(inSlow))), 0);
        otherStore = new SparqlRegistryStore(repository(build(options(2), List.of(inOther))), 0);
        many = new java.util.ArrayList<>();
        for (int i = 0; i < MANY; i++) {
            many.add(simple(KEY1, "one of many, number " + i, TYPE_A));
        }
        manyStore = new SparqlRegistryStore(repository(build(options(7), many)), 0);
        Map<String, RegistryStore> stores = new LinkedHashMap<>();
        stores.put("slow", slow(slowStore));
        stores.put("other", otherStore);
        stores.put("many", manyStore);
        RegistryStores.setNamed(stores);
        StoreIndex.clear();
        StoreIndex.buildMissing();

        vertx = Vertx.vertx();
        Router router = Router.router(vertx);
        // A page of 128 MB, written as fast as it can be, as a listing of a large store is.
        router.route("/large").handler(Routes.offEventLoop(c -> {
            try (RegistryReader reader = otherStore.reader()) {
                Page page = new Page(reader, c) {
                    @Override
                    protected void show() {
                    }
                };
                String chunk = "x".repeat(LARGE_CHUNK);
                try {
                    for (int i = 0; i < LARGE_CHUNKS; i++) {
                        page.print(chunk);
                        largeWritten.incrementAndGet();
                    }
                } catch (Page.ClientGone ex) {
                    largeGivenUp.set(true);
                    throw ex;
                } finally {
                    Page.end(page, c);
                }
            }
        }));
        // A page of 40 MB, printed as a listing is: a short string at a time.
        router.route("/lines").handler(Routes.offEventLoop(c -> {
            Page page = null;
            try (RegistryReader reader = otherStore.reader()) {
                page = new Page(reader, c) {
                    @Override
                    protected void show() {
                    }
                };
                for (int i = 0; i < LINES; i++) {
                    page.print(LINE);
                    page.println(",");
                }
            } finally {
                Page.end(page, c);
            }
        }));
        Routes.registerDirectory(router);
        server = vertx.createHttpServer().requestHandler(router).listen(0).toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        root = "http://localhost:" + server.actualPort();
    }

    @AfterAll
    static void tearDown() throws Exception {
        held.countDown();
        server.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        RegistryStores.setNamed(Map.of());
        RegistryStores.set(new MongoRegistryStore());
        StoreIndex.clear();
        slowStore.close();
        otherStore.close();
        manyStore.close();
        TestUtils.setupFakeEnv().reset();
    }

    @AfterEach
    void letGo() throws Exception {
        held.countDown();
        holdEverything = false;
        waitUntil(() -> Routes.load().requests("slow") == 0);
    }

    private static String ac(Nanopub np) {
        return TrustyUriUtils.getArtifactCode(np.getUri().stringValue());
    }

    private static HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(root + path)).timeout(java.time.Duration.ofSeconds(10)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static CompletableFuture<HttpResponse<String>> getLater(String path) {
        return http.sendAsync(HttpRequest.newBuilder(URI.create(root + path)).build(), HttpResponse.BodyHandlers.ofString());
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
     * Has the slow store hold a listing, and returns the request for it once it is held.
     */
    private static CompletableFuture<HttpResponse<String>> aListingUnderWay() throws Exception {
        held = new CountDownLatch(1);
        CompletableFuture<HttpResponse<String>> listing = getLater("/r/slow/nanopubs.json");
        waitUntil(() -> holding.get() == 1);
        return listing;
    }

    /**
     * The fault itself: one listing that takes long, and nothing else answered until it is
     * done. Everything else is answered while it is under way, by the same store too.
     */
    @Test
    void everythingElseIsServedWhileAListingIsUnderWay() throws Exception {
        CompletableFuture<HttpResponse<String>> listing = aListingUnderWay();

        assertEquals(200, get("/").statusCode(), "the directory's own page");
        assertEquals(200, get("/.json").statusCode());
        assertEquals(200, get("/style.css").statusCode());
        assertEquals(200, get("/r/other/").statusCode(), "another store");
        assertEquals(200, get("/r/other/nanopubs.json").statusCode(), "a listing of another store");
        assertEquals(200, get("/np/" + ac(inOther)).statusCode(), "a nanopub of another store");
        assertEquals(200, get("/r/slow/").statusCode(), "the page of the store that is listing");
        assertEquals(200, get("/r/slow/np/" + ac(inSlow)).statusCode(), "a nanopub of the store that is listing");
        assertEquals(200, get("/np/" + ac(inSlow)).statusCode(), "the same, asked of the directory");
        assertFalse(listing.isDone(), "all of that while the listing was held");

        held.countDown();
        HttpResponse<String> resp = listing.get(10, TimeUnit.SECONDS);
        assertEquals(200, resp.statusCode());
        assertTrue(resp.body().contains(ac(inSlow)), "the listing is whole in the end");
    }

    @Test
    void readRequestsAreNotServedOnTheEventLoop() throws Exception {
        servingThreads.clear();
        assertEquals(200, get("/r/slow/").statusCode());
        assertEquals(200, get("/r/slow/nanopubs.json").statusCode());
        assertEquals(200, get("/np/" + ac(inSlow)).statusCode());
        assertFalse(servingThreads.isEmpty());
        for (String thread : servingThreads) {
            assertTrue(thread.startsWith("registry-read"), "the store was asked by " + thread);
        }
    }

    /**
     * A listing above the limit is refused at once and not queued, and says when to come back.
     */
    @Test
    void aListingAboveTheLimitIsRefused() throws Exception {
        CompletableFuture<HttpResponse<String>> listing = aListingUnderWay();
        assertEquals(MAX_LISTINGS, Routes.load().listings("slow"));

        HttpResponse<String> refused = get("/r/slow/nanopubs.json");
        assertEquals(503, refused.statusCode());
        assertEquals(String.valueOf(Routes.RETRY_AFTER_SECONDS), refused.headers().firstValue("Retry-After").orElse(null));
        assertTrue(refused.body().contains("'slow'") && refused.body().contains("listings"), refused.body());
        assertEquals(503, get("/r/slow/pubkeys.json").statusCode(), "any listing of that store");
        assertEquals(200, get("/r/other/nanopubs.json").statusCode(), "not one of another store");

        held.countDown();
        assertEquals(200, listing.get(10, TimeUnit.SECONDS).statusCode());
        waitUntil(() -> Routes.load().listings("slow") == 0);
        assertEquals(200, get("/r/slow/nanopubs.json").statusCode(), "served again once the first is done");
    }

    /**
     * A store that has stopped answering holds the threads of the requests to it. It may hold
     * only so many: the rest are refused, and the other stores and the directory go on.
     */
    @Test
    void aStoreThatDoesNotAnswerHoldsNoMoreThreadsThanItMay() throws Exception {
        held = new CountDownLatch(1);
        holdEverything = true;
        List<CompletableFuture<HttpResponse<String>>> stuck = new java.util.ArrayList<>();
        for (int i = 0; i < MAX_REQUESTS; i++) {
            stuck.add(getLater("/r/slow/np/" + ac(inSlow)));
        }
        waitUntil(() -> holding.get() == MAX_REQUESTS);
        assertEquals(MAX_REQUESTS, Routes.load().requests("slow"));

        HttpResponse<String> refused = get("/r/slow/np/" + ac(inSlow));
        assertEquals(503, refused.statusCode());
        assertNotNull(refused.headers().firstValue("Retry-After").orElse(null));
        assertEquals(503, get("/r/slow/").statusCode());
        assertEquals(MAX_REQUESTS, holding.get(), "a refused request does not reach the store");

        // Asked of the directory, the nanopub is not "not found": the store that holds it
        // could not be asked, and the client is to come back or ask elsewhere.
        HttpResponse<String> lookup = get("/np/" + ac(inSlow));
        assertEquals(503, lookup.statusCode());
        assertNotNull(lookup.headers().firstValue("Retry-After").orElse(null));

        assertEquals(200, get("/r/other/").statusCode(), "the other store goes on");
        assertEquals(200, get("/np/" + ac(inOther)).statusCode());
        assertEquals(200, get("/style.css").statusCode());

        held.countDown();
        for (CompletableFuture<HttpResponse<String>> request : stuck) {
            assertEquals(200, request.get(10, TimeUnit.SECONDS).statusCode());
        }
        waitUntil(() -> Routes.load().requests("slow") == 0);
        assertEquals(200, get("/np/" + ac(inSlow)).statusCode(), "found again once the store answers");
    }

    /**
     * What a client has not read yet of a page is kept in memory. A page is therefore written
     * no faster than its client reads it, and not to the end for a client that has gone.
     */
    @Test
    void aPageIsWrittenNoFasterThanItsClientReads() throws Exception {
        largeWritten.set(0);
        largeGivenUp.set(false);
        try (java.net.Socket client = new java.net.Socket("localhost", server.actualPort())) {
            client.setReceiveBufferSize(64 * 1024);
            client.getOutputStream().write("GET /large HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            client.getOutputStream().flush();

            // The client reads nothing: the writing stops once the buffers on the way are full.
            waitUntil(() -> largeWritten.get() > 0);
            int written;
            do {
                written = largeWritten.get();
                Thread.sleep(500);
            } while (largeWritten.get() != written);
            assertTrue(written < LARGE_CHUNKS / 2, "written without being read: " + written * (LARGE_CHUNK / 1024) / 1024 + " MB of 128 MB");

            // It reads some: the writing goes on.
            java.io.InputStream in = client.getInputStream();
            byte[] buffer = new byte[LARGE_CHUNK];
            long read = 0;
            while (read < 16L * 1024 * 1024) {
                read += in.read(buffer);
            }
            int after = written;
            waitUntil(() -> largeWritten.get() > after);
            assertFalse(largeGivenUp.get());
        }
        // It closes the connection: the rest is not written.
        waitUntil(largeGivenUp::get);
        assertTrue(largeWritten.get() < LARGE_CHUNKS, "the page was written to the end for nobody");
        assertEquals(200, get("/r/other/").statusCode(), "and the thread serves the next request");
    }

    /**
     * Waiting for the client must not slow down a client that keeps up. Release 1.23.3 wrote
     * every short string of a listing on its own and waited 5 ms after every 16 of them: a
     * listing came at 76 KB/s, whatever the client, where it had come at 5 MB/s.
     */
    @Test
    void aListingForAClientThatKeepsUpIsNotHeldBack() throws Exception {
        long start = System.currentTimeMillis();
        HttpResponse<byte[]> resp = http.send(HttpRequest.newBuilder(URI.create(root + "/lines")).timeout(java.time.Duration.ofSeconds(40)).build(),
                HttpResponse.BodyHandlers.ofByteArray());
        long ms = System.currentTimeMillis() - start;
        assertEquals(200, resp.statusCode());
        assertEquals((long) LINES * (LINE.length() + 2), resp.body().length, "all of it, in the end");
        // At 76 KB/s this takes nine minutes. A slow machine is given 20 seconds.
        assertTrue(ms < 20_000, "40 MB of short lines took " + ms + " ms");
    }

    /**
     * All nanopubs of a store as Jelly are written as the store delivers them, in pieces, and
     * not built in memory first. What arrives is every nanopub, once, in the order of the
     * store.
     */
    @Test
    void allNanopubsOfAStoreArriveAsOneJellyStream() throws Exception {
        HttpResponse<byte[]> resp = http.send(HttpRequest.newBuilder(URI.create(root + "/r/many/nanopubs.jelly")).timeout(java.time.Duration.ofSeconds(30)).build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, resp.statusCode());
        assertTrue(resp.body().length > Page.WRITE_CHARS, "more than one piece: " + resp.body().length + " bytes");
        List<String> got = org.nanopub.jelly.NanopubStream.fromByteStream(new java.io.ByteArrayInputStream(resp.body())).getAsNanopubs()
                .map(m -> m.getNanopub().getUri().stringValue()).toList();
        assertEquals(MANY, got.size());
        assertEquals(many.stream().map(np -> np.getUri().stringValue()).collect(java.util.stream.Collectors.toSet()), new java.util.HashSet<>(got));

        HttpResponse<byte[]> rest = http.send(HttpRequest.newBuilder(URI.create(root + "/r/many/nanopubs.jelly?afterCounter=" + (MANY - 5))).build(),
                HttpResponse.BodyHandlers.ofByteArray());
        List<String> last = org.nanopub.jelly.NanopubStream.fromByteStream(new java.io.ByteArrayInputStream(rest.body())).getAsNanopubs()
                .map(m -> m.getNanopub().getUri().stringValue()).toList();
        assertEquals(got.subList(MANY - 5, MANY), last, "the same stream, from a counter on");
    }

    @Test
    void aStoreOfNoSuchNameIsNotFoundAndNotCounted() throws Exception {
        assertEquals(404, get("/r/nosuch/").statusCode());
        assertEquals(404, get("/r/nosuch/nanopubs.json").statusCode());
        assertEquals(0, Routes.load().requests("nosuch"));
    }

}
