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
        final Map<String, Boolean> alive = new HashMap<>();
        boolean failing = false;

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

    private void put(String fileName) throws IOException {
        Files.writeString(dir.resolve(fileName), "a registry file");
    }

    private static List<String> listed() {
        return List.copyOf(RegistryStores.named().keySet());
    }

    @Test
    void everyReteFileIsAStore() throws IOException {
        put("b.rete");
        put("a.rete");
        put("notes.txt");
        Files.createDirectory(dir.resolve("c.rete"));

        folder.scan();

        assertEquals(List.of("a", "b"), listed(), "by name, whatever the order in the folder");
        assertEquals(List.of("a", "b"), folder.served());
        assertTrue(StoreIndex.isBuilt("a") && StoreIndex.isBuilt("b"), "and the stores can be looked up by nanopub");

        folder.scan();
        assertEquals(2, launcher.started.size(), "a file that is served is left alone");
    }

    @Test
    void aFileThatAppearsIsServedAndOneThatIsGoneIsStopped() throws IOException {
        put("a.rete");
        folder.scan();

        put("b.rete");
        folder.scan();
        assertEquals(List.of("a", "b"), listed());

        Files.delete(dir.resolve("a.rete"));
        folder.scan();
        assertEquals(List.of("b"), listed());
        assertEquals(List.of("a.rete"), launcher.stopped);
        assertFalse(StoreIndex.isBuilt("a"));
    }

    /**
     * A file replaced under its name holds other nanopubs: the store is started anew, with an
     * index of its own.
     */
    @Test
    void aFileThatChangedIsServedAnew() throws IOException {
        put("a.rete");
        folder.scan();

        Path replacement = dir.resolve("a.rete.tmp");
        Files.writeString(replacement, "another registry file, of another size");
        Files.move(replacement, dir.resolve("a.rete"), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        folder.scan();

        assertEquals(List.of("a.rete", "a.rete"), launcher.started);
        assertEquals(List.of("a.rete"), launcher.stopped);
        assertEquals(List.of("a"), listed());

        Files.setLastModifiedTime(dir.resolve("a.rete"), FileTime.fromMillis(System.currentTimeMillis() + 60_000));
        folder.scan();
        assertEquals(3, launcher.started.size(), "another modification time is another file, too");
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
     * The name of a store is part of its URL, so a file whose name cannot be one is not
     * served. Neither is one named like a store that is configured by its endpoint.
     */
    @Test
    void filesWithNamesThatCannotBeUsedAreNotServed() throws Exception {
        folder.close();
        RegistryStore fixed = new SparqlRegistryStore(repository(build(options(2), List.of(simple(KEY2, "fixed")))), 0);
        folder = new StoreFolder(dir, launcher, Map.of("fixed", fixed));
        put("Upper.rete");
        put("with_underscore.rete");
        put("fixed.rete");
        put("ok-1.rete");

        folder.scan();

        assertEquals(List.of("fixed", "ok-1"), listed());
        assertSame(fixed, RegistryStores.named().get("fixed"));
        assertEquals(List.of("ok-1.rete"), launcher.started);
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
        String ac = TrustyUriUtils.getArtifactCode(np.getUri().stringValue());
        try (RegistryReader reader = RegistryStores.named().get("real").reader()) {
            assertEquals(1, reader.nanopubCount());
            assertTrue(reader.hasNanopub(ac));
            assertNotNull(reader.storeChecksum());
        }
        assertEquals("real", StoreIndex.find(ac));

        Files.delete(dir.resolve("real.rete"));
        folder.scan();
        assertEquals(List.of(), listed());
        assertNull(StoreIndex.find(ac));
    }

}
