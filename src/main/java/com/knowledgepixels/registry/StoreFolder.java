package com.knowledgepixels.registry;

import com.knowledgepixels.registry.store.RegistryStore;
import com.knowledgepixels.registry.store.RegistryStores;
import com.knowledgepixels.registry.store.SparqlRegistryStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InterruptedIOException;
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
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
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
 *   <li>for a file that is new, a {@code rete serve} is started on a port of this host's
 *       loopback, and once it answers, the store is listed;</li>
 *   <li>for a file that is gone, the store is unlisted and its process stopped;</li>
 *   <li>a file that has another size or modification time than when it was started is
 *       treated as gone and new, and so is one whose process has died.</li>
 * </ul>
 *
 * <p>
 * A file must be complete when it appears under its name: put it there by renaming it, not by
 * writing to it. One that has not the length its header states is not served at all. Whether
 * a file is what its hash says is checked while it is served already, one file at a time, as
 * that means reading all of it and takes minutes for a large one: a file that turns out not to
 * be intact is unlisted and stopped, and not looked at again until it is another file. The
 * same file under two names is served once. The stores given by
 * {@code REGISTRY_READ_ONLY_STORES} are served alongside, under the names they are given.
 *
 * <p>
 * The files of a second folder, the one {@link StoreCopies} copies the files of other
 * directories into ({@code REGISTRY_READ_ONLY_STORE_COPY_DIR}), are served in the same way. A
 * file that is in both is served from the first.
 */
public final class StoreFolder implements AutoCloseable {

    private static final Logger logger = LoggerFactory.getLogger(StoreFolder.class);

    public static final String DIR_ENV = "REGISTRY_READ_ONLY_STORE_DIR";
    public static final String SCAN_ENV = "REGISTRY_READ_ONLY_STORE_SCAN_INTERVAL";
    public static final String BINARY_ENV = "REGISTRY_RETE_BINARY";

    /**
     * Whether the files are offered as they are, next to the stores served from them (see
     * {@link StoreFilePage}): they are, unless this is {@code false}.
     */
    public static final String FILES_ENV = "REGISTRY_READ_ONLY_STORE_FILES";

    private static final String SUFFIX = ".rete";

    /**
     * The folder whose files are stores, or null if none is set.
     */
    public static String configuredDir() {
        String dir = Utils.getEnv(DIR_ENV, null);
        return dir == null || dir.isBlank() ? null : dir;
    }

