package com.knowledgepixels.registry;

import com.google.gson.Gson;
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
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.nanopub.Nanopub;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static com.knowledgepixels.registry.utils.ReadOnlyFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * A directory of stores, through a real router and over HTTP: each store is a registry of
 * its own under {@code /r/<name>/}, and the root serves the directory's info and single
 * nanopubs, and nothing else.
 */
class DirectoryRoutesTest {

    private static Vertx vertx;
    private static HttpServer server;
    private static String root;
    private static final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

    private static Nanopub inA, inB, inBoth;
    private static String pkA;
    private static SparqlRegistryStore storeA, storeB;
    private static String checksumA, checksumB;

    /**
     * A store whose endpoint does not answer.
     */
    private static final RegistryStore DOWN = new RegistryStore() {
        @Override
        public RegistryReader reader() {
            throw new IllegalStateException("connection refused");
        }

        @Override
        public RegistryReader snapshotReader() {
            return reader();
        }

        @Override
        public void close() {
        }
    };

    @BeforeAll
    static void setUp() throws Exception {
        TestUtils.setupFakeEnv().addVariable(ReadOnlyMode.STORES_ENV, "a=http://rete-a:7878/sparql b=http://rete-b:7878/sparql down=http://nowhere:1/sparql").build();
        inA = simple(KEY1, "only in a", TYPE_A);
        inB = simple(KEY2, "only in b", TYPE_A);
        inBoth = simple(KEY1, "in both", TYPE_B);
        pkA = Utils.getHash(RegistryDB.getPubkey(inA));
        storeA = new SparqlRegistryStore(repository(build(options(2), List.of(intro(KEY1, ALICE, "Alice", new Date()), inA, inBoth))), 0);
        storeB = new SparqlRegistryStore(repository(build(options(2), List.of(inB, inBoth))), 0);
        Map<String, RegistryStore> stores = new LinkedHashMap<>();
        stores.put("a", storeA);
        stores.put("b", storeB);
        stores.put("down", DOWN);
        RegistryStores.setNamed(stores);
        try (RegistryReader r = storeA.reader()) {
            checksumA = r.storeChecksum();
        }
        try (RegistryReader r = storeB.reader()) {
            checksumB = r.storeChecksum();
        }

        vertx = Vertx.vertx();
        Router router = Router.router(vertx);
        Routes.registerDirectory(router);
        server = vertx.createHttpServer().requestHandler(router).listen(0).toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        root = "http://localhost:" + server.actualPort();
    }

    @AfterAll
    static void tearDown() throws Exception {
        server.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        RegistryStores.setNamed(Map.of());
        RegistryStores.set(new MongoRegistryStore());
        StoreIndex.clear();
        storeA.close();
        storeB.close();
        TestUtils.setupFakeEnv().reset();
    }

    @BeforeEach
    void forgetIndexes() {
        StoreIndex.clear();
    }

    private static String ac(Nanopub np) {
        return TrustyUriUtils.getArtifactCode(np.getUri().stringValue());
    }

