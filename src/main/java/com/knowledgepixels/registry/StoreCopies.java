package com.knowledgepixels.registry;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import org.apache.http.Header;
import org.apache.http.client.config.CookieSpecs;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.util.EntityUtils;
import org.nanopub.NanopubUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Copies the registry files of other directories into a folder of this one, which serves them
 * as stores of its own.
 *
 * <p>
 * With {@code REGISTRY_READ_ONLY_STORE_SOURCES} naming directories and
 * {@code REGISTRY_READ_ONLY_STORE_COPY_DIR} a folder this registry may write to, the sources
 * are looked at every {@code REGISTRY_READ_ONLY_STORE_COPY_INTERVAL} seconds. A file a source
 * offers is copied if this directory has never held a file with its content hash, smallest
 * first, one at a time, as far as the space allows: the copies take at most
 * {@code REGISTRY_READ_ONLY_STORE_COPY_BUDGET} MB, and leave at least
 * {@code REGISTRY_READ_ONLY_STORE_COPY_MIN_FREE} MB free on their disk.
 *
 * <p>
 * A file is downloaded into a subfolder of the copies folder, where a download that breaks
 * off is resumed later, from any source that offers the file. It is put in place only once it
 * has the content hash it is listed under and is intact, and then served by {@link StoreFolder}
 * like any other file. It is called {@code <content hash>.rete}: what it is about, it says itself
 * in its Dataset Card, which the directory shows. Where a file comes from does not matter: it is
 * checked against its hash, which names it on every directory.
 *
 * <p>
 * Nothing that a source does is followed beyond that: a file it stops listing stays here. What
 * is remembered instead is what this directory held: the content hashes of its files, its own
 * and the copied ones, are kept in {@link #LEDGER} in the copies folder, and a file whose hash
 * is there is not copied again. A file that is taken out of either folder so stays out. Taking
 * the line out of the ledger has it copied again; adding one keeps a file from being copied.
 */
public final class StoreCopies implements AutoCloseable {

    private static final Logger logger = LoggerFactory.getLogger(StoreCopies.class);

    public static final String SOURCES_ENV = "REGISTRY_READ_ONLY_STORE_SOURCES";
    public static final String COPY_DIR_ENV = "REGISTRY_READ_ONLY_STORE_COPY_DIR";
    public static final String INTERVAL_ENV = "REGISTRY_READ_ONLY_STORE_COPY_INTERVAL";
    public static final String BUDGET_ENV = "REGISTRY_READ_ONLY_STORE_COPY_BUDGET";
    public static final String MIN_FREE_ENV = "REGISTRY_READ_ONLY_STORE_COPY_MIN_FREE";

    /**
     * The file in the copies folder that lists the content hashes of the files this directory
     * has held.
     */
    public static final String LEDGER = "held.txt";

    /**
     * The subfolder of the copies folder that downloads are written to until they are put in
     * place. It is on the same disk, so that putting one in place is a rename.
     */
    static final String PARTIAL_DIR = ".partial";

    /**
     * A download that has not grown for this long, and is not offered any more, is removed.
     */
    static final long STALE_PARTIAL_MS = 7L * 24 * 60 * 60 * 1000;

    /**
     * A file that could not be copied, as it was not what its hash says or not intact, is not
     * tried again for this long.
     */
    static final long RETRY_AFTER_MS = 24L * 60 * 60 * 1000;

    private static final Pattern HASH = Pattern.compile("[0-9a-f]{32}");
    private static final Pattern LABEL_CHAR = Pattern.compile("[^A-Za-z0-9._-]");
    private static final long MB = 1024L * 1024;

    private static final Gson gson = new Gson();

    /**
     * The directories to copy from, as given, each ending in a slash.
     */
    public static List<String> configuredSources() {
        List<String> sources = new ArrayList<>();
        String setting = Utils.getEnv(SOURCES_ENV, null);
        if (setting == null || setting.isBlank()) {
            return sources;
        }
        for (String url : setting.trim().split("\\s+")) {
            String source = url.endsWith("/") ? url : url + "/";
            if (!sources.contains(source)) {
                sources.add(source);
            }
        }
        return sources;
    }

    /**
     * The folder the copies are kept in, or null if none is set.
     */
    public static Path configuredCopyDir() {
        String dir = Utils.getEnv(COPY_DIR_ENV, null);
        return dir == null || dir.isBlank() ? null : Path.of(dir.trim());
    }

    /**
     * How often the sources are looked at, in milliseconds: every ten minutes unless set
     * otherwise.
     */
    public static long intervalMs() {
        return Math.max(10, Long.parseLong(Utils.getEnv(INTERVAL_ENV, "600").trim())) * 1000L;
    }

    /**
     * How much the copies may take, in bytes: 50,000 MB unless set otherwise.
     */
    public static long budgetBytes() {
        return Long.parseLong(Utils.getEnv(BUDGET_ENV, "50000").trim()) * MB;
    }

    /**
     * How much space the copies leave free on their disk, in bytes: 10,000 MB unless set
     * otherwise.
     */
    public static long minFreeBytes() {
        return Long.parseLong(Utils.getEnv(MIN_FREE_ENV, "10000").trim()) * MB;
    }

    /**
     * A file a source offers.
     *
     * @param hash   its content hash, which names it
     * @param label  what the source labels it, made safe for a line of the ledger
     * @param size   its length as the source states it
     * @param url    where it is downloaded from
     * @param source the source
     */
    record Offer(String hash, String label, long size, String url, String source) {
    }

    /**
     * What is remembered of a source between looks at it: the ETag of the list read last, and
     * what it offered then.
     */
    private static final class SourceState {
        String etag;
        List<Offer> offers = List.of();
    }

    private final List<String> sources;
    private final Path copyDir;
    private final Path partialDir;
    private final Path ledger;
    private final StoreFolder folder;
    private final StoreFolder.Launcher launcher;
    private final long budget;
    private final long minFree;
    private final Map<String, SourceState> sourceStates = new ConcurrentHashMap<>();
    /**
     * The files that could not be copied, by content hash, with the time they may be tried
     * again at.
     */
    private final Map<String, Long> failed = new ConcurrentHashMap<>();

    private ScheduledExecutorService scheduler;
    private volatile HttpGet current;
    private volatile boolean closed = false;

    /**
     * @param sources  the directories to copy from, each ending in a slash
     * @param copyDir  the folder the copies are put in, which {@code folder} serves
     * @param folder   what serves the files of this directory
     * @param launcher what reads the content hash of a file and checks it against it
     * @param budget   how many bytes the copies may take
     * @param minFree  how many bytes they leave free on their disk
     */
    public StoreCopies(List<String> sources, Path copyDir, StoreFolder folder, StoreFolder.Launcher launcher, long budget, long minFree) {
        this.sources = List.copyOf(sources);
        this.copyDir = copyDir;
        this.partialDir = copyDir.resolve(PARTIAL_DIR);
        this.ledger = copyDir.resolve(LEDGER);
        this.folder = folder;
        this.launcher = launcher;
        this.budget = budget;
        this.minFree = minFree;
    }

    /**
     * Looks at the sources now and then every {@code intervalMs}, on a thread of its own, as a
     * download can take hours.
     */
    public synchronized void start(long intervalMs) {
        scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "store-copier");
            thread.setDaemon(true);
            return thread;
        });
        scheduler.scheduleWithFixedDelay(() -> {
            try {
                run();
            } catch (RuntimeException ex) {
                logger.warn("Copying from other directories failed: {}", ex.toString());
            }
        }, 10_000, intervalMs, TimeUnit.MILLISECONDS);
    }

    /**
     * Looks at the sources once, and copies what there is to copy. Nothing here throws: a
     * source that does not answer is asked again next time, and a download that breaks off is
     * resumed next time.
     */
    public void run() {
        Set<String> held;
        try {
            Files.createDirectories(partialDir);
            held = recordHeld();
        } catch (IOException ex) {
            // Without the ledger, a file that was taken out could come back: nothing is copied.
            logger.warn("Not copying from other directories: {} cannot be read or written ({})", ledger, ex.getMessage());
            return;
        }

        Map<String, List<Offer>> offers = new LinkedHashMap<>();
        for (String source : sources) {
            for (Offer offer : offersOf(source)) {
                offers.computeIfAbsent(offer.hash(), h -> new ArrayList<>()).add(offer);
            }
        }
        removeStalePartials(offers.keySet());

        Set<String> served = new HashSet<>(folder.served().values());
        long now = System.currentTimeMillis();
        failed.values().removeIf(retryAt -> retryAt <= now);
        List<List<Offer>> wanted = offers.values().stream()
                .filter(o -> !held.contains(o.get(0).hash()) && !served.contains(o.get(0).hash()) && !failed.containsKey(o.get(0).hash()))
                .sorted(Comparator.comparingLong((List<Offer> o) -> o.get(0).size()).thenComparing(o -> o.get(0).hash()))
                .toList();
        for (List<Offer> file : wanted) {
            if (closed) {
                return;
            }
            copy(file);
        }
    }

    /**
     * Adds the files served now that are not in the ledger yet to it, and gives the content
     * hashes in it.
     */
    private Set<String> recordHeld() throws IOException {
        Set<String> held = readLedger();
        for (Map.Entry<String, String> file : folder.servedIntact().entrySet()) {
            if (held.add(file.getKey())) {
                appendToLedger(file.getKey(), file.getValue());
            }
        }
        return held;
    }

    synchronized Set<String> readLedger() throws IOException {
        Set<String> held = new HashSet<>();
        if (!Files.exists(ledger)) {
            return held;
        }
        for (String line : Files.readAllLines(ledger, StandardCharsets.UTF_8)) {
            String trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            String hash = trimmed.split("\\s+", 2)[0];
            if (HASH.matcher(hash).matches()) {
                held.add(hash);
            }
        }
        return held;
    }

    private synchronized void appendToLedger(String hash, String label) throws IOException {
        if (!Files.exists(ledger)) {
            Files.writeString(ledger, """
                    # The content hashes of the registry files this directory has held, one per line, with
                    # their labels and the day they were first held. A file whose hash is here is not copied
                    # from another directory, so a file that was taken out stays out. Remove a line to have
                    # that file copied again; add one (the hash alone will do) to keep a file from being copied.
                    """, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
        }
        Files.writeString(ledger, hash + " " + label + " " + LocalDate.now() + "\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND);
    }

    /**
     * What a source offers now. A source that does not answer, or not as a directory, offers
     * nothing this time.
     */
    private List<Offer> offersOf(String source) {
        SourceState state = sourceStates.computeIfAbsent(source, s -> new SourceState());
        try {
            HttpGet get = request(source + ".json", 30_000);
            get.setHeader("Accept", "application/json");
            if (state.etag != null) {
                get.setHeader("If-None-Match", state.etag);
            }
            try (CloseableHttpResponse resp = NanopubUtils.getHttpClient().execute(get)) {
                int status = resp.getStatusLine().getStatusCode();
                if (status == 304 && state.etag != null) {
                    EntityUtils.consumeQuietly(resp.getEntity());
                    return state.offers;
                }
                if (status != 200) {
                    EntityUtils.consumeQuietly(resp.getEntity());
                    throw new IOException("HTTP " + status);
                }
                if (!RegistryPeerConnector.isDirectory(resp)) {
                    EntityUtils.consumeQuietly(resp.getEntity());
                    throw new IOException("it is not a directory of stores");
                }
                List<Offer> offers = parseOffers(source, StoreDirectories.readBounded(resp));
                Header etag = resp.getFirstHeader("ETag");
                state.etag = etag == null ? null : etag.getValue();
                state.offers = offers;
                return offers;
            }
        } catch (IOException | RuntimeException ex) {
            state.etag = null;
            state.offers = List.of();
            logger.warn("Could not read what {} offers to copy: {}", source, ex.getMessage());
            return List.of();
        }
    }

    /**
     * Reads the files a directory offers out of its info JSON: the stores that list a file at
     * {@code r/<content hash>.rete}, with its size. Other entries are left out.
     */
    static List<Offer> parseOffers(String source, String json) throws IOException {
        JsonArray stores;
        try {
            JsonObject info = gson.fromJson(json, JsonObject.class);
            if (info == null || !info.has("stores") || !info.get("stores").isJsonArray()) {
                throw new IOException("its info has no list of stores");
            }
            stores = info.getAsJsonArray("stores");
        } catch (JsonParseException ex) {
            throw new IOException("its info is not valid JSON: " + ex.getMessage());
        }
        List<Offer> offers = new ArrayList<>();
        for (JsonElement e : stores) {
            if (!e.isJsonObject()) {
                continue;
            }
            JsonObject store = e.getAsJsonObject();
            String hash = string(store, "contentHash");
            String file = string(store, "file");
            JsonElement size = store.get("fileSize");
            if (hash == null || !HASH.matcher(hash).matches() || !("r/" + hash + ".rete").equals(file)
                    || size == null || !size.isJsonPrimitive() || !size.getAsJsonPrimitive().isNumber() || size.getAsLong() <= 0) {
                continue;
            }
            offers.add(new Offer(hash, safeLabel(string(store, "label"), hash), size.getAsLong(), source + file, source));
        }
        return offers;
    }

    private static String string(JsonObject o, String field) {
        JsonElement v = o.get(field);
        return v != null && v.isJsonPrimitive() && v.getAsJsonPrimitive().isString() ? v.getAsString() : null;
    }

    /**
     * A label that can go into a line of the ledger and the log: letters, digits, dots,
     * hyphens and underscores, not starting with a dot, and not too long; the hash if nothing
     * of the label is left.
     */
    static String safeLabel(String label, String hash) {
        if (label == null) {
            return hash;
        }
        String safe = LABEL_CHAR.matcher(label).replaceAll("_");
        while (safe.startsWith(".")) {
            safe = safe.substring(1);
        }
        if (safe.length() > 100) {
            safe = safe.substring(0, 100);
        }
        return safe.isEmpty() ? hash : safe;
    }

    /**
     * Copies a file from the first source it can be had from, unless there is no room for it.
     *
     * @param offers what the sources offer of it
     */
    private void copy(List<Offer> offers) {
        Offer first = offers.get(0);
        Path part = partialDir.resolve(first.hash() + ".rete.part");
        try {
            long have = Files.exists(part) ? Files.size(part) : 0;
            long needed = Math.max(0, first.size() - have);
            long used = sizeOfCopies();
            long free = Files.getFileStore(copyDir).getUsableSpace();
            if (used + needed > budget || free - needed < minFree) {
                logger.info("Not copying {} ({}, {} MB) from {}: no room for it ({} MB of the {} MB for copies in use, {} MB free on the disk)",
                        first.hash(), first.label(), first.size() / MB, first.source(), used / MB, budget / MB, free / MB);
                return;
            }
        } catch (IOException ex) {
            logger.warn("Not copying {}: the space left cannot be told ({})", first.hash(), ex.getMessage());
            return;
        }
        boolean notThatFile = false;
        for (Offer offer : offers) {
            if (closed) {
                return;
            }
            try {
                logger.info("Copying {} ({}, {} bytes) from {}", offer.hash(), offer.label(), offer.size(), offer.source());
                download(offer, part);
            } catch (IOException | RuntimeException ex) {
                // Kept to be resumed, from this source or another.
                logger.warn("Copying {} from {} broke off: {}", offer.hash(), offer.source(), ex.getMessage());
                continue;
            }
            try {
                String hash = launcher.contentHash(part);
                if (!offer.hash().equals(hash)) {
                    throw new IOException("its content hash is " + hash);
                }
                launcher.verify(part);
            } catch (IOException | RuntimeException ex) {
                logger.warn("The copy of {} from {} is not that file: {}; removing it", offer.hash(), offer.source(), ex.getMessage());
                deleteQuietly(part);
                notThatFile = true;
                continue;
            }
            place(offer, part);
            return;
        }
        if (notThatFile && !Files.exists(part)) {
            // What the sources sent was not the file, and none sent it: not tried again for a
            // while, as that costs a download of the whole file each time. A source that did
            // not answer is asked again next time.
            failed.put(first.hash(), System.currentTimeMillis() + RETRY_AFTER_MS);
        }
    }

    /**
     * Downloads a file into {@code part}, or what is missing of it there.
     */
    private void download(Offer offer, Path part) throws IOException {
        long have = Files.exists(part) ? Files.size(part) : 0;
        if (have > offer.size()) {
            Files.delete(part);
            have = 0;
        }
        if (have == offer.size()) {
            return;
        }
        HttpGet get = request(offer.url(), 60_000);
        String etag = "\"" + offer.hash() + "\"";
        if (have > 0) {
            logger.info("Resuming the download of {} at {} of {} bytes", offer.hash(), have, offer.size());
            get.setHeader("Range", "bytes=" + have + "-");
            get.setHeader("If-Range", etag);
        }
        current = get;
        try (CloseableHttpResponse resp = NanopubUtils.getHttpClient().execute(get)) {
            int status = resp.getStatusLine().getStatusCode();
            boolean append;
            if (status == 206 && have > 0) {
                Header range = resp.getFirstHeader("Content-Range");
                if (range == null || !range.getValue().trim().equals("bytes " + have + "-" + (offer.size() - 1) + "/" + offer.size())) {
                    EntityUtils.consumeQuietly(resp.getEntity());
                    throw new IOException("it answered with the range " + (range == null ? null : range.getValue()));
                }
                append = true;
            } else if (status == 200) {
                append = false;
                have = 0;
            } else {
                EntityUtils.consumeQuietly(resp.getEntity());
                throw new IOException("HTTP " + status);
            }
            Header tag = resp.getFirstHeader("ETag");
            if (tag != null && !etag.equals(tag.getValue().trim())) {
                EntityUtils.consumeQuietly(resp.getEntity());
                throw new IOException("it sends the file with the ETag " + tag.getValue());
            }
            if (resp.getEntity() == null) {
                throw new IOException("empty answer");
            }
            long limit = offer.size() - have;
            long written = 0;
            try (InputStream in = resp.getEntity().getContent();
                 OutputStream out = append ? Files.newOutputStream(part, StandardOpenOption.APPEND)
                         : Files.newOutputStream(part, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                byte[] buffer = new byte[1 << 16];
                int n;
                while ((n = in.read(buffer)) >= 0) {
                    if (written + n > limit) {
                        throw new IOException("it sends more than the " + offer.size() + " bytes it lists");
                    }
                    out.write(buffer, 0, n);
                    written += n;
                }
            }
        } finally {
            current = null;
        }
        if (Files.size(part) != offer.size()) {
            throw new IOException("cut short at " + Files.size(part) + " of " + offer.size() + " bytes");
        }
    }

    /**
     * Puts a copy that has been checked in place, records it, and has it served. It is named
     * by its hash: a file of that name there is not served (else the file would not have been
     * copied), and is replaced.
     */
    private void place(Offer offer, Path part) {
        Path target = copyDir.resolve(offer.hash() + ".rete");
        try {
            Files.move(part, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException ex) {
            logger.warn("The copy of {} could not be put in place as {}: {}", offer.hash(), target, ex.getMessage());
            return;
        }
        try {
            appendToLedger(offer.hash(), offer.label());
        } catch (IOException ex) {
            logger.warn("{} could not be recorded in {}: {}", offer.hash(), ledger, ex.getMessage());
        }
        try {
            folder.markIntact(target);
        } catch (IOException ex) {
            // It is checked again once it is served, then.
            logger.debug("{} not marked as checked: {}", target, ex.getMessage());
        }
        logger.info("Copied {} from {} as {}, intact", offer.hash(), offer.source(), target);
        folder.scan();
    }

    /**
     * The bytes the copies take: the registry files in the copies folder, and the downloads
     * under way.
     */
    private long sizeOfCopies() throws IOException {
        long total = 0;
        for (Path dir : List.of(copyDir, partialDir)) {
            try (Stream<Path> files = Files.list(dir)) {
                for (Path file : (Iterable<Path>) files::iterator) {
                    String name = file.getFileName().toString();
                    if ((name.endsWith(".rete") || name.endsWith(".rete.part")) && Files.isRegularFile(file)) {
                        total += Files.size(file);
                    }
                }
            }
        }
        return total;
    }

    /**
     * Removes the downloads that have not grown for {@link #STALE_PARTIAL_MS} and are not
     * offered any more.
     */
    private void removeStalePartials(Set<String> offered) {
        long cutoff = System.currentTimeMillis() - STALE_PARTIAL_MS;
        try (Stream<Path> files = Files.list(partialDir)) {
            for (Path file : (Iterable<Path>) files::iterator) {
                String name = file.getFileName().toString();
                Matcher m = Pattern.compile("([0-9a-f]{32})\\.rete\\.part").matcher(name);
                boolean stillOffered = m.matches() && offered.contains(m.group(1));
                if (!stillOffered && Files.getLastModifiedTime(file).toMillis() < cutoff) {
                    logger.info("Removing the download {}, which has not grown for {} days and is not offered any more", file, STALE_PARTIAL_MS / 86_400_000L);
                    deleteQuietly(file);
                }
            }
        } catch (IOException ex) {
            logger.debug("Could not look at the downloads in {}: {}", partialDir, ex.getMessage());
        }
    }

    private static void deleteQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException ex) {
            logger.warn("Could not remove {}: {}", file, ex.getMessage());
        }
    }

    /**
     * A GET request to a source. Redirects are not followed, as for a directory a live
     * registry follows (see {@link StoreDirectories#get}).
     */
    private static HttpGet request(String url, int socketTimeoutMs) throws IOException {
        HttpGet get;
        try {
            get = new HttpGet(url);
        } catch (IllegalArgumentException ex) {
            throw new IOException("invalid URL: " + url);
        }
        get.setConfig(RequestConfig.custom().setConnectTimeout(10000).setConnectionRequestTimeout(10000).setSocketTimeout(socketTimeoutMs)
                .setCookieSpec(CookieSpecs.STANDARD).setRedirectsEnabled(false).build());
        return get;
    }

    /**
     * Stops looking at the sources, and breaks off a download under way, which is resumed
     * after a restart.
     */
    @Override
    public synchronized void close() {
        closed = true;
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
        HttpGet get = current;
        if (get != null) {
            get.abort();
        }
    }

}
