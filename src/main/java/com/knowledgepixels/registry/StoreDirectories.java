package com.knowledgepixels.registry;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.mongodb.client.ClientSession;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.ReplaceOptions;
import org.apache.http.Header;
import org.apache.http.client.config.CookieSpecs;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.util.EntityUtils;
import org.bson.Document;
import org.nanopub.NanopubUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import static com.knowledgepixels.registry.RegistryDB.collection;
import static com.mongodb.client.model.Indexes.ascending;

/**
 * Follows the store directories among this registry's peers.
 *
 * <p>
 * A <em>store</em> is a read-only registry: a fixed set of nanopubs served from a file, which
 * announces what it holds as one checksum over all its nanopubs. A <em>directory</em> hosts
 * stores, each under a path, and lists them at its root. It is a peer like any other in
 * {@link Utils#getPeerUrls()}, told apart by the {@code Nanopub-Registry-Directory} header.
 *
 * <p>
 * A store cannot change, so what this registry learns about one stays true for as long as the
 * store announces the same checksum. This class keeps, per store, the pubkeys it holds
 * nanopubs of, one row each in {@link #STORE_PUBKEYS}; what has been taken from the store for
 * a pubkey is recorded on that row. A directory whose list of stores has not changed costs one
 * request per {@link #checkIntervalMs()}, however many stores it lists.
 *
 * <p>
 * The checksum is a claim of the store, not a proof, and only used to decide whether to look
 * again. That is why everything is kept per store URL and checksum, never per checksum alone:
 * a store claiming another one's checksum then only keeps itself from being read. A directory
 * decides nothing about what this registry takes: every nanopub from a store is verified and
 * admitted as from any peer.
 */
public final class StoreDirectories {

    private StoreDirectories() {
    }

    private static final Logger logger = LoggerFactory.getLogger(StoreDirectories.class);

    /**
     * One row per store: {@code _id} the store URL, {@code directory}, {@code checksum},
     * {@code takenAt} (when the pubkeys of that checksum were read), {@code pubkeyCount}, and
     * {@code unlistedSince} while its directory does not list it.
     */
    static final String STORES = "stores";

    /**
     * One row per store and pubkey: {@code store}, {@code checksum}, {@code pubkey}, and what
     * has been taken from the store for the pubkey.
     */
    static final String STORE_PUBKEYS = "storePubkeys";

    /**
     * A store listed with another checksum than the one on record is taken up again at most
     * this often, so that a directory cannot have a store read over and over by alternating
     * its checksum.
     */
    static final long RETAKE_INTERVAL_MS = 24L * 60 * 60 * 1000;

    /**
     * How long the rows of a store are kept after its directory stopped listing it. A store
     * that is listed again within that time, with the checksum on record, costs nothing.
     */
    static final long PURGE_AFTER_MS = 30L * 24 * 60 * 60 * 1000;

    /**
     * A store with more pubkeys than this is not taken up.
     */
    static final int MAX_PUBKEYS_PER_STORE = 100_000;

    /**
     * How many stores are taken up in one check. A directory that lists more new ones than
     * that has the rest taken up on the passes that follow, so that the loading loop, which
     * this runs in, is not held up for long.
     */
    static final int MAX_TAKE_UPS_PER_CHECK = 20;

    /**
     * No answer of a directory or store is read beyond this size.
     */
    static final int MAX_RESPONSE_BYTES = 16 * 1024 * 1024;

    private static final Pattern STORE_PATH = Pattern.compile("r/[a-z0-9][a-z0-9-]{0,62}/");
    private static final Pattern PUBKEY_HASH = Pattern.compile("[0-9a-f]{64}");

    private static final Gson gson = new Gson();

    /**
     * What is remembered of a directory between checks: when the next one is due, and the
     * ETag of the list of stores read last. Only in memory: after a restart the first check
     * reads the list, and the rows on record decide what there is to do.
     */
    private static final class DirectoryState {
        volatile long nextCheckAt = 0;
        volatile String etag = null;
    }

    private static final Map<String, DirectoryState> directories = new ConcurrentHashMap<>();

    private static volatile boolean indexesEnsured = false;

