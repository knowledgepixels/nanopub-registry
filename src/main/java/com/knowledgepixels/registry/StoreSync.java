package com.knowledgepixels.registry;

import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.mongodb.client.ClientSession;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.bson.Document;
import org.eclipse.rdf4j.model.IRI;
import org.nanopub.Nanopub;
import org.nanopub.NanopubUtils;
import org.nanopub.jelly.MaybeNanopub;
import org.nanopub.jelly.NanopubStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import static com.knowledgepixels.registry.NanopubLoader.ENDORSE_TYPE;
import static com.knowledgepixels.registry.NanopubLoader.ENDORSE_TYPE_HASH;
import static com.knowledgepixels.registry.NanopubLoader.INTRO_TYPE;
import static com.knowledgepixels.registry.NanopubLoader.INTRO_TYPE_HASH;
import static com.knowledgepixels.registry.RegistryDB.collection;
import static com.knowledgepixels.registry.StoreDirectories.STORES;
import static com.knowledgepixels.registry.StoreDirectories.STORE_PUBKEYS;

/**
 * Takes from the stores of the directories among the peers what this registry lacks, one
 * store and pubkey at a time (see {@link StoreDirectories} for what a store is and for the
 * rows this works through).
 *
 * <p>
 * A store cannot change, so each row of {@code storePubkeys} is worked through once:
 *
 * <ul>
 *   <li>the <em>core lists</em> of the pubkey, its introductions and endorsements, if this
 *       registry keeps them, which it does for the accounts the trust calculation reaches.
 *       Like the core lists from a live peer, they are taken whatever the quota. Recorded as
 *       {@code coreDone}.</li>
 *   <li>the <em>full lists</em>, if the pubkey is a loaded account, with coverage and quota
 *       applied as for a live peer. Recorded as {@code fullDone}, or as {@code blockedAtQuota}
 *       if the quota kept some of it out, in which case the row is due again once the quota
 *       has grown.</li>
 * </ul>
 *
 * <p>
 * This runs in the idle branch of {@code LOAD_FULL}, never inside the trust calculation, so
 * a slow store holds up neither. What the core lists bring sets the trust update trigger, and
 * the next calculation counts it; a chain of endorsements that only a store holds is so
 * followed one calculation per step. It never changes the status of an account: that is part
 * of the published trust state, and has to come out the same on a registry that got the same
 * nanopubs from a live peer instead.
 *
 * <p>
 * Nothing is recorded as done on the strength of an answer that was not checked: every answer
 * has to be that of a read-only registry announcing the checksum the row is for, and a list
 * has to be as long as the store said it is.
 */
public final class StoreSync {

    private StoreSync() {
    }

    private static final Logger logger = LoggerFactory.getLogger(StoreSync.class);

    /**
     * How long a store is left alone after an answer of it failed or was not as it should be.
     */
    static final long PAUSE_MS = 10 * 60 * 1000;

    /**
     * How long one pass may take. A list that takes longer is gone on with in the next pass,
     * from where this one stopped. Kept short, as the pass runs on the task thread: while it
     * runs, nothing new is taken from the live peers, and no trust calculation starts.
     */
    static final long PASS_BUDGET_MS = 30 * 1000;

    /**
     * When {@link #next} looks at the database next. It is called on every round of the
     * loading cycle; with nothing due it should cost nothing for a while. Only kept in memory.
     */
    private static volatile long nextLookAt = 0;

    private static final Map<String, Long> pausedUntil = new ConcurrentHashMap<>();

    /**
     * Forgets what is remembered between passes. For tests.
     */
    static void forgetAll() {
        nextLookAt = 0;
        pausedUntil.clear();
    }