    /**
     * The folders whose files are stores: the one of {@link #DIR_ENV}, and the one copies of
     * the files of other directories are kept in ({@link StoreCopies#COPY_DIR_ENV}), those
     * that are set.
     */
    public static List<Path> configuredDirs() {
        List<Path> dirs = new ArrayList<>();
        if (configuredDir() != null) {
            dirs.add(Path.of(configuredDir()));
        }
        if (StoreCopies.configuredCopyDir() != null) {
            dirs.add(StoreCopies.configuredCopyDir());
        }
        return dirs;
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
         * Gives the content hash a file carries, which is what the store is named by. This
         * reads the start of the file only, and does not tell whether the file is intact.
         *
         * @return the hash in lower-case hex
         * @throws IOException if the file is not a registry file
         */
        String contentHash(Path file) throws IOException;

        /**
         * Checks that a file is what the content hash it carries says. This reads the whole
         * file, and may take long.
         *
         * @throws IOException            if the file is not intact
         * @throws InterruptedIOException if the check was interrupted, which says nothing
         *                                about the file
         */
        void verify(Path file) throws IOException;

        /**
         * Starts serving a file, and returns once it can be read from.
         *
         * @throws IOException if it could not be started, or did not come up
         */
        Served start(Path file) throws IOException;

        /**
         * Reads what a file says about itself in its Dataset Card. This reads the start of the
         * file only.
         *
         * @return the card, or null if the file has none
         * @throws IOException if it cannot be read
         */
        default RegistryStores.StoreCard card(Path file) throws IOException {
            return null;
        }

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

    private record Running(long size, long modified, String hash, String label, RegistryStores.StoreCard card, Served served) {
    }

    private final List<Path> dirs;
    private final Launcher launcher;
    private final Map<String, RegistryStore> fixed;
    /**
     * What is served, by file.
     */
    private final Map<Path, Running> running = new TreeMap<>();
    private final Set<Path> ignored = new HashSet<>();

    /**
     * The files that did not verify, with the size and modification time they had then: such
     * a file is not looked at again until it is another one.
     */
    private final Map<Path, long[]> notIntact = new TreeMap<>();

    /**
     * The files that verified, in the same way: such a file is not verified again when it is
     * started again.
     */
    private final Map<Path, long[]> intact = new TreeMap<>();

    /**
     * The files whose verification is waiting or under way, in the same way.
     */
    private final Map<Path, long[]> verifying = new TreeMap<>();

    private final Executor verifier;
    private final ExecutorService ownVerifier;

    /**
     * A folder that verifies its files one at a time, on a thread of its own.
     *
     * @param dir      the folder whose {@code .rete} files are stores
     * @param launcher what serves a file
     * @param fixed    stores that are served whatever the folder holds
     */
    public StoreFolder(Path dir, Launcher launcher, Map<String, RegistryStore> fixed) {
        this(List.of(dir), launcher, fixed);
    }

    /**
     * Folders that verify their files one at a time, on a thread of their own.
     *
     * @param dirs     the folders whose {@code .rete} files are stores; a file in two of them
     *                 is served from the first
     * @param launcher what serves a file
     * @param fixed    stores that are served whatever the folders hold
     */
    public StoreFolder(List<Path> dirs, Launcher launcher, Map<String, RegistryStore> fixed) {
        this(dirs, launcher, fixed, Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "store-verifier");
            thread.setDaemon(true);
            return thread;
        }), true);
    }

    /**
     * @param verifier what runs the verification of a file that is served
     */
    public StoreFolder(Path dir, Launcher launcher, Map<String, RegistryStore> fixed, Executor verifier) {
        this(List.of(dir), launcher, fixed, verifier, false);
    }

    /**
     * @param verifier what runs the verification of a file that is served
     */
    public StoreFolder(List<Path> dirs, Launcher launcher, Map<String, RegistryStore> fixed, Executor verifier) {
        this(dirs, launcher, fixed, verifier, false);
    }

    private StoreFolder(List<Path> dirs, Launcher launcher, Map<String, RegistryStore> fixed, Executor verifier, boolean own) {
        this.dirs = List.copyOf(dirs);
        this.launcher = launcher;
        this.fixed = new LinkedHashMap<>(fixed);
        this.verifier = verifier;
        this.ownVerifier = own ? (ExecutorService) verifier : null;
    }

    /**
     * Brings the stores in line with the files in the folder, and lists them. Nothing here
     * throws: a file that cannot be served is left out and tried again by the next scan, and
     * a folder that cannot be read changes nothing.
     */
    public synchronized void scan() {
        // The files of the first folder first, each folder's in the order of their names: of
        // two copies of a file, the first is served.
        Set<Path> files = new java.util.LinkedHashSet<>();
        for (Path dir : dirs) {
            Set<Path> inDir = new java.util.TreeSet<>();
            try (Stream<Path> entries = Files.list(dir)) {
                for (Path file : (Iterable<Path>) entries::iterator) {
                    String fileName = file.getFileName().toString();
                    if (fileName.endsWith(SUFFIX) && fileName.length() > SUFFIX.length() && Files.isRegularFile(file)) {
                        inDir.add(file);
                    }
                }
            } catch (IOException | RuntimeException ex) {
                logger.warn("Could not read the folder of stores {}: {}", dir, ex.getMessage());
                return;
            }
            files.addAll(inDir);
        }
        ignored.retainAll(files);
        notIntact.keySet().retainAll(files);
        intact.keySet().retainAll(files);

        boolean changed = false;
        for (Path name : new ArrayList<>(running.keySet())) {
            Running r = running.get(name);
            Path file = files.contains(name) ? name : null;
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
        for (Path file : files) {
            if (running.containsKey(file)) {
                continue;
            }
            try {
                long size = Files.size(file);
                long modified = Files.getLastModifiedTime(file).toMillis();
                long[] failed = notIntact.get(file);
                if (failed != null && failed[0] == size && failed[1] == modified) {
                    continue;
                }
                String hash;
                try {
                    hash = launcher.contentHash(file);
                    notIntact.remove(file);
                } catch (IOException ex) {
                    // Not a registry file. It is not looked at again until it is another file.
                    logger.warn("Not serving {}: {}", file, ex.getMessage());
                    notIntact.put(file, new long[]{size, modified});
                    continue;
                }
                String other = fixed.containsKey(hash) ? "a configured store" : running.entrySet().stream()
                        .filter(e -> e.getValue().hash().equals(hash)).map(e -> e.getKey().toString()).findFirst().orElse(null);
                if (other != null) {
                    if (ignored.add(file)) {
                        logger.warn("Not serving {}: it is the same file as {}, which is served as {}", file, other, hash);
                    }
                    continue;
                }
                RegistryStores.StoreCard card = null;
                try {
                    card = launcher.card(file);
                } catch (IOException | RuntimeException ex) {
                    // Served all the same, under the name of its file.
                    logger.warn("Could not read the card of {}: {}", file, ex.getMessage());
                }
                Served served = launcher.start(file);
                String fileName = file.getFileName().toString();
                String label = fileName.substring(0, fileName.length() - SUFFIX.length());
                running.put(file, new Running(size, modified, hash, label, card == null || card.isEmpty() ? null : card, served));
                logger.info("Store {}: serving {}", hash, file);
                changed = true;
                verifyLater(file, size, modified, hash);
            } catch (IOException | RuntimeException ex) {
                logger.warn("{} could not be served: {}", file, ex.getMessage());
            }
        }
        if (changed) {
            publish();
        }
        StoreIndex.buildMissing();
    }

    /**
     * Has a file that is served checked against its hash, unless that was done or is under
     * way for this very file.
     */
    private void verifyLater(Path file, long size, long modified, String hash) {
        if (same(intact.get(file), size, modified) || same(verifying.get(file), size, modified)) {
            return;
        }
        long[] check = {size, modified};
        verifying.put(file, check);
        try {
            verifier.execute(() -> verify(file, check, hash));
        } catch (RuntimeException ex) {
            // Being closed: the file goes on unverified, and is not served for much longer.
            verifying.remove(file, check);
        }
    }

    private static boolean same(long[] check, long size, long modified) {
        return check != null && check[0] == size && check[1] == modified;
    }

    /**
     * Checks a file against its hash, and takes its store off the list if it is not intact.
     * The check runs without the lock on the folder, so that the folder is looked at as usual
     * meanwhile.
     */
    private void verify(Path file, long[] check, String hash) {
        String failure = null;
        boolean interrupted = false;
        long start = System.currentTimeMillis();
        try {
            launcher.verify(file);
        } catch (InterruptedIOException ex) {
            interrupted = true;
        } catch (IOException | RuntimeException ex) {
            failure = ex.getMessage();
        }
        synchronized (this) {
            verifying.remove(file, check);
            if (interrupted) {
                return;
            }
            Running r = running.get(file);
            boolean served = r != null && r.size() == check[0] && r.modified() == check[1];
            if (failure == null) {
                intact.put(file, check);
                logger.info("Store {}: {} is intact (checked in {} s)", hash, file, (System.currentTimeMillis() - start) / 1000);
                return;
            }
            notIntact.put(file, check);
            if (!served) {
                // Gone or replaced meanwhile: there is nothing of this file to take off the list.
                logger.warn("{} is not intact: {}", file, failure);
                return;
            }
            logger.warn("Store {} ({}): its file is not intact: {}; unlisting it", hash, file, failure);
            running.remove(file);
            publish();
            StoreIndex.forget(hash);
            r.served().close();
        }
    }

    private void publish() {
        Map<String, RegistryStore> stores = new LinkedHashMap<>(fixed);
        Map<String, String> labels = new LinkedHashMap<>();
        Map<String, RegistryStores.StoreFile> files = new LinkedHashMap<>();
        Map<String, RegistryStores.StoreCard> cards = new LinkedHashMap<>();
        boolean offered = !"false".equalsIgnoreCase(Utils.getEnv(FILES_ENV, "true").trim());
        running.forEach((file, r) -> {
            stores.put(r.hash(), r.served().store());
            labels.put(r.hash(), r.label());
            if (offered) {
                files.put(r.hash(), new RegistryStores.StoreFile(file, r.size()));
            }
            if (r.card() != null) {
                cards.put(r.hash(), r.card());
            }
        });
        RegistryStores.setNamed(stores, labels, files, cards);
    }

    /**
     * The files served from the folders now: their content hashes, which the stores are named
     * by, by file.
     */
    public synchronized Map<Path, String> served() {
        Map<Path, String> served = new TreeMap<>();
        running.forEach((file, r) -> served.put(file, r.hash()));
        return served;
    }

    /**
     * The files served now that have been checked against their hashes, as their labels by
     * their content hashes.
     */
    public synchronized Map<String, String> servedIntact() {
        Map<String, String> held = new TreeMap<>();
        running.forEach((file, r) -> {
            if (same(intact.get(file), r.size(), r.modified())) {
                held.put(r.hash(), r.label());
            }
        });
        return held;
    }

    /**
     * Takes a file as checked against its hash, as it is now, so that it is not checked again
     * when it is served. For a file that was checked before it was put in place.
     */
    public synchronized void markIntact(Path file) throws IOException {
        intact.put(file, new long[]{Files.size(file), Files.getLastModifiedTime(file).toMillis()});
    }

    /**
     * Stops serving every file of the folder.
     */
    @Override
    public synchronized void close() {
        if (ownVerifier != null) {
            ownVerifier.shutdownNow();
        }
        Map<Path, Running> stopping = new LinkedHashMap<>(running);
        running.clear();
        publish();
        stopping.forEach((file, r) -> {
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
         * Reads the content hash from the header of the file, with rete info. A file that has
         * another length than its header states is refused here already: rete does not open
         * such a file, and it would be started in vain at every look at the folder.
         */
        @Override
        public String contentHash(Path file) throws IOException {
            String info = run("info", file);
            String hash = parseContentHash(info);
            if (hash == null) {
                throw new IOException(binary + " info did not give a content hash for " + file);
            }
            long stated = parseLength(info);
            long actual = Files.size(file);
            if (stated >= 0 && stated != actual) {
                throw new IOException("it has " + actual + " bytes where its header says " + stated + " (cut short, or still being written)");
            }
            return hash;
        }

        /**
         * Has rete verify the file against the content hash in its header. There is no limit
         * on the time this takes: rete reads the whole file and checks its indexes against
         * each other, which is 14 seconds for a file of 380 MB.
         */
        @Override
        public void verify(Path file) throws IOException {
            Path output = Files.createTempFile("rete-verify", ".log");
            try {
                Process process = new ProcessBuilder(binary, "verify", file.toAbsolutePath().toString())
                        .redirectErrorStream(true).redirectOutput(output.toFile()).start();
                try {
                    process.waitFor();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    process.destroyForcibly();
                    throw new InterruptedIOException("interrupted while waiting for " + binary + " verify");
                }
                if (process.exitValue() != 0) {
                    throw new IOException(binary + " verify failed: " + Files.readString(output).strip());
                }
            } finally {
                Files.deleteIfExists(output);
            }
        }

        // "format 0x08 — 380094134 bytes, content hash d9b7…fa60": the summary line of rete info, which
        // 0.5.0 printed already, below a dump of the header that later versions leave out.
        private static final java.util.regex.Pattern CONTENT_HASH = java.util.regex.Pattern.compile("content hash\\s+([0-9a-f]{32})\\b");

        /**
         * The content hash in what {@code rete info} printed, as 32 hex characters, or null if
         * there is none in it. rete has no machine-readable output for this.
         */
        static String parseContentHash(String infoOutput) {
            java.util.regex.Matcher m = CONTENT_HASH.matcher(infoOutput);
            return m.find() ? m.group(1) : null;
        }

        private static final java.util.regex.Pattern LENGTH = java.util.regex.Pattern.compile("\\b(\\d{1,18}) bytes, content hash\\b");

        /**
         * The length of the file that its header states, as {@code rete info} prints it on the
         * same line as the content hash, or -1 if there is none in it.
         */
        static long parseLength(String infoOutput) {
            java.util.regex.Matcher m = LENGTH.matcher(infoOutput);
            return m.find() ? Long.parseLong(m.group(1)) : -1;
        }

        /**
         * Reads the card with {@code rete card --json}.
         */
        @Override
        public RegistryStores.StoreCard card(Path file) throws IOException {
            return parseCard(run("card", file, "--json"));
        }

        /**
         * The title, description, licence and source of a card, as {@code rete card --json}
         * prints it, or null if it has none of them. rete caps the description at 8 KiB; what
         * is taken here is capped in the same way, and a title at 500 characters.
         */
        static RegistryStores.StoreCard parseCard(String json) throws IOException {
            com.google.gson.JsonObject card;
            try {
                card = new com.google.gson.Gson().fromJson(json, com.google.gson.JsonObject.class);
            } catch (com.google.gson.JsonParseException ex) {
                throw new IOException("its card is not valid JSON: " + ex.getMessage());
            }
            if (card == null) {
                return null;
            }
            RegistryStores.StoreCard result = new RegistryStores.StoreCard(cardField(card, "title", 500), cardField(card, "description", 8192),
                    cardField(card, "license", 500), cardField(card, "source", 2000));
            return result.isEmpty() ? null : result;
        }

        private static String cardField(com.google.gson.JsonObject card, String field, int max) {
            com.google.gson.JsonElement v = card.get(field);
            if (v == null || !v.isJsonPrimitive() || !v.getAsJsonPrimitive().isString()) {
                return null;
            }
            String s = v.getAsString().strip();
            if (s.isEmpty()) {
                return null;
            }
            return s.length() > max ? s.substring(0, max) : s;
        }

        private String run(String command, Path file, String... options) throws IOException {
            List<String> commandLine = new ArrayList<>(List.of(binary, command, file.toAbsolutePath().toString()));
            commandLine.addAll(List.of(options));
            Process process = new ProcessBuilder(commandLine).redirectErrorStream(true).start();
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