    /**
     * How often a directory is asked for its list of stores, in milliseconds:
     * REGISTRY_STORE_CHECK_INTERVAL seconds, ten minutes by default. 0 or less switches the
     * following of directories off; a directory among the peers is then left alone, like any
     * read-only peer.
     */
    static long checkIntervalMs() {
        return 1000L * Long.parseLong(Utils.getEnv("REGISTRY_STORE_CHECK_INTERVAL", "600"));
    }

    /**
     * How many stores a directory may list: REGISTRY_STORE_LIMIT, 1000 by default. A list
     * with more is refused as a whole.
     */
    static int storeLimit() {
        return Integer.parseInt(Utils.getEnv("REGISTRY_STORE_LIMIT", "1000"));
    }

    /**
     * How many stores of one directory are taken up within a day: REGISTRY_STORE_DAILY_LIMIT,
     * 200 by default. A directory names a store by a path of its choosing, and where that is
     * the hash of a file, every other file is another store: this is what keeps a directory
     * from having this registry read stores without end.
     */
    static int storeDailyLimit() {
        return Integer.parseInt(Utils.getEnv("REGISTRY_STORE_DAILY_LIMIT", "200"));
    }

    static boolean isEnabled() {
        return checkIntervalMs() > 0;
    }

    /**
     * The directories this registry has checked since it started.
     */
    static Set<String> knownDirectories() {
        return Set.copyOf(directories.keySet());
    }

    /**
     * Forgets what is remembered between checks. For tests.
     */
    static void forgetAll() {
        directories.clear();
        indexesEnsured = false;
    }

    /**
     * Reads a directory's list of stores if a check is due, and brings the rows on record in
     * line with it. Nothing here fails the caller: a directory that does not answer, or
     * answers with something else than a list of stores, changes nothing and is asked again
     * after the interval.
     *
     * @param s            the MongoDB client session
     * @param directoryUrl the URL of the directory, ending in a slash
     */
    static void check(ClientSession s, String directoryUrl) {
        long interval = checkIntervalMs();
        if (interval <= 0) {
            return;
        }
        DirectoryState state = directories.computeIfAbsent(directoryUrl, u -> new DirectoryState());
        long now = System.currentTimeMillis();
        if (now < state.nextCheckAt) {
            return;
        }
        state.nextCheckAt = now + interval;
        try {
            ensureIndexes(s);
            List<ListedStore> listed = readStoreList(directoryUrl, state);
            if (listed == null) {
                logger.debug("Directory {}: list of stores unchanged", directoryUrl);
            } else {
                Outcome outcome = reconcile(s, directoryUrl, listed, now);
                if (outcome != Outcome.IN_LINE) {
                    // Something is left to do that an unchanged list would not bring up again:
                    // the next check reads the list in full, whatever its ETag.
                    state.etag = null;
                }
                if (outcome == Outcome.MORE_TO_TAKE_UP) {
                    state.nextCheckAt = 0;
                }
            }
            purge(s, directoryUrl, now);
        } catch (IOException | RuntimeException ex) {
            // The ETag is dropped, so that the next check reads the list in full again.
            state.etag = null;
            logger.warn("Checking store directory {} failed: {} ({})", directoryUrl, ex.getMessage(), ex.getClass().getSimpleName());
        }
    }

    /**
     * A store as a directory lists it.
     */
    record ListedStore(String url, String checksum) {
    }

    /**
     * Reads the list of stores of a directory.
     *
     * @return the stores, or null if the directory answered that the list is the one read last
     */
    private static List<ListedStore> readStoreList(String directoryUrl, DirectoryState state) throws IOException {
        HttpGet get = get(directoryUrl + ".json");
        get.setHeader("Accept", "application/json");
        if (state.etag != null) {
            get.setHeader("If-None-Match", state.etag);
        }
        try (CloseableHttpResponse resp = NanopubUtils.getHttpClient().execute(get)) {
            int httpStatus = resp.getStatusLine().getStatusCode();
            if (httpStatus == 304 && state.etag != null) {
                EntityUtils.consumeQuietly(resp.getEntity());
                return null;
            }
            if (httpStatus < 200 || httpStatus >= 300) {
                EntityUtils.consumeQuietly(resp.getEntity());
                throw new IOException("HTTP " + httpStatus + " for its list of stores");
            }
            if (!RegistryPeerConnector.isDirectory(resp)) {
                EntityUtils.consumeQuietly(resp.getEntity());
                throw new IOException("it does not declare itself a directory any more");
            }
            List<ListedStore> listed = parseStoreList(directoryUrl, readBounded(resp));
            Header etag = resp.getFirstHeader("ETag");
            state.etag = etag == null ? null : etag.getValue();
            return listed;
        }
    }

