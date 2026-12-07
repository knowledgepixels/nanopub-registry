package com.knowledgepixels.registry;

import com.knowledgepixels.registry.store.MongoRegistryStore;
import com.knowledgepixels.registry.store.RegistryReader;
import com.knowledgepixels.registry.store.RegistryStore;
import com.knowledgepixels.registry.store.RegistryStores;
import com.knowledgepixels.registry.store.SparqlRegistryStore;
import com.knowledgepixels.registry.utils.TestUtils;
import net.trustyuri.TrustyUriUtils;
import org.eclipse.rdf4j.model.Model;
import org.eclipse.rdf4j.rio.RDFFormat;
import org.eclipse.rdf4j.rio.Rio;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.nanopub.Nanopub;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.knowledgepixels.registry.utils.ReadOnlyFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The stores of a directory kept in line with the registry files in a folder.
 */
class StoreFolderTest {

    @TempDir
    Path dir;

    /**
     * Serves any file from memory, and keeps count of what it started and stopped.
     */
    private static final class FakeLauncher implements StoreFolder.Launcher {

        final List<String> started = new ArrayList<>();
        final List<String> stopped = new ArrayList<>();
        final List<String> verified = new ArrayList<>();
        final Map<String, Boolean> alive = new HashMap<>();
        boolean failing = false;

        /**
         * A hash over the bytes of the file, of the length of rete's. A file that says it is
         * broken does not verify.
         */
        @Override
        public String contentHash(Path file) throws IOException {
            verified.add(file.getFileName().toString());
            byte[] bytes = Files.readAllBytes(file);
            if (new String(bytes).startsWith("broken")) {
                throw new IOException("content hash mismatch");
            }
            try {
                return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("MD5").digest(bytes));
            } catch (java.security.NoSuchAlgorithmException ex) {
                throw new IOException(ex);
            }
        }

