package com.knowledgepixels.registry;

import com.knowledgepixels.registry.store.MongoRegistryStore;
import com.knowledgepixels.registry.store.RegistryReader;
import com.knowledgepixels.registry.store.RegistryStore;
import com.knowledgepixels.registry.store.RegistryStores;
import com.knowledgepixels.registry.store.SparqlRegistryStore;
import com.knowledgepixels.registry.utils.TestUtils;
import com.mongodb.client.MongoClient;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.ext.web.Router;
import net.trustyuri.TrustyUriUtils;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.MockedStatic;
import org.nanopub.Nanopub;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.knowledgepixels.registry.utils.ReadOnlyFixtures.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;

/**
 * A registry listens for requests before its store can be read from. Through a real router
 * and over HTTP: what it answers in that moment, and that it serves as usual after it.
 */
@Timeout(60)
class RegistryNotReadyTest {

    private static Vertx vertx;
    private static HttpServer server;
    private static String root;
    private static final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

    private static Nanopub nanopub;
    private static SparqlRegistryStore store;

    private static volatile boolean ready;
    private static final AtomicInteger readers = new AtomicInteger();

    /**
     * A store that can be read from once the test says so, and counts how often it is.
     */
    private static RegistryStore readyWhenTold(RegistryStore store) {
        return new RegistryStore() {
            @Override
            public RegistryReader reader() {
                readers.incrementAndGet();
                return store.reader();
            }

            @Override
            public RegistryReader snapshotReader() {
                readers.incrementAndGet();
                return store.snapshotReader();
            }

            @Override
            public boolean isReady() {
                return ready;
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
                .build();
        nanopub = simple(KEY1, "in the registry", TYPE_A);
        store = new SparqlRegistryStore(repository(build(options(2), List.of(nanopub))), 0);
        RegistryStores.set(readyWhenTold(store));

        vertx = Vertx.vertx();
        Router router = Router.router(vertx);
        Routes.registerRegistry(router);
        server = vertx.createHttpServer().requestHandler(router).listen(0).toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        root = "http://localhost:" + server.actualPort();
    }

    @AfterAll
    static void tearDown() throws Exception {
        server.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        RegistryStores.set(new MongoRegistryStore());
        store.close();
        TestUtils.setupFakeEnv().reset();
    }

    @BeforeEach
    void notYet() {
        ready = false;
        readers.set(0);
    }

    private static HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(root + path)).timeout(java.time.Duration.ofSeconds(10)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String artifactCode() {
        return TrustyUriUtils.getArtifactCode(nanopub.getUri().stringValue());
    }

    @Test
    void aRequestBeforeTheStoreIsThereIsAskedToComeBack() throws Exception {
        for (String path : List.of("/", "/np/" + artifactCode(), "/nanopubs.json", "/list.json", "/pubkeys.json", "/agents.json", "/trust-state.json", "/style.css")) {
            HttpResponse<String> resp = get(path);
            assertEquals(503, resp.statusCode(), path);
            assertEquals(String.valueOf(Routes.RETRY_AFTER_SECONDS), resp.headers().firstValue("Retry-After").orElse(null), path);
            assertTrue(resp.headers().firstValue("Content-Type").orElse("").startsWith("text/plain"), path);
            assertTrue(resp.body().contains("starting up"), path);
        }
        assertEquals(0, readers.get(), "the store is not read from before it is ready");
        assertEquals(0, Routes.load().requests(ReadLoad.ROOT), "none of these requests is left counted");
    }

    @Test
    void aHeadRequestBeforeTheStoreIsThereGetsTheSameStatus() throws Exception {
        HttpResponse<Void> resp = http.send(HttpRequest.newBuilder(URI.create(root + "/")).method("HEAD", HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.discarding());
        assertEquals(503, resp.statusCode());
        assertEquals(String.valueOf(Routes.RETRY_AFTER_SECONDS), resp.headers().firstValue("Retry-After").orElse(null));
    }

    @Test
    void theRegistryServesAsUsualOnceTheStoreIsThere() throws Exception {
        assertEquals(503, get("/np/" + artifactCode()).statusCode());

        ready = true;

        assertEquals(200, get("/").statusCode());
        HttpResponse<String> single = get("/np/" + artifactCode());
        assertEquals(200, single.statusCode());
        assertTrue(single.body().contains("in the registry"));
        HttpResponse<String> listing = get("/nanopubs.json");
        assertEquals(200, listing.statusCode());
        assertTrue(listing.body().contains(artifactCode()));
        assertTrue(readers.get() > 0);
    }

    @Test
    void theDatabaseStoreIsReadyOnceItsClientIsThere() {
        try (MockedStatic<RegistryDB> db = mockStatic(RegistryDB.class)) {
            db.when(RegistryDB::getClient).thenReturn(null);
            assertFalse(new MongoRegistryStore().isReady());

            db.when(RegistryDB::getClient).thenReturn(mock(MongoClient.class));
            assertTrue(new MongoRegistryStore().isReady());
        }
    }

    @Test
    void aStoreThatSaysNothingAboutItIsReady() {
        assertTrue(store.isReady());
    }

}