    /**
     * Reads the stores out of a directory's info JSON. An entry that this registry cannot use
     * (no path of the form {@code r/<name>/}, no checksum) is left out and logged; a list
     * longer than {@link #storeLimit()} is refused as a whole, as a part of it would unlist
     * the rest.
     */
    static List<ListedStore> parseStoreList(String directoryUrl, String json) throws IOException {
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
        int limit = storeLimit();
        if (stores.size() > limit) {
            throw new IOException("it lists " + stores.size() + " stores, more than the " + limit + " that REGISTRY_STORE_LIMIT allows");
        }
        Map<String, ListedStore> listed = new LinkedHashMap<>();
        for (JsonElement e : stores) {
            String path = string(e, "path");
            String checksum = string(e, "storeChecksum");
            if (path == null || !STORE_PATH.matcher(path).matches() || checksum == null || checksum.isBlank() || checksum.length() > 100) {
                logger.warn("Directory {} lists a store this registry cannot use (path {}, checksum {}); leaving it out", directoryUrl, path, checksum);
                continue;
            }
            String url = directoryUrl + path;
            listed.put(url, new ListedStore(url, checksum));
        }
        return new ArrayList<>(listed.values());
    }

    private static String string(JsonElement e, String field) {
        if (!e.isJsonObject()) {
            return null;
        }
        JsonElement v = e.getAsJsonObject().get(field);
        return v != null && v.isJsonPrimitive() && v.getAsJsonPrimitive().isString() ? v.getAsString() : null;
    }

    /**
     * How far {@link #reconcile} got.
     */
    private enum Outcome {
        /**
         * The rows on record are in line with the list.
         */
        IN_LINE,
        /**
         * A store could not be taken up, or not yet; to be tried again at the next check.
         */
        TO_TRY_AGAIN,
        /**
         * More stores are new than one check takes up; to be continued right away.
         */
        MORE_TO_TAKE_UP
    }

    /**
     * Brings the rows on record in line with what a directory lists now.
     */
    private static Outcome reconcile(ClientSession s, String directoryUrl, List<ListedStore> listed, long now) {
        Outcome outcome = Outcome.IN_LINE;
        int takenUp = 0;
        long takenUpToday = collection(STORES).countDocuments(s, new Document("directory", directoryUrl)
                .append("takenAt", new Document("$gt", new Date(now - RETAKE_INTERVAL_MS))));
        int dailyLimit = storeDailyLimit();
        boolean limitLogged = false;
        Set<String> listedUrls = new HashSet<>();
        for (ListedStore store : listed) {
            listedUrls.add(store.url());
            Document row = collection(STORES).find(s, new Document("_id", store.url())).first();
            if (row != null && store.checksum().equals(row.getString("checksum"))) {
                if (row.get("unlistedSince") != null) {
                    logger.info("Store {} is listed again, with the checksum on record", store.url());
                    collection(STORES).updateOne(s, new Document("_id", store.url()), new Document("$unset", new Document("unlistedSince", "")));
                }
                continue;
            }
            if (row != null && row.getDate("takenAt") != null && row.getDate("takenAt").getTime() + RETAKE_INTERVAL_MS > now) {
                logger.info("Store {} announces another checksum than the one read less than a day ago; not reading it again yet", store.url());
                if (outcome == Outcome.IN_LINE) {
                    outcome = Outcome.TO_TRY_AGAIN;
                }
                continue;
            }
            if (takenUpToday >= dailyLimit) {
                if (!limitLogged) {
                    logger.warn("Directory {} lists more new stores than the {} that are taken up within a day (REGISTRY_STORE_DAILY_LIMIT); the rest waits", directoryUrl, dailyLimit);
                    limitLogged = true;
                }
                if (outcome == Outcome.IN_LINE) {
                    outcome = Outcome.TO_TRY_AGAIN;
                }
                continue;
            }
            if (takenUp >= MAX_TAKE_UPS_PER_CHECK) {
                outcome = Outcome.MORE_TO_TAKE_UP;
                continue;
            }
            takenUp++;
            try {
                takeUp(s, directoryUrl, store, now);
                takenUpToday++;
            } catch (IOException | RuntimeException ex) {
                logger.warn("Store {} could not be taken up: {} ({})", store.url(), ex.getMessage(), ex.getClass().getSimpleName());
                if (outcome == Outcome.IN_LINE) {
                    outcome = Outcome.TO_TRY_AGAIN;
                }
            }
        }
        for (Document row : collection(STORES).find(s, new Document("directory", directoryUrl).append("unlistedSince", null))) {
            if (!listedUrls.contains(row.getString("_id"))) {
                logger.info("Store {} is not listed by its directory any more; keeping what is on record for {} days", row.getString("_id"), PURGE_AFTER_MS / 86_400_000L);
                collection(STORES).updateOne(s, new Document("_id", row.getString("_id")), new Document("$set", new Document("unlistedSince", new Date(now))));
            }
        }
        return outcome;
    }

