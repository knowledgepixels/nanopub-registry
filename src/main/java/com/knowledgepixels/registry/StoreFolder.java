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
 * With {@code REGISTRY_READ_ONLY_STORE_DIR} set, every {@code .rete} file in that folder is a
 * store. It is served under {@code /r/<hash>/}, where the hash is the content hash that rete
 * keeps in the header of the file, in hex, and it is labelled with the name of the file. A
 * path so names a file, not a place for one: the same file has the same path on every
 * directory that serves it, a copy of it can be checked against its path, and two files never
 * clash over a name. The folder is looked at every
 * {@code REGISTRY_READ_ONLY_STORE_SCAN_INTERVAL} seconds:
 *
 * <ul>
 *   <li>a file that is new is verified against its hash, a {@code rete serve} is started for
 *       it on a port of this host's loopback, and once it answers, the store is listed;</li>
 *   <li>for a file that is gone, the store is unlisted and its process stopped;</li>
 *   <li>a file that has another size or modification time than when it was started is
 *       treated as gone and new, and so is one whose process has died.</li>
 * </ul>
 *
 * <p>
 * A file must be complete when it appears under its name: put it there by renaming it, not by
 * writing to it; one that is not intact is not served. The same file under two names is
 * served once. The stores given by {@code REGISTRY_READ_ONLY_STORES} are served alongside,
 * under the names they are given.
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
         * Checks that a file is intact, and gives the content hash it carries: what the store
         * is named by.
         *
         * @return the hash in lower-case hex
         * @throws IOException if the file is not a registry file, or not intact
         */
        String contentHash(Path file) throws IOException;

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

    private record Running(long size, long modified, String hash, String label, Served served) {
    }

    private final Path dir;
    private final Launcher launcher;
    private final Map<String, RegistryStore> fixed;
    /**
     * What is served, by file name.
     */
    private final Map<String, Running> running = new TreeMap<>();
    private final Set<String> ignored = new HashSet<>();

    /**
     * The files that did not verify, by file name, with the size and modification time they
     * had then: such a file is not looked at again until it is another one.
     */
    private final Map<String, long[]> notIntact = new TreeMap<>();

    /**
     * @param dir      the folder whose {@code .rete} files are stores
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
                if (fileName.endsWith(SUFFIX) && fileName.length() > SUFFIX.length() && Files.isRegularFile(file)) {
                    files.put(fileName, file);
                }
            }
        } catch (IOException | RuntimeException ex) {
            logger.warn("Could not read the folder of stores {}: {}", dir, ex.getMessage());
            return;
        }
        ignored.retainAll(files.keySet());
        notIntact.keySet().retainAll(files.keySet());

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
                logger.info("Store {} ({}): {}; unlisting it", r.hash(), name, reason);
                running.remove(name);
                ignored.remove(name);
                // Unlisted before it is stopped, so that no request is sent to a store that is going away.
                publish();
                StoreIndex.forget(r.hash());
                r.served().close();
                changed = true;
            }
        }
        for (Map.Entry<String, Path> file : files.entrySet()) {
            String fileName = file.getKey();
            if (running.containsKey(fileName)) {
                continue;
            }
            try {
                long size = Files.size(file.getValue());
                long modified = Files.getLastModifiedTime(file.getValue()).toMillis();
                long[] failed = notIntact.get(fileName);
                if (failed != null && failed[0] == size && failed[1] == modified) {
                    continue;
                }
                String hash;
                try {
                    hash = launcher.contentHash(file.getValue());
                    notIntact.remove(fileName);
                } catch (IOException ex) {
                    logger.warn("Not serving {}: {}", file.getValue(), ex.getMessage());
                    notIntact.put(fileName, new long[]{size, modified});
                    continue;
                }
                String other = fixed.containsKey(hash) ? "a configured store" : running.entrySet().stream()
                        .filter(e -> e.getValue().hash().equals(hash)).map(Map.Entry::getKey).findFirst().orElse(null);
                if (other != null) {
                    if (ignored.add(fileName)) {
                        logger.warn("Not serving {}: it is the same file as {}, which is served as {}", file.getValue(), other, hash);
                    }
                    continue;
                }
                Served served = launcher.start(file.getValue());
                String label = fileName.substring(0, fileName.length() - SUFFIX.length());
                running.put(fileName, new Running(size, modified, hash, label, served));
                logger.info("Store {}: serving {}", hash, file.getValue());
                changed = true;
            } catch (IOException | RuntimeException ex) {
                logger.warn("{} could not be served: {}", file.getValue(), ex.getMessage());
            }
        }
        if (changed) {
            publish();
        }
        StoreIndex.buildMissing();
    }

    private void publish() {
        Map<String, RegistryStore> stores = new LinkedHashMap<>(fixed);
        Map<String, String> labels = new LinkedHashMap<>();
        running.forEach((fileName, r) -> {
            stores.put(r.hash(), r.served().store());
            labels.put(r.hash(), r.label());
        });
        RegistryStores.setNamed(stores, labels);
    }

    /**
     * The files served from the folder now: their content hashes, which the stores are named
     * by, by file name.
     */
    public synchronized Map<String, String> served() {
        Map<String, String> served = new TreeMap<>();
        running.forEach((fileName, r) -> served.put(fileName, r.hash()));
        return served;
    }

    /**
     * Stops serving every file of the folder.
     */
    @Override
    public synchronized void close() {
        Map<String, Running> stopping = new LinkedHashMap<>(running);
        running.clear();
        publish();
        stopping.forEach((fileName, r) -> {
            StoreIndex.forget(r.hash());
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

        /**
         * Has rete verify the file against the content hash in its header, and reads the hash.
         */
        @Override
        public String contentHash(Path file) throws IOException {
            run("verify", file);
            String hash = parseContentHash(run("info", file));
            if (hash == null) {
                throw new IOException(binary + " info did not give a content hash of 16 bytes for " + file);
            }
            return hash;
        }

        // What rete info prints from 0.5.6 on: "format 0x06 — 228542 bytes, content hash 4c88…d590".
        private static final java.util.regex.Pattern SUMMARY_HASH = java.util.regex.Pattern.compile("content hash\\s+([0-9a-f]{32})\\b");
        // What it printed up to 0.5.5, and still prints with --raw: the header as Rust Debug
        // output, with the hash as a list of 16 byte values.
        private static final java.util.regex.Pattern DEBUG_HASH = java.util.regex.Pattern.compile("content_hash:\\s*\\[([^\\]]*)\\]");

        /**
         * The content hash in what {@code rete info} printed, as 32 hex characters, or null if
         * there is none of 16 bytes in it. rete has no machine-readable output for this, and
         * changed what it prints in 0.5.6, so both forms are read.
         */
        static String parseContentHash(String infoOutput) {
            java.util.regex.Matcher summary = SUMMARY_HASH.matcher(infoOutput);
            if (summary.find()) {
                return summary.group(1);
            }
            java.util.regex.Matcher debug = DEBUG_HASH.matcher(infoOutput);
            if (!debug.find()) {
                return null;
            }
            StringBuilder hex = new StringBuilder();
            for (String b : debug.group(1).split(",")) {
                if (b.isBlank()) {
                    continue;
                }
                try {
                    int value = Integer.parseInt(b.trim());
                    if (value < 0 || value > 255) {
                        return null;
                    }
                    hex.append(String.format("%02x", value));
                } catch (NumberFormatException ex) {
                    return null;
                }
            }
            return hex.length() == 32 ? hex.toString() : null;
        }

        private String run(String command, Path file) throws IOException {
            Process process = new ProcessBuilder(binary, command, file.toAbsolutePath().toString()).redirectErrorStream(true).start();
            String output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            try {
                if (!process.waitFor(5, TimeUnit.MINUTES)) {
                    process.destroyForcibly();
                    throw new IOException(binary + " " + command + " did not finish for " + file);
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                process.destroyForcibly();
                throw new IOException("interrupted while waiting for " + binary + " " + command);
            }
            if (process.exitValue() != 0) {
                throw new IOException(binary + " " + command + " failed for " + file + ": " + output.strip());
            }
            return output;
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