    private static HttpResponse<String> send(String method, String path, String... headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(root + path)).method(method, HttpRequest.BodyPublishers.noBody());
        for (int i = 0; i < headers.length; i += 2) {
            request.header(headers[i], headers[i + 1]);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> get(String path, String... headers) throws Exception {
        return send("GET", path, headers);
    }

    private static String header(HttpResponse<?> resp, String name) {
        return resp.headers().firstValue(name).orElse(null);
    }

    // ------------------------------------------------------------------ what a browser is told

    /**
     * Every answer says that it is of the type it is sent as and of no other, and every HTML
     * page that it runs no script and loads nothing but the stylesheet of this registry: the
     * pages hold names and text of whoever published them. Answers that are not HTML carry
     * no such policy.
     */
    @Test
    void everyAnswerTellsTheBrowserNotToRunIt() throws Exception {
        for (String path : List.of("/", "/r/a/", "/r/a/list", "/r/a/agents", "/r/a/pubkeys", "/r/a/np/" + ac(inA), "/np/" + ac(inA), "/r/a/np/" + ac(inA) + ".html")) {
            HttpResponse<String> page = get(path, "Accept", "text/html");
            assertEquals(200, page.statusCode(), path);
            assertTrue(header(page, "Content-Type").startsWith("text/html"), path + ": " + header(page, "Content-Type"));
            assertEquals("nosniff", header(page, "X-Content-Type-Options"), path);
            assertEquals(Routes.CONTENT_SECURITY_POLICY, header(page, "Content-Security-Policy"), path);
            assertFalse(page.body().contains("<script"), path);
            assertFalse(page.body().contains(" style=\""), "the policy takes no inline styles: " + path);
        }
        assertTrue(Routes.CONTENT_SECURITY_POLICY.contains("default-src 'none'"));
        assertTrue(Routes.CONTENT_SECURITY_POLICY.contains("style-src 'self'"));
        assertFalse(Routes.CONTENT_SECURITY_POLICY.contains("unsafe"));

        for (String path : List.of("/.json", "/r/a/.json", "/r/a/list.json", "/r/a/np/" + ac(inA) + ".trig", "/r/a/np/" + ac(inA) + ".jelly",
                "/r/a/nanopubs.jelly", "/r/a/style.css", "/style.css", "/r/nosuchstore/", "/nothing/here", "/r/a")) {
            HttpResponse<String> answer = get(path);
            assertEquals("nosniff", header(answer, "X-Content-Type-Options"), path + " (" + answer.statusCode() + ")");
            assertNull(header(answer, "Content-Security-Policy"), path);
        }
        assertEquals("nosniff", header(send("POST", "/"), "X-Content-Type-Options"));
        assertEquals("nosniff", header(send("HEAD", "/r/a/"), "X-Content-Type-Options"));
    }

    /**
     * A nanopub asked for with {@code .html} at the end, in a format that is no HTML page,
     * arrives as plain text: as HTML, a browser ran the markup in its literals.
     */
    @Test
    void aNanopubIsNotSentAsHtmlInAnotherFormat() throws Exception {
        for (String suffix : List.of(".trig.html", ".nq.html", ".jsonld.html", ".xml.html", ".jelly.html")) {
            HttpResponse<String> resp = get("/r/a/np/" + ac(inA) + suffix);
            assertEquals(200, resp.statusCode(), suffix);
            assertEquals("text/plain", header(resp, "Content-Type"), suffix);
            assertNull(header(resp, "Content-Security-Policy"), suffix);
        }
        assertEquals("text/plain", header(get("/r/a/list.json.html"), "Content-Type"));
        assertEquals("text/plain", header(get("/r/a/.json.html"), "Content-Type"));
        // The links of the pages, which end in .txt, are as before.
        assertEquals("text/plain", header(get("/r/a/np/" + ac(inA) + ".trig.txt"), "Content-Type"));
    }

    // ------------------------------------------------------------------ the directory itself

    /**
     * The info lists every store with its path and the checksum it announces, so that one
     * request tells what there is and whether any of it changed. It answers as a read-only
     * registry that is ready, which is what it is listed as.
     */
    @Test
    void theInfoListsTheStores() throws Exception {
        HttpResponse<String> resp = get("/.json");
        assertEquals(200, resp.statusCode());
        assertEquals("true", header(resp, "Nanopub-Registry-Directory"));
        assertEquals("true", header(resp, "Nanopub-Registry-Read-Only"));
        assertEquals("ready", header(resp, "Nanopub-Registry-Status"));
        assertNull(header(resp, "Nanopub-Registry-Load-Counter"), "it has no stream to follow");

        Map<?, ?> info = new Gson().fromJson(resp.body(), Map.class);
        assertEquals("ready", info.get("status"));
        assertEquals(true, info.get("isReadOnly"));
        assertEquals(true, info.get("isDirectory"));
        List<?> stores = (List<?>) info.get("stores");
        assertEquals(3, stores.size());
        Map<?, ?> a = (Map<?, ?>) stores.get(0);
        assertEquals("a", a.get("name"));
        assertEquals("r/a/", a.get("path"));
        assertEquals(checksumA, a.get("storeChecksum"));
        assertEquals(3.0, a.get("nanopubCount"));
        assertEquals(1.0, a.get("pubkeyCount"));
        assertEquals(checksumB, ((Map<?, ?>) stores.get(1)).get("storeChecksum"));
        Map<?, ?> down = (Map<?, ?>) stores.get(2);
        assertEquals("unavailable", down.get("status"));
        assertNull(down.get("storeChecksum"), "a store that does not answer is listed without a checksum");

        assertEquals(resp.body(), get("/", "Accept", "application/json").body(), "which is what a client reading a registry's info asks for");
    }

    /**
     * A store served from a file in a folder is named by the content hash of the file. The
     * listing says so, and gives the name of the file as its label.
     */
    @Test
    void aStoreNamedByItsHashIsListedWithItsLabel() throws Exception {
        Map<String, RegistryStore> before = RegistryStores.named();
        Map<String, RegistryStore> stores = new LinkedHashMap<>();
        String hash = "0123456789abcdef0123456789abcdef";
        stores.put(hash, storeA);
        RegistryStores.setNamed(stores, Map.of(hash, "Workshop <2026>"));
        try {
            Map<?, ?> listed = (Map<?, ?>) ((List<?>) new Gson().fromJson(get("/.json").body(), Map.class).get("stores")).get(0);
            assertEquals(hash, listed.get("name"));
            assertEquals("r/" + hash + "/", listed.get("path"));
            assertEquals(hash, listed.get("contentHash"));
            assertEquals("Workshop <2026>", listed.get("label"));
            assertEquals(checksumA, listed.get("storeChecksum"));

            String html = get("/", "Accept", "text/html").body();
            assertTrue(html.contains("<a href=\"/r/" + hash + "/\">Workshop &lt;2026&gt;</a>"), html);
            assertEquals(200, get("/r/" + hash + "/.json").statusCode());
        } finally {
            RegistryStores.setNamed(before);
        }
    }

    /**
     * What the file of a store says about itself in its card is listed with it, and its title
     * is what the page calls it, with the name of the file next to it. The description is
     * shown as the text it is, and cut short.
     */
    @Test
    void aStoreIsListedWithWhatItsCardSays() throws Exception {
        Map<String, RegistryStore> before = RegistryStores.named();
        Map<String, RegistryStore> stores = new LinkedHashMap<>();
        String hash = "0123456789abcdef0123456789abcdef";
        stores.put(hash, storeA);
        String description = "Interactions from <b>LIDDI</b>. " + "More. ".repeat(100);
        RegistryStores.setNamed(stores, Map.of(hash, "liddi-2026"), Map.of(),
                Map.of(hash, new RegistryStores.StoreCard("LIDDI & co", description, "CC-BY-4.0", "https://example.org/liddi")));
        try {
            Map<?, ?> listed = (Map<?, ?>) ((List<?>) new Gson().fromJson(get("/.json").body(), Map.class).get("stores")).get(0);
            assertEquals("liddi-2026", listed.get("label"));
            assertEquals("LIDDI & co", listed.get("title"));
            assertEquals(description, listed.get("description"), "in full");
            assertEquals("CC-BY-4.0", listed.get("license"));
            assertEquals("https://example.org/liddi", listed.get("source"));

            String html = get("/", "Accept", "text/html").body();
            assertTrue(html.contains("<a href=\"/r/" + hash + "/\">LIDDI &amp; co</a> (file <code>liddi-2026.rete</code>, <code>" + hash + "</code>)"), html);
            assertTrue(html.contains("<small>Interactions from &lt;b&gt;LIDDI&lt;/b&gt;. More."), html);
            assertFalse(html.contains("<b>LIDDI</b>"), "not rendered");
            assertTrue(html.contains("…</small>"), "cut short");
        } finally {
            RegistryStores.setNamed(before);
        }
    }

    // ------------------------------------------------------------------ the file of a store

    private static final String FILE_HASH = "0123456789abcdef0123456789abcdef";

    /**
     * Has the directory serve store a from a file of 100 bytes, "0123456789" ten times over,
     * for as long as the given check runs.
     */
    private static void withFile(java.nio.file.Path dir, ThrowingRunnable check) throws Exception {
        java.nio.file.Path file = dir.resolve("workshop.rete");
        java.nio.file.Files.writeString(file, "0123456789".repeat(10));
        Map<String, RegistryStore> before = RegistryStores.named();
        Map<String, RegistryStore> stores = new LinkedHashMap<>();
        stores.put(FILE_HASH, storeA);
        stores.put("b", storeB);
        RegistryStores.setNamed(stores, Map.of(FILE_HASH, "workshop"), Map.of(FILE_HASH, new RegistryStores.StoreFile(file, 100)));
        try {
            check.run();
        } finally {
            RegistryStores.setNamed(before);
        }
    }

    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    /**
     * A store served from a file is listed with the path of that file, which is served as it
     * is: to whoever wants a copy, and to a client that queries it by reading parts of it.
     */
    @Test
    void theFileOfAStoreIsListedAndServed(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        withFile(dir, () -> {
            List<?> listed = (List<?>) new Gson().fromJson(get("/.json").body(), Map.class).get("stores");
            Map<?, ?> withFile = (Map<?, ?>) listed.get(0);
            assertEquals("r/" + FILE_HASH + ".rete", withFile.get("file"));
            assertEquals(100.0, withFile.get("fileSize"));
            assertNull(((Map<?, ?>) listed.get(1)).get("file"), "a store behind an endpoint run elsewhere has no file here");
            String html = get("/", "Accept", "text/html").body();
            assertTrue(html.contains("<a href=\"/r/" + FILE_HASH + ".rete\">file</a> (100 bytes)"), html);

            HttpResponse<String> whole = get("/r/" + FILE_HASH + ".rete");
            assertEquals(200, whole.statusCode());
            assertEquals("0123456789".repeat(10), whole.body());
            assertEquals("bytes", header(whole, "Accept-Ranges"));
            assertEquals("100", header(whole, "Content-Length"));
            assertEquals("\"" + FILE_HASH + "\"", header(whole, "ETag"), "the content hash tells what is at this path");
            assertEquals("application/octet-stream", header(whole, "Content-Type"));

            HttpResponse<String> head = send("HEAD", "/r/" + FILE_HASH + ".rete");
            assertEquals(200, head.statusCode());
            assertEquals("100", header(head, "Content-Length"));
            assertEquals("bytes", header(head, "Accept-Ranges"));
            assertEquals("", head.body());

            assertEquals(304, get("/r/" + FILE_HASH + ".rete", "If-None-Match", "\"" + FILE_HASH + "\"").statusCode());

            // The store itself is served as before, under its path.
            assertEquals(200, get("/r/" + FILE_HASH + "/.json").statusCode());
        });
    }

    @Test
    void aPartOfTheFileIsServedOnARangeRequest(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        withFile(dir, () -> {
            String path = "/r/" + FILE_HASH + ".rete";
            HttpResponse<String> part = get(path, "Range", "bytes=12-17");
            assertEquals(206, part.statusCode());
            assertEquals("234567", part.body());
            assertEquals("bytes 12-17/100", header(part, "Content-Range"));
            assertEquals("6", header(part, "Content-Length"));

            HttpResponse<String> toTheEnd = get(path, "Range", "bytes=95-");
            assertEquals(206, toTheEnd.statusCode());
            assertEquals("56789", toTheEnd.body());
            assertEquals("bytes 95-99/100", header(toTheEnd, "Content-Range"));

            HttpResponse<String> theLast = get(path, "Range", "bytes=-3");
            assertEquals("789", theLast.body());
            assertEquals("bytes 97-99/100", header(theLast, "Content-Range"));

            HttpResponse<String> pastTheEnd = get(path, "Range", "bytes=98-200");
            assertEquals(206, pastTheEnd.statusCode());
            assertEquals("89", pastTheEnd.body());
            assertEquals("bytes 98-99/100", header(pastTheEnd, "Content-Range"));

            HttpResponse<String> oneByte = get(path, "Range", "bytes=0-0");
            assertEquals("0", oneByte.body());
            assertEquals("bytes 0-0/100", header(oneByte, "Content-Range"));

            HttpResponse<String> beyond = get(path, "Range", "bytes=100-");
            assertEquals(416, beyond.statusCode());
            assertEquals("bytes */100", header(beyond, "Content-Range"));

            HttpResponse<String> head = send("HEAD", path, "Range", "bytes=12-17");
            assertEquals(206, head.statusCode());
            assertEquals("bytes 12-17/100", header(head, "Content-Range"));
            assertEquals("", head.body());

            // What is no single range of bytes is answered with the whole file, as a server
            // that does not serve it in such parts may.
            for (String other : List.of("bytes=0-4,10-14", "lines=1-2", "bytes=7-3", "bytes=-")) {
                HttpResponse<String> all = get(path, "Range", other);
                assertEquals(200, all.statusCode(), other);
                assertEquals(100, all.body().length(), other);
            }

            // A part is only sent of the file the client has parts of already.
            assertEquals(206, get(path, "Range", "bytes=0-4", "If-Range", "\"" + FILE_HASH + "\"").statusCode());
            HttpResponse<String> another = get(path, "Range", "bytes=0-4", "If-Range", "\"ffffffffffffffffffffffffffffffff\"");
            assertEquals(200, another.statusCode());
            assertEquals(100, another.body().length());
        });
    }

    /**
     * A client that runs in a browser, on a page of another origin, can read a response
     * header only if the answer names it: every status header is named, on the answers of the
     * directory and on those of its stores.
     */
    @Test
    void everyStatusHeaderIsNamedForPagesOfOtherOrigins() throws Exception {
        for (String path : List.of("/", "/.json", "/np/" + ac(inA), "/r/a/", "/r/a/list.json", "/r/a/np/" + ac(inA) + ".trig")) {
            HttpResponse<String> answer = get(path, "Origin", "https://example.org");
            String listed = header(answer, "Access-Control-Expose-Headers");
            assertNotNull(listed, path + " (" + answer.statusCode() + ")");
            List<String> exposed = List.of(listed.toLowerCase().split(", "));
            List<String> status = answer.headers().map().keySet().stream()
                    .map(String::toLowerCase).filter(name -> name.startsWith("nanopub-registry-")).toList();
            assertTrue(status.contains("nanopub-registry-status"), path + ": " + status);
            assertTrue(exposed.containsAll(status), path + ": " + status + " not all in " + exposed);
        }
    }

    /**
     * A client that runs in a browser, on a page of another origin, may read the file and
     * its parts: the answers say so, and so does the answer to what a browser asks first.
     */
    @Test
    void aScriptOfAnyOriginMayReadTheFile(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        withFile(dir, () -> {
            String path = "/r/" + FILE_HASH + ".rete";
            HttpResponse<String> part = get(path, "Range", "bytes=12-17", "Origin", "https://example.org");
            assertEquals(206, part.statusCode());
            assertEquals("*", header(part, "Access-Control-Allow-Origin"));
            String exposed = header(part, "Access-Control-Expose-Headers");
            assertTrue(exposed.contains("Content-Range") && exposed.contains("Accept-Ranges") && exposed.contains("ETag"), exposed);
            assertEquals("*", header(get(path), "Access-Control-Allow-Origin"));
            assertEquals("*", header(send("HEAD", path), "Access-Control-Allow-Origin"));

            HttpResponse<String> asked = send("OPTIONS", path, "Origin", "https://example.org",
                    "Access-Control-Request-Method", "GET", "Access-Control-Request-Headers", "range");
            assertEquals(204, asked.statusCode());
            assertEquals("*", header(asked, "Access-Control-Allow-Origin"));
            assertTrue(header(asked, "Access-Control-Allow-Headers").contains("Range"));
            assertTrue(header(asked, "Access-Control-Allow-Methods").contains("GET"));
            assertEquals("", asked.body());

            assertNull(header(get("/.json"), "Access-Control-Allow-Origin"), "only the files are opened up like this");
        });
    }

    @Test
    void aFileThatIsNotThereIsNotFound(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        withFile(dir, () -> {
            assertEquals(404, get("/r/b.rete").statusCode(), "a store without a file");
            assertEquals(404, get("/r/nosuchstore.rete").statusCode());
            assertEquals(404, send("HEAD", "/r/b.rete").statusCode());
            assertEquals(405, send("POST", "/r/" + FILE_HASH + ".rete").statusCode());

            // Replaced by a file of another size since the folder was looked at: not the
            // file that the path names any more.
            java.nio.file.Files.writeString(dir.resolve("workshop.rete"), "something else");
            assertEquals(404, get("/r/" + FILE_HASH + ".rete").statusCode());
            java.nio.file.Files.delete(dir.resolve("workshop.rete"));
            assertEquals(404, get("/r/" + FILE_HASH + ".rete", "Range", "bytes=0-4").statusCode());
        });
    }

    @Test
    void readsARangeHeader() {
        assertArrayEquals(new long[]{12, 17}, StoreFilePage.range("bytes=12-17", 100));
        assertArrayEquals(new long[]{12, 17}, StoreFilePage.range(" bytes = 12 - 17 ", 100));
        assertArrayEquals(new long[]{95, 99}, StoreFilePage.range("bytes=95-", 100));
        assertArrayEquals(new long[]{97, 99}, StoreFilePage.range("bytes=-3", 100));
        assertArrayEquals(new long[]{0, 99}, StoreFilePage.range("bytes=-300", 100));
        assertArrayEquals(new long[]{0, 99}, StoreFilePage.range("bytes=0-999999999999999999", 100));
        assertArrayEquals(new long[0], StoreFilePage.range("bytes=100-120", 100));
        assertArrayEquals(new long[0], StoreFilePage.range("bytes=-0", 100));
        assertArrayEquals(new long[0], StoreFilePage.range("bytes=0-", 0));
        assertNull(StoreFilePage.range(null, 100));
        assertNull(StoreFilePage.range("bytes=0-4,10-14", 100));
        assertNull(StoreFilePage.range("bytes=7-3", 100));
        assertNull(StoreFilePage.range("bytes=-", 100));
        assertNull(StoreFilePage.range("bytes=99999999999999999999-", 100));
        assertNull(StoreFilePage.range("items=0-4", 100));
    }

    @Test
    void anUnchangedListIsAnsweredWithoutABody() throws Exception {
        String etag = header(get("/.json"), "ETag");
        assertNotNull(etag);

        HttpResponse<String> again = get("/.json", "If-None-Match", etag);
        assertEquals(304, again.statusCode());
        assertEquals("", again.body());
        assertEquals(200, get("/.json", "If-None-Match", "\"something else\"").statusCode());
    }

    @Test
    void theRootPageLinksToTheStores() throws Exception {
        HttpResponse<String> resp = get("/", "Accept", "text/html");
        assertEquals(200, resp.statusCode());
        assertTrue(resp.body().contains("<a href=\"/r/a/\">a</a>"), resp.body());
        assertTrue(resp.body().contains("<a href=\"/r/b/\">b</a>"));
        assertEquals(200, get("/style.css").statusCode());
        assertEquals(200, send("HEAD", "/").statusCode());
    }

    /**
     * Lists and the stream only make sense for one store. At the root they are not found,
     * rather than answered with the directory's page.
     */
    @Test
    void theRootServesNothingElse() throws Exception {
        for (String path : List.of("/nanopubs.jelly", "/nanopubs.json", "/pubkeys.json", "/list/" + pkA + ".json", "/list.json", "/trust-state.json", "/anything")) {
            assertEquals(404, get(path).statusCode(), path);
        }
    }

    @Test
    void nothingIsPublishedToADirectoryOrItsStores() throws Exception {
        for (String path : List.of("/", "/np/", "/r/a/", "/r/a/np/")) {
            HttpResponse<String> resp = send("POST", path);
            assertEquals(405, resp.statusCode(), path);
            assertEquals("GET, HEAD", header(resp, "Allow"));
        }
    }

    // ------------------------------------------------------------------ single nanopubs

    /**
     * The directory serves a nanopub itself, from whichever store holds it, and says which
     * one that is. It never redirects.
     */
    @Test
    void aNanopubIsServedFromTheStoreThatHoldsIt() throws Exception {
        HttpResponse<String> resp = get("/np/" + ac(inB) + ".trig");
        assertEquals(200, resp.statusCode());
        assertTrue(resp.body().contains("only in b"));
        assertEquals("b", header(resp, "Nanopub-Registry-Store"));
        assertEquals(checksumB, header(resp, "Nanopub-Registry-Store-Checksum"));

        assertEquals("a", header(get("/np/" + ac(inBoth) + ".trig"), "Nanopub-Registry-Store"), "of several, the one listed first");
        assertEquals(200, get("/np/" + ac(inA), "Accept", "application/trig").statusCode(), "without an extension, as a client asks");
    }

    @Test
    void aNanopubNoStoreHoldsIsNotFound() throws Exception {
        Nanopub nowhere = simple(KEY2, "nowhere");
        HttpResponse<String> resp = get("/np/" + ac(nowhere) + ".trig");
        assertEquals(404, resp.statusCode());
        assertNull(header(resp, "Location"));
        assertEquals(404, get("/np/not-an-artifact-code").statusCode());
    }

    /**
     * With its index built, a store is only asked for the nanopubs the index has, and still
     * asked: other artifact codes start with the same bits. Here the index says a store has a
     * nanopub that it does not have, which the question to the store sets right.
     */
    @Test
    void theIndexOfAStoreIsCheckedAgainstTheStore() throws Exception {
        StoreIndex.buildMissing();
        assertTrue(StoreIndex.isBuilt("a") && StoreIndex.isBuilt("b"));
        assertFalse(StoreIndex.isBuilt("down"), "a store that does not answer has none, and is tried again later");
        assertEquals("a", StoreIndex.find(ac(inA)));
        assertEquals("b", StoreIndex.find(ac(inB)));
        assertNull(StoreIndex.find(ac(simple(KEY2, "nowhere"))));

        // Swap the stores under the names their indexes were built for.
        Map<String, RegistryStore> swapped = new LinkedHashMap<>();
        swapped.put("a", storeB);
        swapped.put("b", storeA);
        Map<String, RegistryStore> before = RegistryStores.named();
        RegistryStores.setNamed(swapped);
        try {
            assertNull(StoreIndex.find(ac(inA)), "the index of 'a' has it, the store under that name does not, and the index of 'b' lacks it");
        } finally {
            RegistryStores.setNamed(before);
        }
    }

    // ------------------------------------------------------------------ the stores

    /**
     * Under its path a store is a registry like any other read-only one.
     */
    @Test
    void aStoreIsARegistryOfItsOwn() throws Exception {
        HttpResponse<String> info = get("/r/a/.json");
        assertEquals(200, info.statusCode());
        Map<?, ?> json = new Gson().fromJson(info.body(), Map.class);
        assertEquals(3.0, json.get("nanopubCount"));
        assertEquals(checksumA, json.get("storeChecksum"));
        assertEquals(true, json.get("isReadOnly"));
        assertEquals(checksumA, header(info, "Nanopub-Registry-Store-Checksum"));
        assertEquals("3", header(info, "Nanopub-Registry-Load-Counter"));
        assertNull(header(info, "Nanopub-Registry-Directory"));

        assertEquals(200, get("/r/a/np/" + ac(inA) + ".trig").statusCode());
        assertNotEquals(200, get("/r/b/np/" + ac(inA) + ".trig").statusCode(), "each store serves its own nanopubs only");
        assertTrue(get("/r/a/pubkeys.json").body().contains(pkA));
        assertTrue(get("/r/a/list/" + pkA + ".json").body().contains("checksum"));
        assertTrue(get("/r/a/list/" + pkA + "/$.json").body().contains(ac(inA)));
        assertEquals(200, get("/r/a/list/" + pkA + "/$.jelly").statusCode());
        assertEquals(200, get("/r/a/nanopubs.jelly?afterCounter=0").statusCode());
        assertEquals(200, get("/r/a/style.css").statusCode());
        assertEquals(404, get("/r/a/debug/tasks").statusCode());
    }

    /**
     * What follows a store on its counter, such as Nanopub Query, asks for its headers alone.
     */
    @Test
    void aStoreAnswersAHeadRequestWithItsHeaders() throws Exception {
        HttpResponse<String> resp = send("HEAD", "/r/b/");
        assertEquals(200, resp.statusCode());
        assertEquals("ready", header(resp, "Nanopub-Registry-Status"));
        assertEquals("2", header(resp, "Nanopub-Registry-Load-Counter"));
        assertEquals("4242", header(resp, "Nanopub-Registry-Setup-Id"));
    }

    /**
     * The pages of a store link to each other under the store's path, not to the root, where
     * the directory would answer.
     */
    @Test
    void thePagesOfAStoreLinkWithinTheStore() throws Exception {
        for (String path : List.of("/r/a/", "/r/a/pubkeys", "/r/a/list/" + pkA, "/r/a/list/" + pkA + "/$", "/r/a/nanopubs", "/r/a/np/" + ac(inA))) {
            HttpResponse<String> resp = get(path, "Accept", "text/html");
            assertEquals(200, resp.statusCode(), path);
            assertFalse(resp.body().contains("href=\"/\"") || resp.body().matches("(?s).*href=\"/(?!r/a/)[a-z].*"), path + " links outside its store:\n" + resp.body());
            assertTrue(resp.body().contains("href=\"/r/a/"), path);
        }
    }

    @Test
    void aStoreUrlEndsInASlash() throws Exception {
        HttpResponse<String> resp = get("/r/a");
        assertEquals(308, resp.statusCode());
        assertEquals("/r/a/", header(resp, "Location"));
        assertEquals(307, get("/r/a/np/").statusCode());
        assertEquals("/r/a/", header(get("/r/a/np/"), "Location"));
    }

    @Test
    void anUnknownStoreIsNotFoundAndOneThatIsDownIsUnavailable() throws Exception {
        assertEquals(404, get("/r/nope/").statusCode());
        assertEquals(404, get("/r/nope/np/" + ac(inA)).statusCode());
        assertEquals(503, get("/r/down/").statusCode());
        assertEquals(503, get("/r/down/list/" + pkA + ".json").statusCode());
    }

}
