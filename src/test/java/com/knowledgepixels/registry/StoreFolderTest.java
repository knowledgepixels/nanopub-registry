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
         * no registry file has none.
         */
        @Override
        public String contentHash(Path file) throws IOException {
            byte[] bytes = Files.readAllBytes(file);
            if (new String(bytes).startsWith("no registry file")) {
                throw new IOException("bad magic");
            }
            try {
                return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("MD5").digest(bytes));
            } catch (java.security.NoSuchAlgorithmException ex) {
                throw new IOException(ex);
            }
        }

        /**
         * A file that says it is broken does not verify.
         */
        @Override
        public void verify(Path file) throws IOException {
            verified.add(file.getFileName().toString());
            if (Files.readString(file).startsWith("broken")) {
                throw new IOException("content hash mismatch");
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

    /**
     * The verifications that wait to be run, for the tests that look at a store before its
     * file is verified. The other tests have them run at once.
     */
    private final List<Runnable> waiting = new ArrayList<>();

    @BeforeEach
    void setUp() {
        TestUtils.setupFakeEnv().build();
        StoreIndex.clear();
        folder = new StoreFolder(dir, launcher, Map.of(), Runnable::run);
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
        // The file itself is what the directory offers for the store, to be read in parts.
        assertEquals(dir.resolve("Workshop 2026.rete"), RegistryStores.file(hash).path());
        assertEquals(Files.size(dir.resolve("Workshop 2026.rete")), RegistryStores.file(hash).size());

        Files.move(dir.resolve("Workshop 2026.rete"), dir.resolve("renamed.rete"));
        folder.scan();
        assertEquals(java.util.Set.of(hash), RegistryStores.named().keySet(), "renamed, it is the same store");
        assertEquals("renamed", RegistryStores.label(hash));
        assertEquals(dir.resolve("renamed.rete"), RegistryStores.file(hash).path());

        Files.delete(dir.resolve("renamed.rete"));
        folder.scan();
        assertNull(RegistryStores.file(hash), "gone with the store");
    }

    /**
     * An operator who does not want to carry the downloads switches the files off: the
     * stores are served as before, and none of them has a file to offer.
     */
    @Test
    void theFilesAreNotOfferedIfSwitchedOff() throws IOException {
        TestUtils.setupFakeEnv().addVariable(StoreFolder.FILES_ENV, "false").build();
        put("one.rete");
        String hash = hashOf("one.rete");
        folder.scan();
        assertEquals(java.util.Set.of(hash), RegistryStores.named().keySet());
        assertNull(RegistryStores.file(hash));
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
     * A file is served before it is verified against the hash it carries, as verifying means
     * reading all of it. One that turns out not to be intact is taken off the list and
     * stopped.
     */
    @Test
    void aFileIsVerifiedWhileItIsServedAndUnlistedIfItIsNotIntact() throws IOException {
        folder.close();
        folder = new StoreFolder(dir, launcher, Map.of(), waiting::add);
        Files.writeString(dir.resolve("a.rete"), "broken");
        put("b.rete");

        folder.scan();
        assertEquals(List.of("a", "b"), listed(), "both are served right away");
        assertEquals(List.of(), launcher.verified);
        assertEquals(2, waiting.size());
        String hashOfA = hashOf("a.rete");
        assertTrue(StoreIndex.isBuilt(hashOfA));

        folder.scan();
        assertEquals(2, waiting.size(), "a verification that waits is not asked for again");

        waiting.forEach(Runnable::run);
        assertEquals(List.of("b"), listed());
        assertEquals(List.of("a.rete"), launcher.stopped);
        assertFalse(StoreIndex.isBuilt(hashOfA));
        assertEquals(Map.of("b.rete", hashOf("b.rete")), folder.served());

        // It is not started and verified over and over, but once it is another file, it is
        // looked at again.
        folder.scan();
        folder.scan();
        assertEquals(List.of("a.rete", "b.rete"), launcher.started);
        assertEquals(1, launcher.verified.stream().filter("a.rete"::equals).count());
        Files.writeString(dir.resolve("a.rete"), "now intact, and of another size");
        folder.scan();
        waiting.get(2).run();
        assertEquals(List.of("a", "b"), listed());
        assertEquals(3, waiting.size());
    }

    /**
     * A file that is gone or replaced by the time its verification is through leaves the
     * stores as they are: the result is about a file that is not served any more.
     */
    @Test
    void aVerificationThatComesLateChangesNothing() throws IOException {
        folder.close();
        folder = new StoreFolder(dir, launcher, Map.of(), waiting::add);
        Files.writeString(dir.resolve("a.rete"), "broken");
        Files.writeString(dir.resolve("b.rete"), "broken too");
        folder.scan();

        Files.writeString(dir.resolve("a.rete"), "replaced by a file that is intact, and of another size");
        Files.delete(dir.resolve("b.rete"));
        folder.scan();
        assertEquals(List.of("a"), listed());
        String hashOfA = hashOf("a.rete");

        // The two verifications of the files as they were, which fail (b.rete is gone, which
        // fails as well), and then the one of the new a.rete.
        assertEquals(3, waiting.size());
        waiting.get(0).run();
        assertEquals(List.of("a"), listed(), "the new file is not taken off the list for what the old one was");
        assertEquals(java.util.Set.of(hashOfA), RegistryStores.named().keySet());
        try {
            waiting.get(1).run();
        } catch (RuntimeException ex) {
            fail("a file that is gone must not make the verification throw", ex);
        }
        waiting.get(2).run();
        assertEquals(List.of("a"), listed());
        assertEquals(List.of("a.rete", "b.rete"), launcher.stopped, "only what the scans stopped");
    }

    /**
     * A file that verified is not verified again when its store is started again.
     */
    @Test
    void aFileIsVerifiedOnce() throws IOException {
        put("a.rete");
        folder.scan();
        launcher.alive.put("a.rete", false);
        folder.scan();

        assertEquals(2, launcher.started.size());
        assertEquals(List.of("a.rete"), launcher.verified);
    }

    /**
     * What is not a registry file at all is not served, and not looked at over and over.
     */
    @Test
    void aFileThatIsNoRegistryFileIsNotServed() throws IOException {
        Files.writeString(dir.resolve("a.rete"), "no registry file");
        put("b.rete");

        folder.scan();
        folder.scan();

        assertEquals(List.of("b"), listed());
        assertEquals(List.of("b.rete"), launcher.started);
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
        folder = new StoreFolder(dir, launcher, Map.of("fixed", fixed), Runnable::run);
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
     * rete info has no machine-readable output. These are the first lines it gives for a file
     * in 0.7.11.
     */
    @Test
    void readsTheContentHashFromWhatReteInfoPrints() {
        String summary = """
                format version: 0x06
                format 0x06 — 228542 bytes, content hash 4c880474fc9241d38164f163d2afd590
                  flags        : named graphs, quad tiles graph-major
                  front        : root 378 B at 128, card region 1631 B (card 0 B, record 1631 B), data at 2791
                  sections     :
                    dict-leaves             2137 + 343          digest d3542aa8bd2d8553cad3b7e2c6848f44
                """;
        assertEquals("4c880474fc9241d38164f163d2afd590", StoreFolder.ReteLauncher.parseContentHash(summary));

        // Nothing else passes for it: not a section digest, not a hash that is cut short, and
        // not the dump of the header that rete printed above this line before 0.5.6.
        assertNull(StoreFolder.ReteLauncher.parseContentHash("format version: 0x06\n    dict-leaves  2137 + 343  digest d3542aa8bd2d8553cad3b7e2c6848f44\n"));
        assertNull(StoreFolder.ReteLauncher.parseContentHash("content hash 4c880474fc9241d3\n"));
        assertNull(StoreFolder.ReteLauncher.parseContentHash("Header06 {\n    flags: 9,\n    content_hash: [\n        76,\n        136,\n    ],\n"));
        assertNull(StoreFolder.ReteLauncher.parseContentHash(""));

        // The length on that line is the one the header states, whatever the file has.
        assertEquals(228542, StoreFolder.ReteLauncher.parseLength(summary));
        assertEquals(-1, StoreFolder.ReteLauncher.parseLength("format version: 0x06\n  front        : root 378 B at 128\n"));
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
        folder = new StoreFolder(dir, new StoreFolder.ReteLauncher(rete, 30_000), Map.of(), Runnable::run);
        folder.scan();

        assertEquals(List.of("real"), listed(), "served, and still served after it verified");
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

        byte[] all = Files.readAllBytes(dir.resolve("real.rete"));
        Files.delete(dir.resolve("real.rete"));
        folder.scan();
        assertEquals(List.of(), listed());
        assertNull(StoreIndex.find(ac));

        // Cut short, the file still carries its hash, but not the length its header states.
        // rete would not open it, and it is not even started.
        Path cut = dir.resolve("cut.tmp");
        Files.write(cut, java.util.Arrays.copyOf(all, all.length - 100));
        Files.move(cut, dir.resolve("cut.rete"), StandardCopyOption.ATOMIC_MOVE);
        IOException refused = assertThrows(IOException.class, () -> new StoreFolder.ReteLauncher(rete, 30_000).contentHash(dir.resolve("cut.rete")));
        assertTrue(refused.getMessage().contains("cut short"), refused.getMessage());
        folder.scan();
        assertEquals(List.of(), listed());
        Files.delete(dir.resolve("cut.rete"));

        // With bytes changed inside, rete serves it, and the verification finds it out.
        byte[] changed = all.clone();
        for (int i = all.length / 2; i < all.length / 2 + 8; i++) {
            changed[i] ^= (byte) 0xff;
        }
        Path damaged = dir.resolve("damaged.tmp");
        Files.write(damaged, changed);
        Files.move(damaged, dir.resolve("damaged.rete"), StandardCopyOption.ATOMIC_MOVE);
        folder.scan();
        assertEquals(List.of(), listed());
        assertEquals(Map.of(), folder.served());
    }

}
