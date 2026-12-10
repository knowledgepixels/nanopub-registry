package com.knowledgepixels.registry;

import com.google.gson.Gson;
import com.knowledgepixels.registry.store.MongoRegistryStore;
import com.knowledgepixels.registry.store.RegistryStores;
import com.knowledgepixels.registry.utils.TestUtils;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Copying the registry files of another directory, which a small HTTP server plays here: it
 * lists its files as a directory does, and serves them with ranges and their hashes as ETags.
 */
class StoreCopiesTest {

    @TempDir
    Path own;

    @TempDir
    Path copies;

    private final FakeStoreLauncher launcher = new FakeStoreLauncher();
    private StoreFolder folder;
    private HttpServer server;
    private String source;

    /**
     * A file the source offers: listed under {@code hash}, served as {@code bytes}.
     */
    private record Offered(String hash, String label, byte[] bytes) {
    }

    private final List<Offered> offered = Collections.synchronizedList(new ArrayList<>());

    /**
     * The requests the source got: method, path, and the Range, If-Range and If-None-Match
     * headers.
     */
    private final List<String> requests = Collections.synchronizedList(new ArrayList<>());

    /**
     * When set, the next answer with a file sends this many bytes of it, and then breaks off.
     */
    private volatile int breakOffAfter = -1;

    private volatile boolean filesAnswer503 = false;
    private volatile boolean declaresDirectory = true;