    /**
     * Works through one row that is due, if there is one. Called by {@code LOAD_FULL} when it
     * has no account to load. Nothing here fails the task: a pass that goes wrong is logged,
     * records nothing, and its store is left alone for {@link #PAUSE_MS}.
     *
     * @param s the MongoDB client session
     */
    static void next(ClientSession s) {
        if (!StoreDirectories.isEnabled()) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now < nextLookAt) {
            return;
        }
        Document row = null;
        try {
            List<String> leftAlone = storesLeftAlone(s, now);
            boolean core = true;
            row = dueCoreRow(s, leftAlone);
            if (row == null) {
                core = false;
                row = dueFullRow(s, leftAlone);
            }
            if (row == null) {
                nextLookAt = now + 60_000;
                return;
            }
            if (core) {
                passCore(s, row, now + PASS_BUDGET_MS);
            } else {
                passFull(s, row, now + PASS_BUDGET_MS);
            }
        } catch (IOException | RuntimeException ex) {
            if (row == null) {
                logger.warn("Looking for what to take from the stores failed: {}", ex.getMessage(), ex);
                nextLookAt = now + 60_000;
            } else {
                pause(row.getString("store"), ex.getMessage());
            }
        }
    }

    private static void pause(String storeUrl, String reason) {
        logger.warn("Store {}: {}; leaving it alone for {} minutes", storeUrl, reason, PAUSE_MS / 60_000);
        pausedUntil.put(storeUrl, System.currentTimeMillis() + PAUSE_MS);
    }

    /**
     * The stores nothing is asked of now: the ones on a pause, and the ones their directory
     * does not list any more, which most likely are not there to answer.
     */
    private static List<String> storesLeftAlone(ClientSession s, long now) {
        pausedUntil.values().removeIf(until -> until <= now);
        Set<String> stores = new HashSet<>(pausedUntil.keySet());
        for (Document store : collection(STORES).find(s, new Document("unlistedSince", new Document("$ne", null))).projection(new Document("_id", 1))) {
            stores.add(store.getString("_id"));
        }
        return new ArrayList<>(stores);
    }

    /**
     * A row whose core lists have not been taken, of a pubkey whose core lists this registry
     * keeps. Looked for from the lists, of which there are as many as reached accounts, not
     * from the rows, most of which may be of pubkeys nobody has approved.
     */
    private static Document dueCoreRow(ClientSession s, List<String> leftAlone) {
        return collection("lists").aggregate(s, List.of(
                new Document("$match", new Document("type", INTRO_TYPE_HASH).append("status", EntryStatus.loaded.getValue())),
                new Document("$lookup", new Document("from", STORE_PUBKEYS).append("localField", "pubkey").append("foreignField", "pubkey").append("as", "row")),
                new Document("$unwind", "$row"),
                new Document("$match", new Document("row.coreDone", null).append("row.store", new Document("$nin", leftAlone))),
                new Document("$limit", 1),
                new Document("$replaceRoot", new Document("newRoot", "$row")))).first();
    }

    /**
     * A row whose full lists have not been taken under the coverage in effect, of a pubkey
     * that is a loaded account, and that is not waiting for a larger quota.
     */
    private static Document dueFullRow(ClientSession s, List<String> leftAlone) {
        return collection(Collection.ACCOUNTS.toString()).aggregate(s, List.of(
                new Document("$match", new Document("status", EntryStatus.loaded.getValue()).append("pubkey", new Document("$ne", "$"))),
                new Document("$lookup", new Document("from", STORE_PUBKEYS).append("localField", "pubkey").append("foreignField", "pubkey").append("as", "row")),
                new Document("$unwind", "$row"),
                new Document("$match", new Document("row.fullDone", new Document("$ne", coverageFingerprint()))
                        .append("row.store", new Document("$nin", leftAlone))
                        .append("$or", List.of(new Document("row.blockedAtQuota", null),
                                new Document("$expr", new Document("$gt", List.of("$quota", "$row.blockedAtQuota")))))),
                new Document("$limit", 1),
                new Document("$replaceRoot", new Document("newRoot", "$row")))).first();
    }

    /**
     * What the full lists were taken under. A registry whose covered types change takes other
     * lists, so what was done under the old coverage does not count as done.
     */
    static String coverageFingerprint() {
        return "types: " + CoverageFilter.getConfiguredTypes();
    }

    /**
     * Records something on a row, if it is still the row of the checksum the pass was for.
     */
    private static void record(ClientSession s, Document row, Document update) {
        collection(STORE_PUBKEYS).updateOne(s,
                new Document("store", row.getString("store")).append("pubkey", row.getString("pubkey")).append("checksum", row.getString("checksum")),
                update);
    }

    /**
     * What is counted while a list is read from a store, and whether it started where asked.
     */
    private static final class Reading {
        final AtomicLong received = new AtomicLong();
        volatile boolean wrongStart = false;
    }

    /**
     * A stream of a list of a store, cut off at the number of nanopubs that are left of the
     * list, at the end of the pass's time, and right away if it does not start with the
     * nanopub it was asked to go on from: a store that does not skip ahead as asked would
     * otherwise serve what this registry has, and pass for one that has nothing more.
     */
    private static Stream<MaybeNanopub> guarded(Stream<MaybeNanopub> stream, Missing missing, long deadline, Reading reading) {
        return stream.limit(missing.expected()).takeWhile(m -> {
            if (System.currentTimeMillis() >= deadline) {
                return false;
            }
            if (reading.received.get() == 0 && m.isSuccess()
                    && !missing.firstNp().equals(net.trustyuri.TrustyUriUtils.getArtifactCode(m.getNanopub().getUri().stringValue()))) {
                reading.wrongStart = true;
                return false;
            }
            reading.received.incrementAndGet();
            return true;
        });
    }

    /**
     * Whether a list was read to its end; false if the pass ran out of time first.
     *
     * @throws IOException if the store did not serve what it said the list holds
     */
    private static boolean readToTheEnd(Reading reading, Missing missing, long deadline, String typeHash, String pubkey) throws IOException {
        if (reading.wrongStart) {
            throw new IOException("its list " + typeHash + " of pubkey " + pubkey + " does not go on with " + missing.firstNp() + " as asked");
        }
        if (reading.received.get() == missing.expected()) {
            return true;
        }
        if (System.currentTimeMillis() < deadline) {
            throw new IOException("its list " + typeHash + " of pubkey " + pubkey + " ended after " + reading.received.get() + " of " + missing.expected() + " nanopubs");
        }
        return false;
    }

    // ------------------------------------------------------------------ core lists

    /**
     * Takes the introductions and endorsements of a pubkey from a store.
     */
    private static void passCore(ClientSession s, Document row, long deadline) throws IOException {
        String store = row.getString("store");
        String checksum = row.getString("checksum");
        String pubkey = row.getString("pubkey");
        Map<String, NanopubLoader.PeerList> lists = retrieveListsFromStore(store, checksum, pubkey);
        long before = coreEntryCount(s, pubkey);
        boolean complete = true;
        for (String type : List.of(INTRO_TYPE, ENDORSE_TYPE)) {
            String typeHash = type.equals(INTRO_TYPE) ? INTRO_TYPE_HASH : ENDORSE_TYPE_HASH;
            Missing missing = missing(s, store, checksum, pubkey, typeHash, lists.get(typeHash));
            if (missing == null) {
                continue;
            }
            Reading reading = new Reading();
            try (Stream<MaybeNanopub> stream = retrieveNanopubsFromStore(store, checksum, pubkey, typeHash, missing.afterChecksum())) {
                NanopubLoader.loadStreamInParallel(guarded(stream, missing, deadline, reading), np -> {
                    // A list of a type is for the nanopubs of that type and the ones that
                    // invalidate them. Anything else a store has on it is passed over: it
                    // would be stored whatever the pubkey's quota.
                    Set<IRI> types = NanopubUtils.getTypes(np);
                    if (!RegistryDB.hasType(types, type) && Utils.getInvalidatedNanopubIds(np).isEmpty()) {
                        logger.debug("Store {}: {} on the list of type {} of pubkey {} neither has that type nor invalidates anything; passing it over", store, np.getUri(), type, pubkey);
                        return;
                    }
                    try (ClientSession ws = RegistryDB.getClient().startSession()) {
                        // Before it is stored, as the trigger only fires on what is new.
                        TrustUpdateTrigger.noteIncoming(ws, np);
                        RegistryDB.loadNanopub(ws, np, pubkey, type);
                    }
                });
            }
            if (!readToTheEnd(reading, missing, deadline, typeHash, pubkey)) {
                complete = false;
                break;
            }
        }
        long added = coreEntryCount(s, pubkey) - before;
        if (added > 0) {
            logger.info("Store {}: took {} introduction(s) and endorsement(s) of pubkey {}", store, added, pubkey);
        }
        if (complete) {
            record(s, row, new Document("$set", new Document("coreDone", new Date())));
        } else if (added == 0) {
            throw new IOException("a pass over the core lists of pubkey " + pubkey + " took longer than " + PASS_BUDGET_MS / 1000 + "s and brought nothing");
        }
    }

    private static long coreEntryCount(ClientSession s, String pubkey) {
        return collection("listEntries").countDocuments(s, new Document("pubkey", pubkey)
                .append("type", new Document("$in", List.of(INTRO_TYPE_HASH, ENDORSE_TYPE_HASH))));
    }

    // ------------------------------------------------------------------ full lists

    /**
     * Takes the nanopubs of a loaded account from a store, as far as coverage and quota allow.
     */
    private static void passFull(ClientSession s, Document row, long deadline) throws IOException {
        String store = row.getString("store");
        String checksum = row.getString("checksum");
        String pubkey = row.getString("pubkey");
        Map<String, NanopubLoader.PeerList> lists = retrieveListsFromStore(store, checksum, pubkey);
        long before = AgentFilter.getPublishedCount(s, pubkey);
        boolean stoppedAtQuota = false;
        boolean complete = true;
        List<String> loadedFrom = new ArrayList<>();
        // The order LOAD_FULL loads the lists of an account in: the maintenance lists first
        // and then from the shortest, if the quota cannot take them all (issue #260).
        for (String typeHash : Task.loadOrder(s, pubkey, Map.of(store, lists))) {
            NanopubLoader.PeerList list = lists.get(typeHash);
            boolean maintenanceList = AgentFilter.isMaintenanceList(typeHash, pubkey);
            // A list is taken as a whole or not at all (issue #287). Going by the sizes
            // first, which costs nothing: the entries of a long list that does not fit are
            // not even asked for.
            if (list != null && !sameAsHere(s, pubkey, typeHash, list) && !AgentFilter.seemsToFit(s, pubkey, typeHash, list.size())) {
                logger.info("Store {}: the {} entries of list {} of pubkey {} do not fit into the room its quota has left ({}); leaving the list out",
                        store, list.size(), typeHash, pubkey, AgentFilter.getRoom(s, pubkey));
                stoppedAtQuota = true;
                continue;
            }
            Missing missing = missing(s, store, checksum, pubkey, typeHash, list);
            if (missing == null) {
                continue;
            }
            // And then by what the list lacks here, which the sizes do not tell if this
            // registry's list has entries that the store's has not.
            if (!maintenanceList && missing.lacking() > AgentFilter.getRoom(s, pubkey)) {
                logger.info("Store {}: list {} of pubkey {} has {} nanopub(s) more than this registry's, which do not fit into the room its quota has left ({}); leaving the list out",
                        store, typeHash, pubkey, missing.lacking(), AgentFilter.getRoom(s, pubkey));
                stoppedAtQuota = true;
                continue;
            }
            AtomicBoolean full = new AtomicBoolean(false);
            Reading reading = new Reading();
            try (Stream<MaybeNanopub> stream = retrieveNanopubsFromStore(store, checksum, pubkey, typeHash, missing.afterChecksum())) {
                Task.loadPeerList(guarded(stream, missing, deadline, reading), pubkey, maintenanceList, full, new AtomicLong());
            }
            loadedFrom.add(typeHash);
            if (full.get()) {
                // The quota was reached all the same, by what came in from elsewhere in
                // the meantime. Nothing but maintenance nanopubs fits any more, and their
                // lists come first in the order.
                stoppedAtQuota = true;
                break;
            } else if (!readToTheEnd(reading, missing, deadline, typeHash, pubkey)) {
                complete = false;
                break;
            }
        }
        long added = AgentFilter.getPublishedCount(s, pubkey) - before;
        if (added > 0) {
            logger.info("Store {}: took {} nanopub(s) of pubkey {}", store, added, pubkey);
        }
        if (!complete) {
            // The row stays due, and the next pass goes on, also if a list was left out for
            // the quota before the time ran out in another one.
            if (added == 0) {
                throw new IOException("a pass over the lists of pubkey " + pubkey + " took longer than " + PASS_BUDGET_MS / 1000 + "s and brought nothing");
            }
        } else if (stoppedAtQuota) {
            // Due again once the quota has grown. The account stays as it is: a registry that
            // got the same nanopubs from a live peer would not have marked it capped either.
            int quota = AgentFilter.getQuota(s, pubkey);
            logger.info("Store {}: holds more nanopubs of pubkey {} than its quota of {} takes", store, pubkey, quota);
            record(s, row, new Document("$set", new Document("blockedAtQuota", quota)));
        } else if (added == 0 || nothingLeft(s, store, checksum, pubkey, lists, loadedFrom)) {
            // All of it is on this registry's lists, or what is not cannot be taken: not
            // covered, or refused for good. Something that was only refused for now, such as
            // a retraction that came before what it retracts, is taken by the next pass,
            // after which nothing is added any more.
            record(s, row, new Document("$set", new Document("fullDone", coverageFingerprint()).append("fullDoneAt", new Date()))
                    .append("$unset", new Document("blockedAtQuota", "")));
        }
    }

    /**
     * Whether everything on the given lists of a store is on this registry's lists now.
     */
    private static boolean nothingLeft(ClientSession s, String store, String checksum, String pubkey,
                                       Map<String, NanopubLoader.PeerList> lists, List<String> typeHashes) throws IOException {
        for (String typeHash : typeHashes) {
            if (missing(s, store, checksum, pubkey, typeHash, lists.get(typeHash)) != null) {
                return false;
            }
        }
        return true;
    }

    // ------------------------------------------------------------------ what a list lacks

    /**
     * Where to go on reading a list of a store: after the entry with this checksum (null for
     * the start), with this nanopub, which leaves this many entries, of which this registry's
     * list lacks this many.
     */
    record Missing(String afterChecksum, String firstNp, long expected, long lacking) {
    }

    /**
     * Whether a list of a store holds the nanopubs that this registry's list of the same
     * pubkey and type holds, going by the checksums, or nothing at all.
     */
    private static boolean sameAsHere(ClientSession s, String pubkey, String typeHash, NanopubLoader.PeerList storeList) {
        return storeList.size() == 0
                || (storeList.checksum() != null && storeList.checksum().equals(RegistryDB.getListChecksum(s, pubkey, typeHash)));
    }

    /**
     * Compares a list of a store with this registry's list of the same pubkey and type.
     *
     * @return where the first nanopub is that this registry's list lacks, or null if it lacks
     * none: the store has no such list, the two lists hold the same nanopubs (equal checksums),
     * or every entry of the store's is on this registry's
     */
    private static Missing missing(ClientSession s, String store, String checksum, String pubkey, String typeHash, NanopubLoader.PeerList storeList) throws IOException {
        if (storeList == null || sameAsHere(s, pubkey, typeHash, storeList)) {
            return null;
        }
        List<Entry> entries = retrieveEntriesFromStore(store, checksum, pubkey, typeHash, storeList.size());
        int first = -1;
        long lacking = 0;
        for (int from = 0; from < entries.size(); from += 1000) {
            List<Entry> batch = entries.subList(from, Math.min(from + 1000, entries.size()));
            Set<String> held = new HashSet<>();
            for (Document d : collection("listEntries").find(s, new Document("pubkey", pubkey).append("type", typeHash)
                    .append("np", new Document("$in", batch.stream().map(Entry::np).toList()))).projection(new Document("np", 1))) {
                held.add(d.getString("np"));
            }
            for (int i = 0; i < batch.size(); i++) {
                if (!held.contains(batch.get(i).np())) {
                    if (first < 0) {
                        first = from + i;
                    }
                    lacking++;
                }
            }
        }
        if (first < 0) {
            return null;
        }
        return new Missing(first == 0 ? null : entries.get(first - 1).checksum(), entries.get(first).np(), entries.size() - first, lacking);
    }

    // ------------------------------------------------------------------ requests to a store

    /**
     * An entry of a list as a store serves it: the artifact code of the nanopub, and the
     * checksum of the list up to it.
     */
    record Entry(String np, String checksum) {
    }

    private static CloseableHttpResponse ask(String url, String checksum) throws IOException {
        HttpGet get = StoreDirectories.get(url);
        CloseableHttpResponse resp = NanopubUtils.getHttpClient().execute(get);
        try {
            StoreDirectories.checkStoreResponse(resp, checksum);
        } catch (IOException ex) {
            resp.close();
            throw ex;
        }
        return resp;
    }

    /**
     * The lists a store has of a pubkey, with their sizes and checksums.
     *
     * @throws IOException if the store does not answer as the store with that checksum
     */
    static Map<String, NanopubLoader.PeerList> retrieveListsFromStore(String storeUrl, String checksum, String pubkeyHash) throws IOException {
        try (CloseableHttpResponse resp = ask(storeUrl + "list/" + pubkeyHash + ".json", checksum);
             InputStream is = resp.getEntity().getContent()) {
            return NanopubLoader.parsePeerLists(is);
        } catch (RuntimeException ex) {
            throw new IOException("its lists of pubkey " + pubkeyHash + " could not be read: " + ex.getMessage());
        }
    }

    /**
     * The entries of a list of a store, in the order of the list.
     *
     * @param size how many the store said there are
     * @throws IOException if the store does not answer as the store with that checksum, or
     *                     with another number of entries than it said
     */
    static List<Entry> retrieveEntriesFromStore(String storeUrl, String checksum, String pubkeyHash, String typeHash, long size) throws IOException {
        List<Entry> entries = new ArrayList<>();
        try (CloseableHttpResponse resp = ask(storeUrl + "list/" + pubkeyHash + "/" + typeHash + ".json", checksum);
             JsonReader reader = new JsonReader(new InputStreamReader(resp.getEntity().getContent(), StandardCharsets.UTF_8))) {
            reader.beginArray();
            while (reader.hasNext()) {
                String np = null;
                String entryChecksum = null;
                reader.beginObject();
                while (reader.hasNext()) {
                    String name = reader.nextName();
                    if (name.equals("np") && reader.peek() == JsonToken.STRING) {
                        np = reader.nextString();
                    } else if (name.equals("checksum") && reader.peek() == JsonToken.STRING) {
                        entryChecksum = reader.nextString();
                    } else {
                        reader.skipValue();
                    }
                }
                reader.endObject();
                if (np == null || entryChecksum == null) {
                    throw new IOException("an entry of its list " + typeHash + " of pubkey " + pubkeyHash + " lacks its nanopub or checksum");
                }
                entries.add(new Entry(np, entryChecksum));
                if (entries.size() > size) {
                    throw new IOException("its list " + typeHash + " of pubkey " + pubkeyHash + " has more than the " + size + " entries it said");
                }
            }
            reader.endArray();
        } catch (RuntimeException ex) {
            throw new IOException("its list " + typeHash + " of pubkey " + pubkeyHash + " could not be read: " + ex.getMessage());
        }
        if (entries.size() != size) {
            throw new IOException("its list " + typeHash + " of pubkey " + pubkeyHash + " has " + entries.size() + " entries, not the " + size + " it said");
        }
        return entries;
    }

    /**
     * The nanopubs on a list of a store, from the start or after the entry with the given
     * checksum.
     *
     * @throws IOException if the store does not answer as the store with that checksum
     */
    static Stream<MaybeNanopub> retrieveNanopubsFromStore(String storeUrl, String checksum, String pubkeyHash, String typeHash, String afterChecksum) throws IOException {
        String url = storeUrl + "list/" + pubkeyHash + "/" + typeHash + ".jelly";
        if (afterChecksum != null) {
            url += "?afterChecksums=" + afterChecksum;
        }
        CloseableHttpResponse resp = ask(url, checksum);
        try {
            return NanopubStream.fromByteStream(resp.getEntity().getContent()).getAsNanopubs().onClose(() -> {
                try {
                    resp.close();
                } catch (IOException ex) {
                    logger.debug("Error closing the answer of store {}", storeUrl, ex);
                }
            });
        } catch (IOException | RuntimeException ex) {
            resp.close();
            throw ex;
        }
    }

}