    /**
     * Reads the pubkeys of a store that is new, or announces another checksum than the one on
     * record, and replaces its rows. The store's row is written last: should this be
     * interrupted, the row still says what was on record before, and the store is taken up
     * again.
     */
    private static void takeUp(ClientSession s, String directoryUrl, ListedStore store, long now) throws IOException {
        List<String> pubkeys = readPubkeys(store);
        collection(STORE_PUBKEYS).deleteMany(s, new Document("store", store.url()));
        List<Document> rows = new ArrayList<>();
        for (String pubkey : pubkeys) {
            rows.add(new Document("store", store.url()).append("checksum", store.checksum()).append("pubkey", pubkey));
            if (rows.size() == 1000) {
                collection(STORE_PUBKEYS).insertMany(s, rows);
                rows = new ArrayList<>();
            }
        }
        if (!rows.isEmpty()) {
            collection(STORE_PUBKEYS).insertMany(s, rows);
        }
        collection(STORES).replaceOne(s, new Document("_id", store.url()),
                new Document("_id", store.url()).append("directory", directoryUrl).append("checksum", store.checksum())
                        .append("takenAt", new Date(now)).append("pubkeyCount", pubkeys.size()),
                new ReplaceOptions().upsert(true));
        logger.info("Took up store {} with checksum {}: nanopubs of {} pubkey(s)", store.url(), store.checksum(), pubkeys.size());
    }

    /**
     * Reads the pubkeys a store holds nanopubs of.
     */
    private static List<String> readPubkeys(ListedStore store) throws IOException {
        try (CloseableHttpResponse resp = NanopubUtils.getHttpClient().execute(get(store.url() + "pubkeys.json"))) {
            checkStoreResponse(resp, store.checksum());
            String[] pubkeys;
            try {
                pubkeys = gson.fromJson(readBounded(resp), String[].class);
            } catch (JsonParseException ex) {
                throw new IOException("its list of pubkeys is not valid JSON: " + ex.getMessage());
            }
            if (pubkeys == null) {
                throw new IOException("it gives no list of pubkeys");
            }
            if (pubkeys.length > MAX_PUBKEYS_PER_STORE) {
                throw new IOException("it holds nanopubs of " + pubkeys.length + " pubkeys, more than the " + MAX_PUBKEYS_PER_STORE + " a store may have");
            }
            Set<String> distinct = new HashSet<>();
            List<String> result = new ArrayList<>();
            for (String pubkey : pubkeys) {
                if (pubkey != null && PUBKEY_HASH.matcher(pubkey).matches() && distinct.add(pubkey)) {
                    result.add(pubkey);
                }
            }
            return result;
        }
    }