    @BeforeEach
    void setUp() throws IOException {
        TestUtils.setupFakeEnv().build();
        StoreIndex.clear();
        folder = new StoreFolder(List.of(own, copies), launcher, Map.of(), Runnable::run);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::answer);
        server.start();
        source = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
        folder.close();
        RegistryStores.setNamed(Map.of());
        RegistryStores.set(new MongoRegistryStore());
        StoreIndex.clear();
        TestUtils.setupFakeEnv().reset();
    }

    private void answer(HttpExchange x) throws IOException {
        String path = x.getRequestURI().getPath();
        requests.add(x.getRequestMethod() + " " + path + " range=" + x.getRequestHeaders().getFirst("Range")
                + " if-range=" + x.getRequestHeaders().getFirst("If-Range") + " if-none-match=" + x.getRequestHeaders().getFirst("If-None-Match"));
        try (x) {
            if (path.equals("/.json")) {
                List<Map<String, Object>> stores = new ArrayList<>();
                synchronized (offered) {
                    for (Offered o : offered) {
                        Map<String, Object> store = new LinkedHashMap<>();
                        store.put("name", o.hash());
                        store.put("path", "r/" + o.hash() + "/");
                        store.put("label", o.label());
                        store.put("contentHash", o.hash());
                        store.put("file", "r/" + o.hash() + ".rete");
                        store.put("fileSize", o.bytes().length);
                        store.put("status", "ready");
                        stores.add(store);
                    }
                }
                byte[] json = new Gson().toJson(Map.of("status", "ready", "isReadOnly", true, "isDirectory", true, "stores", stores))
                        .getBytes(StandardCharsets.UTF_8);
                String etag = "\"" + md5(json) + "\"";
                x.getResponseHeaders().add("ETag", etag);
                if (declaresDirectory) {
                    x.getResponseHeaders().add("Nanopub-Registry-Directory", "true");
                }
                if (etag.equals(x.getRequestHeaders().getFirst("If-None-Match"))) {
                    x.sendResponseHeaders(304, -1);
                    return;
                }
                x.sendResponseHeaders(200, json.length);
                x.getResponseBody().write(json);
                return;
            }
            Matcher m = Pattern.compile("/r/([0-9a-f]{32})\\.rete").matcher(path);
            Offered file = null;
            if (m.matches()) {
                synchronized (offered) {
                    file = offered.stream().filter(o -> o.hash().equals(m.group(1))).findFirst().orElse(null);
                }
            }
            if (file == null || filesAnswer503) {
                x.sendResponseHeaders(file == null ? 404 : 503, -1);
                return;
            }
            String etag = "\"" + file.hash() + "\"";
            x.getResponseHeaders().add("ETag", etag);
            x.getResponseHeaders().add("Accept-Ranges", "bytes");
            int from = 0;
            String range = x.getRequestHeaders().getFirst("Range");
            Matcher r = range == null ? null : Pattern.compile("bytes=(\\d+)-").matcher(range);
            if (r != null && r.matches() && etag.equals(x.getRequestHeaders().getFirst("If-Range"))) {
                from = Integer.parseInt(r.group(1));
                x.getResponseHeaders().add("Content-Range", "bytes " + from + "-" + (file.bytes().length - 1) + "/" + file.bytes().length);
                x.sendResponseHeaders(206, file.bytes().length - from);
            } else {
                x.sendResponseHeaders(200, file.bytes().length);
            }
            OutputStream out = x.getResponseBody();
            int cut = breakOffAfter;
            if (cut >= 0) {
                breakOffAfter = -1;
                out.write(file.bytes(), from, cut);
                out.flush();
                // Fewer bytes than announced: the server drops the connection.
                return;
            }
            out.write(file.bytes(), from, file.bytes().length - from);
        } catch (IOException ex) {
            // A connection that is broken off on purpose.
        }
    }

    private static String md5(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /**
     * Has the source offer a file, listed under the hash of its content, as the fake launcher
     * reads it.
     */
    private String offer(String label, String content) {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        offered.add(new Offered(md5(bytes), label, bytes));
        return md5(bytes);
    }

    private StoreCopies copier(long budget) {
        return new StoreCopies(List.of(source), copies, folder, launcher, budget, 0);
    }

    private StoreCopies copier() {
        return copier(1L << 40);
    }

    private long fileRequests() {
        synchronized (requests) {
            return requests.stream().filter(r -> r.startsWith("GET /r/")).count();
        }
    }

    private String ledger() throws IOException {
        return Files.readString(copies.resolve(StoreCopies.LEDGER));
    }

    @Test
    void copiesWhatASourceOffersAndServesIt() throws IOException {
        String hash = offer("liddi", "the registry file of LIDDI");

        copier().run();

        Path copy = copies.resolve(hash + ".rete");
        assertEquals("the registry file of LIDDI", Files.readString(copy), "named by its hash");
        assertEquals(Map.of(copy, hash), folder.served(), "served like any other file, under its hash");
        assertTrue(ledger().contains(hash + " liddi "), "and recorded as held, with the label the source gives it");
        assertEquals(List.of(hash + ".rete.part"), launcher.verified, "checked once, before it was put in place, and not again once served");
        try (var partials = Files.list(copies.resolve(StoreCopies.PARTIAL_DIR))) {
            assertEquals(0, partials.count());
        }
    }

    @Test
    void aFileThisDirectoryServesIsNotCopied() throws IOException {
        Files.writeString(own.resolve("mine.rete"), "the registry file of mine");
        folder.scan();
        String hash = offer("theirs", "the registry file of mine");

        copier().run();

        assertEquals(0, fileRequests());
        assertFalse(Files.exists(copies.resolve(hash + ".rete")));
        assertTrue(ledger().contains(hash + " mine "), "a file of its own that is served and intact is recorded as held too");
    }

    @Test
    void aFileThatWasTakenOutIsNotCopiedAgain() throws IOException {
        String hash = offer("liddi", "the registry file of LIDDI");
        Files.writeString(own.resolve("mine.rete"), "the registry file of mine");
        folder.scan();
        StoreCopies copier = copier();
        copier.run();
        assertEquals(1, fileRequests());

        Files.delete(copies.resolve(hash + ".rete"));
        Files.delete(own.resolve("mine.rete"));
        folder.scan();
        offer("mine", "the registry file of mine");
        copier.run();

        assertEquals(1, fileRequests(), "neither the copy nor the file of its own that were taken out come back");
        assertEquals(Map.of(), folder.served());
    }

    @Test
    void aFileWhoseLineIsTakenOutOfTheLedgerIsCopiedAgain() throws IOException {
        String hash = offer("liddi", "the registry file of LIDDI");
        StoreCopies copier = copier();
        copier.run();
        Files.delete(copies.resolve(hash + ".rete"));
        folder.scan();

        Path ledger = copies.resolve(StoreCopies.LEDGER);
        Files.write(ledger, Files.readAllLines(ledger).stream().filter(line -> !line.startsWith(hash)).toList());
        copier.run();

        assertEquals(2, fileRequests());
        assertEquals(Map.of(copies.resolve(hash + ".rete"), hash), folder.served());
    }

    @Test
    void aHashAddedToTheLedgerKeepsAFileFromBeingCopied() throws IOException {
        String hash = offer("liddi", "the registry file of LIDDI");
        Files.writeString(copies.resolve(StoreCopies.LEDGER), hash + "\n");

        copier().run();

        assertEquals(0, fileRequests());
    }

    @Test
    void nothingIsCopiedWithoutALedgerThatCanBeRead() throws IOException {
        offer("liddi", "the registry file of LIDDI");
        Files.createDirectory(copies.resolve(StoreCopies.LEDGER));

        copier().run();

        assertEquals(List.of(), requests, "without it, a file that was taken out could come back");
    }

    @Test
    void aDownloadThatBreaksOffIsResumed() throws IOException {
        String content = "the registry file of LIDDI, which is somewhat longer than the others";
        String hash = offer("liddi", content);
        breakOffAfter = 10;
        StoreCopies copier = copier();

        copier.run();
        Path part = copies.resolve(StoreCopies.PARTIAL_DIR).resolve(hash + ".rete.part");
        assertEquals(10, Files.size(part), "what came is kept");
        assertEquals(Map.of(), folder.served());

        copier.run();
        assertEquals(content, Files.readString(copies.resolve(hash + ".rete")));
        assertFalse(Files.exists(part));
        assertTrue(requests.contains("GET /r/" + hash + ".rete range=bytes=10- if-range=\"" + hash + "\" if-none-match=null"),
                "the rest is asked for, as long as the file is the same: " + requests);
    }

    @Test
    void aFileThatIsNotWhatItsHashSaysIsNotPutInPlace() throws IOException {
        byte[] bytes = "the registry file of LIDDI".getBytes(StandardCharsets.UTF_8);
        String listed = md5("another file".getBytes(StandardCharsets.UTF_8));
        offered.add(new Offered(listed, "liddi", bytes));
        StoreCopies copier = copier();

        copier.run();
        assertEquals(Map.of(), folder.served());
        assertFalse(Files.exists(copies.resolve(listed + ".rete")));
        assertFalse(Files.exists(copies.resolve(StoreCopies.PARTIAL_DIR).resolve(listed + ".rete.part")));
        assertFalse(Files.exists(copies.resolve(StoreCopies.LEDGER)) && ledger().contains(listed));

        copier.run();
        assertEquals(1, fileRequests(), "not downloaded again within the day");
    }

    @Test
    void aFileThatIsNotIntactIsNotPutInPlace() throws IOException {
        String hash = offer("liddi", "broken registry file");

        copier().run();

        assertEquals(List.of(hash + ".rete.part"), launcher.verified);
        assertEquals(Map.of(), folder.served());
        assertFalse(Files.exists(copies.resolve(hash + ".rete")));
    }

    @Test
    void aSourceThatDoesNotAnswerIsAskedAgainNextTime() throws IOException {
        String hash = offer("liddi", "the registry file of LIDDI");
        filesAnswer503 = true;
        StoreCopies copier = copier();
        copier.run();
        assertEquals(Map.of(), folder.served());

        filesAnswer503 = false;
        copier.run();
        assertEquals(Map.of(copies.resolve(hash + ".rete"), hash), folder.served());
        assertTrue(requests.stream().anyMatch(r -> r.startsWith("GET /.json") && !r.endsWith("if-none-match=null")),
                "the list is asked for with its ETag: " + requests);
    }

    @Test
    void aSourceThatIsNoDirectoryOffersNothing() {
        offer("liddi", "the registry file of LIDDI");
        declaresDirectory = false;

        copier().run();

        assertEquals(0, fileRequests());
    }

    @Test
    void theSmallestFilesAreCopiedFirstAndNoneBeyondTheBudget() throws IOException {
        offer("big", "the registry file that is the bigger one of the two");
        String small = offer("small", "the small registry file");

        copier(40).run();

        assertEquals(Map.of(copies.resolve(small + ".rete"), small), folder.served());
        assertEquals(1, fileRequests(), "the other does not fit into the 40 bytes along with it");
    }

    /**
     * A copy is called by its hash, and what it is about, its card says. A file of another
     * name in the copies folder stays as it is.
     */
    @Test
    void aCopyIsNamedByItsHashAndCalledAsItsCardSays() throws IOException {
        Files.writeString(copies.resolve("liddi.rete"), "a registry file that happens to be called so");
        folder.scan();
        String hash = offer("liddi", "the registry file of LIDDI\ntitle: LIDDI\n");

        copier().run();

        assertEquals("a registry file that happens to be called so", Files.readString(copies.resolve("liddi.rete")));
        assertEquals("the registry file of LIDDI\ntitle: LIDDI\n", Files.readString(copies.resolve(hash + ".rete")));
        assertEquals(hash, RegistryStores.label(hash));
        assertEquals("LIDDI", RegistryStores.card(hash).title());
    }

    @Test
    void aFileInBothFoldersIsServedFromTheFirst() throws IOException {
        Files.writeString(own.resolve("mine.rete"), "the same registry file");
        Files.writeString(copies.resolve("copy.rete"), "the same registry file");

        folder.scan();

        assertEquals(List.of(own.resolve("mine.rete")), List.copyOf(folder.served().keySet()));
    }

    @Test
    void onlyFilesNamedByTheirHashAreOffered() throws IOException {
        String a = "0123456789abcdef0123456789abcdef";
        String json = """
                {"stores": [
                  {"contentHash": "%1$s", "file": "r/%1$s.rete", "fileSize": 10, "label": "../the file"},
                  {"contentHash": "%1$s", "file": "r/elsewhere.rete", "fileSize": 10},
                  {"contentHash": "%1$s", "file": "r/%1$s.rete"},
                  {"contentHash": "%1$s", "file": "r/%1$s.rete", "fileSize": "10"},
                  {"contentHash": "not a hash", "file": "r/not a hash.rete", "fileSize": 10},
                  {"name": "configured", "path": "r/configured/"}
                ]}""".formatted(a);

        List<StoreCopies.Offer> offers = StoreCopies.parseOffers(source, json);

        assertEquals(List.of(new StoreCopies.Offer(a, "_the_file", 10, source + "r/" + a + ".rete", source)), offers);
    }

    @Test
    void labelsAreMadeSafeForTheLedger() {
        String hash = "0123456789abcdef0123456789abcdef";
        assertEquals("liddi-2026.v1", StoreCopies.safeLabel("liddi-2026.v1", hash));
        assertEquals("_etc_passwd", StoreCopies.safeLabel("/etc/passwd", hash));
        assertEquals("hidden", StoreCopies.safeLabel("..hidden", hash));
        assertEquals(hash, StoreCopies.safeLabel("...", hash));
        assertEquals(hash, StoreCopies.safeLabel(null, hash));
        assertEquals(100, StoreCopies.safeLabel("x".repeat(300), hash).length());
    }

}