        @Override
        public StoreFolder.Served start(Path file) throws IOException {
            if (failing) {
                throw new IOException("did not come up");
            }
            String name = file.getFileName().toString();
            started.add(name);
            alive.put(name, true);
            RegistryStore store;
            try {
                store = new SparqlRegistryStore(repository(build(options(2), List.of(simple(KEY1, "in " + name)))), 0);
            } catch (Exception ex) {
                throw new IOException(ex);
            }
            return new StoreFolder.Served() {
                @Override
                public RegistryStore store() {
                    return store;
                }

                @Override
                public boolean isAlive() {
                    return alive.get(name);
                }

                @Override
                public void close() {
                    stopped.add(name);
                    store.close();
                }
            };
        }

    }

    private final FakeLauncher launcher = new FakeLauncher();
    private StoreFolder folder;

    @BeforeEach
    void setUp() {
        TestUtils.setupFakeEnv().build();
        StoreIndex.clear();
        folder = new StoreFolder(dir, launcher, Map.of());
    }

    @AfterEach
    void tearDown() {
        folder.close();
        RegistryStores.setNamed(Map.of());
        RegistryStores.set(new MongoRegistryStore());
        StoreIndex.clear();
        TestUtils.setupFakeEnv().reset();
    }

    /**
     * Puts a file into the folder whose content, and so its hash, follows from its name.
     */
    private void put(String fileName) throws IOException {
        Files.writeString(dir.resolve(fileName), "the registry file " + fileName);
    }

    /**
     * The labels of the stores listed now, in the order they are listed in.
     */
    private static List<String> listed() {
        return RegistryStores.named().keySet().stream().map(name -> RegistryStores.label(name) == null ? name : RegistryStores.label(name)).sorted().toList();
    }

    private String hashOf(String fileName) throws IOException {
        return launcher.contentHash(dir.resolve(fileName));
    }

    @Test
    void everyReteFileIsAStore() throws IOException {
        put("b.rete");
        put("a.rete");
        put("notes.txt");
        put(".rete");
        Files.createDirectory(dir.resolve("c.rete"));

        folder.scan();

        assertEquals(List.of("a", "b"), listed());
        assertEquals(Map.of("a.rete", hashOf("a.rete"), "b.rete", hashOf("b.rete")), folder.served());
        assertTrue(StoreIndex.isBuilt(hashOf("a.rete")) && StoreIndex.isBuilt(hashOf("b.rete")), "and the stores can be looked up by nanopub");

        folder.scan();
        assertEquals(2, launcher.started.size(), "a file that is served is left alone");
    }

    /**
     * A store is named by the content hash of its file, not by the name of the file: the same
     * file has the same path wherever it is served, and whatever it is called there. The name
     * of the file is its label.
     */
    @Test
    void aStoreIsNamedByTheHashOfItsFile() throws IOException {
        put("Workshop 2026.rete");
        String hash = hashOf("Workshop 2026.rete");
        folder.scan();

        assertEquals(java.util.Set.of(hash), RegistryStores.named().keySet());
        assertTrue(hash.matches("[0-9a-f]{32}"));
        assertTrue(ReadOnlyMode.STORE_NAME.matcher(hash).matches(), "a name a live registry accepts in a path");
        assertEquals("Workshop 2026", RegistryStores.label(hash), "any file name will do, as it is not part of a path");

        Files.move(dir.resolve("Workshop 2026.rete"), dir.resolve("renamed.rete"));
        folder.scan();
        assertEquals(java.util.Set.of(hash), RegistryStores.named().keySet(), "renamed, it is the same store");
        assertEquals("renamed", RegistryStores.label(hash));
    }

    /**
     * The same file under two names is one store.
     */
    @Test
    void theSameFileTwiceIsServedOnce() throws IOException {
        put("a.rete");
        Files.copy(dir.resolve("a.rete"), dir.resolve("copy.rete"));

        folder.scan();
        folder.scan();

        assertEquals(1, RegistryStores.named().size());
        assertEquals(1, launcher.started.size());

        Files.delete(dir.resolve("a.rete"));
        folder.scan();
        folder.scan();
        assertEquals(List.of("copy"), listed(), "and with the one gone, the other is served");
    }

    /**
     * A file that does not verify against the hash it carries, as one that was cut short on
     * the way, is not served under that hash.
     */
    @Test
    void aFileThatIsNotIntactIsNotServed() throws IOException {
        Files.writeString(dir.resolve("a.rete"), "broken");
        put("b.rete");

        folder.scan();

        assertEquals(List.of("b"), listed());
        assertEquals(List.of("b.rete"), launcher.started);

        // It is not verified over and over, but once it is another file, it is looked at again.
        folder.scan();
        assertEquals(1, launcher.verified.stream().filter("a.rete"::equals).count());
        Files.writeString(dir.resolve("a.rete"), "now intact, and of another size");
        folder.scan();
        assertEquals(List.of("a", "b"), listed());
    }

    @Test
    void aFileThatAppearsIsServedAndOneThatIsGoneIsStopped() throws IOException {
        put("a.rete");
        folder.scan();

        put("b.rete");
        folder.scan();
        assertEquals(List.of("a", "b"), listed());

        String hashOfA = hashOf("a.rete");
        Files.delete(dir.resolve("a.rete"));
        folder.scan();
        assertEquals(List.of("b"), listed());
        assertEquals(List.of("a.rete"), launcher.stopped);
        assertFalse(StoreIndex.isBuilt(hashOfA));
    }

    /**
     * A file replaced under its name is another file: the store it was is gone, and it is
     * served as another store, under its own hash.
     */
    @Test
    void aFileThatChangedIsAnotherStore() throws IOException {
        put("a.rete");
        folder.scan();
        String before = hashOf("a.rete");

        Path replacement = dir.resolve("a.rete.tmp");
        Files.writeString(replacement, "another registry file, of another size");
        Files.move(replacement, dir.resolve("a.rete"), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        folder.scan();

        assertEquals(List.of("a.rete", "a.rete"), launcher.started);
        assertEquals(List.of("a.rete"), launcher.stopped);
        assertEquals(List.of("a"), listed());
        assertNotEquals(before, hashOf("a.rete"));
        assertEquals(java.util.Set.of(hashOf("a.rete")), RegistryStores.named().keySet());

        Files.setLastModifiedTime(dir.resolve("a.rete"), FileTime.fromMillis(System.currentTimeMillis() + 60_000));
        folder.scan();
        assertEquals(3, launcher.started.size(), "with another modification time it is looked at again");
        assertEquals(java.util.Set.of(hashOf("a.rete")), RegistryStores.named().keySet(), "and is the same store if it is the same file");
    }

    @Test
    void aStoreThatIsNotServedAnyMoreIsStartedAgain() throws IOException {
        put("a.rete");
        folder.scan();

        launcher.alive.put("a.rete", false);
        folder.scan();

        assertEquals(2, launcher.started.size());
        assertEquals(List.of("a"), listed());
    }

    @Test
    void aFileThatCannotBeServedIsTriedAgain() throws IOException {
        put("a.rete");
        launcher.failing = true;
        folder.scan();
        assertEquals(List.of(), listed());

        launcher.failing = false;
        folder.scan();
        assertEquals(List.of("a"), listed());
    }

    /**
     * The stores configured by their endpoints are served alongside the files of the folder,
     * under the names they are given.
     */
    @Test
    void configuredStoresAreServedAlongside() throws Exception {
        folder.close();
        RegistryStore fixed = new SparqlRegistryStore(repository(build(options(2), List.of(simple(KEY2, "fixed")))), 0);
        folder = new StoreFolder(dir, launcher, Map.of("fixed", fixed));
        put("fixed.rete");
        put("ok-1.rete");

        folder.scan();

        assertEquals(List.of("fixed", "fixed", "ok-1"), listed(), "the configured one by its name, the files by their labels");
        assertSame(fixed, RegistryStores.named().get("fixed"));
        assertNull(RegistryStores.label("fixed"));
        assertEquals(3, RegistryStores.named().size());
        fixed.close();
    }

    @Test
    void closingStopsEveryStoreOfTheFolder() throws IOException {
        put("a.rete");
        put("b.rete");
        folder.scan();

        folder.close();

        assertEquals(List.of("a.rete", "b.rete"), launcher.stopped);
        assertEquals(List.of(), listed());
        assertEquals(Map.of(), folder.served());
    }

    /**
     * rete info has no machine-readable output, and what it prints changed in 0.5.6. These
     * are the first lines it gives for the same file in 0.5.0 and in 0.7.11.
     */
    @Test
    void readsTheContentHashFromEitherFormOfReteInfo() {
        String hash = "4c880474fc9241d38164f163d2afd590";
        String debugDump = """
                format version: 0x06
                Header06 {
                    flags: 9,
                    content_hash: [
                        76,
                        136,
                        4,
                        116,
                        252,
                        146,
                        65,
                        211,
                        129,
                        100,
                        241,
                        99,
                        210,
                        175,
                        213,
                        144,
                    ],
                    file_len: 228542,
                    root_len: 378,
                """;
        String summary = """
                format version: 0x06
                format 0x06 — 228542 bytes, content hash 4c880474fc9241d38164f163d2afd590
                  flags        : named graphs, quad tiles graph-major
                  front        : root 378 B at 128, card region 1631 B (card 0 B, record 1631 B), data at 2791
                  sections     :
                    dict-leaves             2137 + 343          digest d3542aa8bd2d8553cad3b7e2c6848f44
                """;
        assertEquals(hash, StoreFolder.ReteLauncher.parseContentHash(debugDump));
        assertEquals(hash, StoreFolder.ReteLauncher.parseContentHash(summary));
        // With --raw, 0.5.6 and later print both; they say the same.
        assertEquals(hash, StoreFolder.ReteLauncher.parseContentHash(summary + debugDump));

        // Nothing that is not a hash of 16 bytes passes for one: a section digest is not it,
        // and neither is a list that is too short or holds something else than bytes.
        assertNull(StoreFolder.ReteLauncher.parseContentHash("format version: 0x06\n    dict-leaves  2137 + 343  digest d3542aa8bd2d8553cad3b7e2c6848f44\n"));
        assertNull(StoreFolder.ReteLauncher.parseContentHash("content hash 4c880474fc9241d3\n"));
        assertNull(StoreFolder.ReteLauncher.parseContentHash("content_hash: [76, 136, 4],\n"));
        assertNull(StoreFolder.ReteLauncher.parseContentHash("content_hash: [76, 136, 4, 116, 252, 146, 65, 211, 129, 100, 241, 99, 210, 175, 213, 300],\n"));
        assertNull(StoreFolder.ReteLauncher.parseContentHash(""));
    }

    /**
     * With the real thing: a registry file built and served by the rete binary, started and
     * stopped by the folder. Run with {@code -Drete.binary=/path/to/rete}.
     */
    @Test
    @EnabledIfSystemProperty(named = "rete.binary", matches = ".+")
    void servesAFileWithTheReteBinary() throws Exception {
        String rete = System.getProperty("rete.binary");
        Nanopub np = simple(KEY1, "served by rete", TYPE_A);
        Model model = build(options(2), List.of(np));
        Path nq = dir.resolve("in.nq");
        try (OutputStream out = Files.newOutputStream(nq)) {
            Rio.write(model, out, RDFFormat.NQUADS);
        }
        Path built = dir.resolve("built.tmp");
        Process build = new ProcessBuilder(rete, "build", nq.toString(), "-o", built.toString()).inheritIO().start();
        assertEquals(0, build.waitFor());
        Files.move(built, dir.resolve("real.rete"), StandardCopyOption.ATOMIC_MOVE);

        folder.close();
        folder = new StoreFolder(dir, new StoreFolder.ReteLauncher(rete, 30_000), Map.of());
        folder.scan();

        assertEquals(List.of("real"), listed());
        // The store is named by the 16 bytes that follow the magic and the format version at
        // the start of the file, which is where rete keeps the content hash.
        byte[] header = java.util.Arrays.copyOf(Files.readAllBytes(dir.resolve("real.rete")), 24);
        assertEquals("RETE", new String(header, 0, 4));
        String hash = java.util.HexFormat.of().formatHex(header, 8, 24);
        assertEquals(java.util.Set.of(hash), RegistryStores.named().keySet());
        String ac = TrustyUriUtils.getArtifactCode(np.getUri().stringValue());
        try (RegistryReader reader = RegistryStores.named().get(hash).reader()) {
            assertEquals(1, reader.nanopubCount());
            assertTrue(reader.hasNanopub(ac));
            assertNotNull(reader.storeChecksum());
        }
        assertEquals(hash, StoreIndex.find(ac));

        // Cut short, the file does not verify against the hash it carries, and is not served.
        byte[] all = Files.readAllBytes(dir.resolve("real.rete"));
        Path cut = dir.resolve("cut.tmp");
        Files.write(cut, java.util.Arrays.copyOf(all, all.length - 100));
        Files.move(cut, dir.resolve("cut.rete"), StandardCopyOption.ATOMIC_MOVE);
        folder.scan();
        assertEquals(List.of("real"), listed());

        Files.delete(dir.resolve("real.rete"));
        folder.scan();
        assertEquals(List.of(), listed());
        assertNull(StoreIndex.find(ac));
    }

}