    /**
     * Checks that an answer comes from the store this registry means to read: a successful
     * answer of a read-only registry that announces the checksum on record. A directory host
     * that swaps the file behind a store before it lists the new checksum is caught by this,
     * and nothing is recorded under the wrong checksum.
     *
     * @param resp     the answer
     * @param checksum the checksum the store is on record with
     * @throws IOException if it is not such an answer; its body is consumed then
     */
    static void checkStoreResponse(CloseableHttpResponse resp, String checksum) throws IOException {
        int httpStatus = resp.getStatusLine().getStatusCode();
        String problem = null;
        if (httpStatus < 200 || httpStatus >= 300) {
            problem = "HTTP " + httpStatus;
        } else if (!RegistryPeerConnector.isReadOnly(resp)) {
            problem = "it does not declare itself read-only";
        } else {
            Header announced = resp.getFirstHeader("Nanopub-Registry-Store-Checksum");
            if (announced == null || !checksum.equals(announced.getValue())) {
                problem = "it announces the checksum " + (announced == null ? null : announced.getValue()) + ", not " + checksum;
            }
        }
        if (problem != null) {
            EntityUtils.consumeQuietly(resp.getEntity());
            throw new IOException(problem);
        }
    }

    /**
     * Removes what is on record of stores that their directory has not listed for
     * {@link #PURGE_AFTER_MS}.
     */
    private static void purge(ClientSession s, String directoryUrl, long now) {
        Document old = new Document("directory", directoryUrl).append("unlistedSince", new Document("$lt", new Date(now - PURGE_AFTER_MS)));
        for (Document row : collection(STORES).find(s, old)) {
            String storeUrl = row.getString("_id");
            logger.info("Store {} has not been listed for {} days; removing what is on record of it", storeUrl, PURGE_AFTER_MS / 86_400_000L);
            collection(STORE_PUBKEYS).deleteMany(s, new Document("store", storeUrl));
            collection(STORES).deleteOne(s, new Document("_id", storeUrl));
        }
    }

    /**
     * The indexes of the two collections. Created here, on first use, and not with the other
     * indexes, which are only created for a new database.
     */
    private static void ensureIndexes(ClientSession s) {
        if (indexesEnsured) {
            return;
        }
        collection(STORES).createIndex(s, ascending("directory"));
        collection(STORE_PUBKEYS).createIndex(s, ascending("store", "pubkey"), new IndexOptions().unique(true));
        collection(STORE_PUBKEYS).createIndex(s, ascending("pubkey"));
        indexesEnsured = true;
    }

    /**
     * A GET request to a directory or store. Redirects are not followed: neither has a reason
     * to send this registry elsewhere, and following one would let it choose where this
     * registry sends requests. The timeouts are the ones of {@link NanopubUtils#getHttpClient()},
     * which a request's own configuration replaces.
     */
    static HttpGet get(String url) throws IOException {
        HttpGet get;
        try {
            get = new HttpGet(url);
        } catch (IllegalArgumentException ex) {
            throw new IOException("invalid URL: " + url);
        }
        get.setConfig(RequestConfig.custom().setConnectTimeout(10000).setConnectionRequestTimeout(10000).setSocketTimeout(10000)
                .setCookieSpec(CookieSpecs.STANDARD).setRedirectsEnabled(false).build());
        return get;
    }

    /**
     * Reads the body of an answer, up to {@link #MAX_RESPONSE_BYTES}.
     */
    static String readBounded(CloseableHttpResponse resp) throws IOException {
        if (resp.getEntity() == null) {
            throw new IOException("empty answer");
        }
        return readBounded(resp.getEntity().getContent());
    }

    /**
     * Reads a stream to its end, up to {@link #MAX_RESPONSE_BYTES}, and closes it.
     */
    static String readBounded(InputStream stream) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = stream) {
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) >= 0) {
                if (out.size() + n > MAX_RESPONSE_BYTES) {
                    throw new IOException("answer longer than " + MAX_RESPONSE_BYTES + " bytes");
                }
                out.write(buffer, 0, n);
            }
        }
        return out.toString(StandardCharsets.UTF_8);
    }

}
