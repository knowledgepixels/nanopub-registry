package com.knowledgepixels.registry;

import com.knowledgepixels.registry.store.RegistryStore;
import com.knowledgepixels.registry.store.SparqlRegistryStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.knowledgepixels.registry.utils.ReadOnlyFixtures.*;

/**
 * Serves any file from memory, and keeps count of what it started and stopped.
 */
final class FakeStoreLauncher implements StoreFolder.Launcher {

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

    /**
     * The card is in the lines of the file that start with "title: " and "description: ". A
     * file that says its card cannot be read has none that can be.
     */
    @Override
    public com.knowledgepixels.registry.store.RegistryStores.StoreCard card(Path file) throws IOException {
        String title = null;
        String description = null;
        for (String line : Files.readAllLines(file)) {
            if (line.equals("card cannot be read")) {
                throw new IOException("no card");
            }
            if (line.startsWith("title: ")) {
                title = line.substring(7);
            } else if (line.startsWith("description: ")) {
                description = line.substring(13);
            }
        }
        return title == null && description == null ? null : new com.knowledgepixels.registry.store.RegistryStores.StoreCard(title, description, null, null);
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
