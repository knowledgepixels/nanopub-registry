package com.knowledgepixels.registry;

import com.knowledgepixels.registry.store.RegistryStore;
import com.knowledgepixels.registry.store.RegistryStores;
import com.knowledgepixels.registry.store.SparqlRegistryStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Keeps the stores of a directory in line with the registry files in a folder, for a
 * directory whose files come and go.
 *
 * <p>
 * With {@code REGISTRY_READ_ONLY_STORE_DIR} set, every {@code <name>.rete} in that folder is
 * a store, served under {@code /r/<name>/}. The folder is looked at every
 * {@code REGISTRY_READ_ONLY_STORE_SCAN_INTERVAL} seconds:
 *
 * <ul>
 *   <li>for a file that is new, a {@code rete serve} is started on a port of this host's
 *       loopback, and once it answers, the store is listed;</li>
 *   <li>for a file that is gone, the store is unlisted and its process stopped;</li>
 *   <li>a file that has another size or modification time than when it was started is
 *       treated as gone and new, and so is one whose process has died.</li>
 * </ul>
 *
 * <p>
 * A file must be complete when it appears under its name: put it there by renaming it, not by
 * writing to it. The stores given by {@code REGISTRY_READ_ONLY_STORES} are served alongside,
 * and win over a file of the same name.
 */
public final class StoreFolder implements AutoCloseable {

    private static final Logger logger = LoggerFactory.getLogger(StoreFolder.class);

    public static final String DIR_ENV = "REGISTRY_READ_ONLY_STORE_DIR";
    public static final String SCAN_ENV = "REGISTRY_READ_ONLY_STORE_SCAN_INTERVAL";
    public static final String BINARY_ENV = "REGISTRY_RETE_BINARY";

    private static final String SUFFIX = ".rete";

    /**
     * The folder whose files are stores, or null if none is set.
     */
    public static String configuredDir() {
        String dir = Utils.getEnv(DIR_ENV, null);
        return dir == null || dir.isBlank() ? null : dir;
    }

    /**
     * How often the folder is looked at, in milliseconds: 30 seconds unless set otherwise.
     */
    public static long scanIntervalMs() {
        return Math.max(1, Long.parseLong(Utils.getEnv(SCAN_ENV, "30"))) * 1000L;
    }

    /**
     * Something that serves a registry file as a store.
     */
    public interface Launcher {

        /**
         * Starts serving a file, and returns once it can be read from.
         *
         * @throws IOException if it could not be started, or did not come up
         */
        Served start(Path file) throws IOException;

    }

    /**
     * A file that is being served.
     */
    public interface Served extends AutoCloseable {

        RegistryStore store();

        /**
         * Whether it is still being served.
         */
        boolean isAlive();

        /**
         * Stops serving it.
         */
        @Override
        void close();

    }

    private record Running(long size, long modified, Served served) {
    }

    private final Path dir;
    private final Launcher launcher;
    private final Map<String, RegistryStore> fixed;
    private final Map<String, Running> running = new TreeMap<>();
    private final Set<String> ignored = new HashSet<>();

    /**
     * @param dir      the folder whose {@code <name>.rete} files are stores
     * @param launcher what serves a file
     * @param fixed    stores that are served whatever the folder holds
     */
    public StoreFolder(Path dir, Launcher launcher, Map<String, RegistryStore> fixed) {
        this.dir = dir;
        this.launcher = launcher;
        this.fixed = new LinkedHashMap<>(fixed);
    }

    /**
     * Brings the stores in line with the files in the folder, and lists them. Nothing here
     * throws: a file that cannot be served is left out and tried again by the next scan, and
     * a folder that cannot be read changes nothing.
     */
    public synchronized void scan() {
        Map<String, Path> files = new TreeMap<>();
        try (Stream<Path> entries = Files.list(dir)) {
            for (Path file : (Iterable<Path>) entries::iterator) {
                String fileName = file.getFileName().toString();
                if (!fileName.endsWith(SUFFIX) || !Files.isRegularFile(file)) {
                    continue;
                }
                String name = fileName.substring(0, fileName.length() - SUFFIX.length());
                if (!ReadOnlyMode.STORE_NAME.matcher(name).matches() || fixed.containsKey(name)) {
                    if (ignored.add(fileName)) {
                        logger.warn("Not serving {}: {}", file, fixed.containsKey(name)
                                ? "a store of that name is configured already"
                                : "the name of a store is made of lower-case letters, digits and hyphens");
                    }
                    continue;
                }
                files.put(name, file);
            }
        } catch (IOException | RuntimeException ex) {
            logger.warn("Could not read the folder of stores {}: {}", dir, ex.getMessage());
            return;
        }

        boolean changed = false;
        for (String name : new ArrayList<>(running.keySet())) {
            Running r = running.get(name);
            Path file = files.get(name);
            String reason = null;
            try {
                if (file == null) {
                    reason = "its file is gone";
                } else if (Files.size(file) != r.size() || Files.getLastModifiedTime(file).toMillis() != r.modified()) {
                    reason = "its file changed";
                } else if (!r.served().isAlive()) {
                    reason = "it is not served any more";
                }
            } catch (IOException ex) {
                reason = "its file cannot be read";
            }
            if (reason != null) {
                logger.info("Store {}: {}; unlisting it", name, reason);
                running.remove(name);
                // Unlisted before it is stopped, so that no request is sent to a store that is going away.
                publish();
                StoreIndex.forget(name);
                r.served().close();
                changed = true;
            }
        }
        for (Map.Entry<String, Path> file : files.entrySet()) {
            if (running.containsKey(file.getKey())) {
                continue;
            }
            try {
                long size = Files.size(file.getValue());
                long modified = Files.getLastModifiedTime(file.getValue()).toMillis();
                Served served = launcher.start(file.getValue());
                running.put(file.getKey(), new Running(size, modified, served));
                logger.info("Store {}: serving {}", file.getKey(), file.getValue());
                changed = true;
            } catch (IOException | RuntimeException ex) {
                logger.warn("Store {}: {} could not be served: {}", file.getKey(), file.getValue(), ex.getMessage());
            }
        }
        if (changed) {
            publish();
        }
        StoreIndex.buildMissing();
    }

    private void publish() {
        Map<String, RegistryStore> stores = new LinkedHashMap<>(fixed);
        running.forEach((name, r) -> stores.put(name, r.served().store()));
        RegistryStores.setNamed(stores);
    }

    /**
     * The names of the stores served from the folder now.
     */
    public synchronized List<String> served() {
        return List.copyOf(running.keySet());
    }

    /**
     * Stops serving every file of the folder.
     */
    @Override
    public synchronized void close() {
        Map<String, Running> stopping = new LinkedHashMap<>(running);
        running.clear();
        publish();
        stopping.forEach((name, r) -> {
            StoreIndex.forget(name);
            r.served().close();
        });
    }

    /**
     * Serves a registry file with {@code rete serve}, as a child process bound to a free port
     * of this host's loopback.
     */
    public static final class ReteLauncher implements Launcher {

        private final String binary;
        private final long startTimeoutMs;

        /**
         * With the binary REGISTRY_RETE_BINARY names, or {@code rete} from the path.
         */
        public ReteLauncher() {
            this(Utils.getEnv(BINARY_ENV, "rete"), 60_000);
        }

        public ReteLauncher(String binary, long startTimeoutMs) {
            this.binary = binary;
            this.startTimeoutMs = startTimeoutMs;
        }

        @Override
        public Served start(Path file) throws IOException {
            int port;
            try (ServerSocket socket = new ServerSocket(0)) {
                port = socket.getLocalPort();
            }
            // rete serve also takes SPARQL updates, which it keeps in a journal next to the
            // file. A store does not change, so updates are locked behind a token nobody has.
            Process process = new ProcessBuilder(binary, "serve", file.toAbsolutePath().toString(), "--bind", "127.0.0.1:" + port,
                    "--token", java.util.UUID.randomUUID().toString())
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            String endpoint = "http://127.0.0.1:" + port + "/sparql";
            long deadline = System.currentTimeMillis() + startTimeoutMs;
            while (!answers(endpoint)) {
                if (!process.isAlive()) {
                    throw new IOException(binary + " serve ended with exit code " + process.exitValue());
                }
                if (System.currentTimeMillis() > deadline) {
                    stop(process);
                    throw new IOException(binary + " serve did not answer within " + startTimeoutMs / 1000 + "s");
                }
                try {
                    Thread.sleep(100);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    stop(process);
                    throw new IOException("interrupted while waiting for " + binary + " serve");
                }
            }
            RegistryStore store = SparqlRegistryStore.forEndpoint(endpoint);
            return new Served() {
                @Override
                public RegistryStore store() {
                    return store;
                }

                @Override
                public boolean isAlive() {
                    return process.isAlive();
                }

                @Override
                public void close() {
                    store.close();
                    stop(process);
                }
            };
        }

        private static boolean answers(String endpoint) {
            try {
                HttpURLConnection c = (HttpURLConnection) URI.create(endpoint + "?query=ASK%20%7B%7D").toURL().openConnection();
                c.setConnectTimeout(500);
                c.setReadTimeout(2000);
                try {
                    return c.getResponseCode() == 200;
                } finally {
                    c.disconnect();
                }
            } catch (IOException ex) {
                return false;
            }
        }

        private static void stop(Process process) {
            process.destroy();
            try {
                if (!process.waitFor(5, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                process.destroyForcibly();
            }
        }

    }

}
