package com.knowledgepixels.registry;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mongodb.ErrorCategory;
import com.mongodb.MongoWriteException;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoCursor;
import net.trustyuri.TrustyUriUtils;
import net.trustyuri.rdf.RdfModule;
import org.apache.http.Header;
import org.apache.http.HttpResponse;
import org.apache.http.client.HttpClient;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.util.EntityUtils;
import org.bson.Document;
import org.bson.types.Binary;
import org.eclipse.rdf4j.common.exception.RDF4JException;
import org.eclipse.rdf4j.rio.RDFFormat;
import org.nanopub.MalformedNanopubException;
import org.nanopub.Nanopub;
import org.nanopub.NanopubImpl;
import org.nanopub.NanopubUtils;
import org.nanopub.extra.server.GetNanopub;
import org.nanopub.jelly.JellyUtils;
import org.nanopub.jelly.MaybeNanopub;
import org.nanopub.jelly.NanopubStream;
import org.nanopub.trusty.TrustyNanopubUtils;
import org.nanopub.vocabulary.NPX;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static com.knowledgepixels.registry.RegistryDB.has;
import static com.knowledgepixels.registry.RegistryDB.insert;

public class NanopubLoader {

    private NanopubLoader() {
    }

    public final static String INTRO_TYPE = NPX.DECLARED_BY.stringValue();
    public final static String INTRO_TYPE_HASH = Utils.getHash(INTRO_TYPE);
    public final static String ENDORSE_TYPE = Utils.APPROVES_OF.stringValue();
    public final static String ENDORSE_TYPE_HASH = Utils.getHash(ENDORSE_TYPE);
    private static final Logger logger = LoggerFactory.getLogger(NanopubLoader.class);

    // TODO Distinguish and support these cases:
    //      1. Simple load: load to the core lists it belongs on if pubkey is "core-loaded", or load to all lists if pubkey is "full-loaded"
    //      2. Core load: load to all core lists (initialize if needed), or load to all lists if pubkey is "full-loaded"
    //      3. Full load: load to all lists (initialize if needed)

    public static void simpleLoad(ClientSession mongoSession, String nanopubId) {
        simpleLoad(mongoSession, retrieveNanopub(mongoSession, nanopubId));
    }

    /**
     * Loads a nanopub that a source other than a publisher points to, by its id: the legacy
     * servers list ids of new nanopubs, which are then fetched from the peers. The local copy
     * is used if there is one. A fetched one is not stored as such, only if
     * {@link #loadFromPeer(ClientSession, Nanopub, String)} takes it.
     *
     * @return false if the nanopub could not be fetched, so that it is worth asking for again;
     * true if it was, whether or not this registry then took it
     */
    public static boolean loadFromPeer(ClientSession mongoSession, String nanopubId) {
        Nanopub np = retrieveLocalNanopub(mongoSession, nanopubId);
        if (np == null) {
            logger.debug("Nanopub {} not found locally; fetching from peers without persisting on retrieve", nanopubId);
            np = getNanopub(nanopubId);
        }
        if (np == null) {
            logger.warn("Could not retrieve nanopub {} from any peer; skipping load", nanopubId);
            return false;
        }
        String pubkey = RegistryDB.getPubkey(np);
        if (pubkey == null) {
            logger.warn("Skipping load of nanopub {}: no valid signature found, so its public key could not be determined", np.getUri());
            return true;
        }
        loadFromPeer(mongoSession, np, pubkey);
        return true;
    }

    /**
     * Loads a nanopub that a peer serves in peer sync, or that the legacy servers point to,
     * if this registry takes it (see {@link PublishPolicy#admitFromPeer}), the way
     * {@link #simpleLoad(ClientSession, Nanopub, String)} loads it. One that its approved
     * pubkey has no quota left for is not stored, and the pubkey's account is marked
     * {@code capped}: loaded as far as its quota allows, with more on the peers. Should its
     * quota grow, the trust calculation then hands it to {@code LOAD_FULL} to load the rest.
     *
     * @param mongoSession   the MongoDB client session
     * @param np             the nanopub
     * @param verifiedPubkey its public key, already verified
     */
    public static void loadFromPeer(ClientSession mongoSession, Nanopub np, String verifiedPubkey) {
        String pubkeyHash = Utils.getHash(verifiedPubkey);
        switch (PublishPolicy.admitFromPeer(mongoSession, np, pubkeyHash)) {
            case TAKE -> simpleLoad(mongoSession, np, verifiedPubkey);
            case OVER_QUOTA -> {
                logger.debug("Pubkey {} has reached its quota; not taking {} from a peer", pubkeyHash, np.getUri());
                recordQuotaReached(mongoSession, pubkeyHash);
            }
            case SKIP -> logger.debug("Not taking {} from a peer", np.getUri());
        }
    }

    /**
     * Marks the loaded accounts of a pubkey as {@code capped}, as {@code LOAD_FULL} does when it
     * stops at the quota. The trust calculation keeps the status (and hands the account back to
     * {@code LOAD_FULL} if its quota grows), and it is published in the trust state.
     *
     * <p>
     * Written to the accounts being calculated too, if a trust calculation is under way and has
     * staged the account as {@code loaded} already: its release replaces the accounts, which
     * would otherwise undo the mark until the next nanopub over the quota comes in.
     */
    static void recordQuotaReached(ClientSession mongoSession, String pubkeyHash) {
        Document loadedAccounts = new Document("pubkey", pubkeyHash).append("status", EntryStatus.loaded.getValue());
        Document markCapped = new Document("$set", new Document("status", EntryStatus.capped.getValue()));
        if (RegistryDB.collection(Collection.ACCOUNTS.toString()).updateMany(mongoSession, loadedAccounts, markCapped).getModifiedCount() > 0) {
            logger.info("Pubkey {} has reached its quota; marking its account as capped", pubkeyHash);
        }
        RegistryDB.collection("accounts_loading").updateMany(mongoSession, loadedAccounts, markCapped);
    }

    public static void simpleLoad(ClientSession mongoSession, Nanopub np) {
        String pubkey = RegistryDB.getPubkey(np);
        if (pubkey == null) {
            logger.warn("Skipping load of nanopub {}: no valid signature found, so its public key could not be determined", np.getUri());
            return;
        }
        simpleLoad(mongoSession, np, pubkey);
    }

    /**
     * Loads a nanopub to the appropriate lists, using a pre-verified public key
     * to skip redundant signature verification.
     */
    public static void simpleLoad(ClientSession mongoSession, Nanopub np, String verifiedPubkey) {
        // Checked before the nanopub is stored, as the trigger only fires on ones we don't have.
        TrustUpdateTrigger.noteIncoming(mongoSession, np);
        String pubkeyHash = Utils.getHash(verifiedPubkey);
        // TODO Do we need to load anything else here, into the other DB collections?
        if (has(mongoSession, "lists", new Document("pubkey", pubkeyHash).append("type", "$").append("status", "loaded"))) {
            logger.debug("Loading nanopub {} into full-loaded lists for pubkey {}", np.getUri(), pubkeyHash);
            RegistryDB.loadNanopubVerified(mongoSession, np, verifiedPubkey, pubkeyHash, "$");
        } else if (has(mongoSession, "lists", new Document("pubkey", pubkeyHash).append("type", INTRO_TYPE_HASH).append("status", "loaded"))) {
            // Only the core lists of this pubkey are kept so far. The nanopub joins the ones it
            // belongs on by its types, which for most nanopubs is neither: those are stored,
            // and get onto the other lists when these are loaded (see RUN_OPTIONAL_LOAD).
            logger.debug("Loading nanopub {} into the core lists (intro/endorse) it belongs on for pubkey {}", np.getUri(), pubkeyHash);
            RegistryDB.loadNanopubVerified(mongoSession, np, verifiedPubkey, pubkeyHash, INTRO_TYPE, ENDORSE_TYPE);
        } else {
            // Pubkey not yet loaded (unknown or in transitional "encountered" state): store the
            // nanopub in the nanopubs collection so it is not lost. RUN_OPTIONAL_LOAD will add it
            // to the appropriate lists once the pubkey's intro/endorse have been fetched.
            logger.debug("Pubkey {} not yet loaded; storing nanopub {} without adding it to any list yet", pubkeyHash, np.getUri());
            RegistryDB.loadNanopubVerified(mongoSession, np, verifiedPubkey, null);
            if (!has(mongoSession, "lists", new Document("pubkey", pubkeyHash).append("type", INTRO_TYPE_HASH))) {
                // Unknown pubkey: create encountered intro list so RUN_OPTIONAL_LOAD picks it up
                try {
                    logger.info("Encountered new pubkey {}; creating intro list entry so it can be processed by RUN_OPTIONAL_LOAD", pubkeyHash);
                    insert(mongoSession, "lists", new Document("pubkey", pubkeyHash)
                            .append("type", INTRO_TYPE_HASH)
                            .append("status", EntryStatus.encountered.getValue()));
                } catch (MongoWriteException e) {
                    if (e.getError().getCategory() != ErrorCategory.DUPLICATE_KEY) {
                        throw e;
                    }
                    logger.debug("Intro list entry for pubkey {} was already created concurrently; ignoring duplicate-key error", pubkeyHash);
                }
            }
        }
    }

    private static final int LOAD_PARALLELISM = Integer.parseInt(
            Utils.getEnv("REGISTRY_LOAD_PARALLELISM", String.valueOf(Runtime.getRuntime().availableProcessors())));

    /**
     * Processes a stream of nanopubs in parallel using a thread pool.
     * Each worker thread uses its own MongoDB ClientSession.
     * Backpressure is applied via a semaphore to avoid unbounded memory growth.
     * <p>
     * The list appends of the processed nanopubs happen in stream order: each nanopub gets a
     * ticket, and {@code RegistryDB} waits for that ticket's turn before appending to the lists
     * (see {@link AppendOrder}). Verification and storage of the nanopub itself run in parallel.
     *
     * @param stream    the nanopub stream to process
     * @param processor consumer that processes each nanopub (called with its own ClientSession)
     */
    public static void loadStreamInParallel(Stream<MaybeNanopub> stream, Consumer<Nanopub> processor) {
        if (LOAD_PARALLELISM <= 1) {
            // Fall back to sequential processing
            logger.debug("REGISTRY_LOAD_PARALLELISM={}; processing nanopub stream sequentially", LOAD_PARALLELISM);
            stream.forEach(m -> {
                if (!m.isSuccess()) {
                    logger.error("Failed to download a nanopub from the stream; aborting task");
                    throw new AbortingTaskException("Failed to download nanopub; aborting task...");
                }
                processor.accept(m.getNanopub());
            });
            return;
        }

        logger.debug("Processing nanopub stream in parallel with {} worker threads", LOAD_PARALLELISM);
        AtomicReference<Exception> error;
        try (ExecutorService executor = Executors.newFixedThreadPool(LOAD_PARALLELISM)) {
            Semaphore semaphore = new Semaphore(LOAD_PARALLELISM * 2);
            AppendOrder order = new AppendOrder();
            error = new AtomicReference<>();

            try {
                stream.forEach(m -> {
                    if (error.get() != null) {
                        return;
                    }
                    if (!m.isSuccess()) {
                        logger.error("Failed to download a nanopub from the stream; aborting remaining work");
                        error.compareAndSet(null, new AbortingTaskException("Failed to download nanopub; aborting task..."));
                        return;
                    }
                    Nanopub np = m.getNanopub();
                    try {
                        semaphore.acquire();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        logger.warn("Interrupted while waiting for a free worker slot; aborting parallel load", e);
                        error.compareAndSet(null, e);
                        return;
                    }
                    // Tickets are issued in stream order, and the executor starts the jobs in
                    // submission order, so the lowest unfinished ticket is always running.
                    long ticket = order.issue();
                    executor.submit(() -> order.run(ticket, () -> {
                        try {
                            processor.accept(np);
                        } catch (Exception e) {
                            logger.error("Worker thread failed while processing nanopub {}: {}", np.getUri(), e.getMessage(), e);
                            error.compareAndSet(null, e);
                        } finally {
                            semaphore.release();
                        }
                    }));
                });
            } finally {
                executor.shutdown();
                try {
                    if (!executor.awaitTermination(1, TimeUnit.HOURS)) {
                        logger.warn("Worker pool did not terminate within the 1-hour timeout after shutdown");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    logger.warn("Interrupted while waiting for worker pool to terminate", e);
                }
                // Also when the stream broke: the entries still pending belong to nanopubs that
                // are stored, so they are written rather than left for a later load to redo.
                if (order.batch().hasPending()) {
                    try (ClientSession s = RegistryDB.getClient().startSession()) {
                        order.batch().flush(s);
                    } catch (Exception e) {
                        logger.error("Failed to write the last list entries of the load: {}", e.getMessage(), e);
                        error.compareAndSet(null, e);
                    }
                }
            }
        }

        if (error.get() != null) {
            logger.error("Parallel nanopub loading failed: {}", error.get().getMessage());
            if (error.get() instanceof RuntimeException re) {
                throw re;
            }
            throw new RuntimeException("Parallel loading failed", error.get());
        }
    }

    /**
     * Retrieve Nanopubs from the peers of this Nanopub Registry.
     *
     * @param typeHash   The hash of the type of the Nanopub to retrieve.
     * @param pubkeyHash The hash of the pubkey of the Nanopub to retrieve.
     * @return A stream of MaybeNanopub objects, or an empty stream if no peer is available.
     */
    public static Stream<MaybeNanopub> retrieveNanopubsFromPeers(String typeHash, String pubkeyHash) {
        return retrieveNanopubsFromPeers(typeHash, pubkeyHash, null);
    }

    /**
     * Retrieve Nanopubs from the peers, optionally skipping ahead using checksums.
     *
     * @param typeHash       The hash of the type of the Nanopub to retrieve.
     * @param pubkeyHash     The hash of the pubkey of the Nanopub to retrieve.
     * @param afterChecksums Comma-separated checksums for skip-ahead (geometric fallback), or null for full fetch.
     * @return A stream of MaybeNanopub objects, or an empty stream if no peer is available.
     */
    public static Stream<MaybeNanopub> retrieveNanopubsFromPeers(String typeHash, String pubkeyHash, String afterChecksums) {
        // TODO Move the code of this method to nanopub-java library.

        if (!Utils.isPubkeyHash(pubkeyHash)) {
            // Not asked of any peer: it would be made a part of the request URL as it is.
            logger.warn("Not asking the peers for a list of '{}', which is not the hash of a pubkey", pubkeyHash);
            return Stream.empty();
        }
        List<String> peerUrlsToTry = new ArrayList<>(RegistryPeerConnector.livePeerUrls());
        Collections.shuffle(peerUrlsToTry);
        if (peerUrlsToTry.isEmpty()) {
            logger.warn("No peers configured; cannot retrieve nanopub list for pubkey {} / type {}", pubkeyHash, typeHash);
        }
        for (String peerUrl : peerUrlsToTry) {
            Stream<MaybeNanopub> stream = retrieveNanopubsFromPeer(peerUrl, typeHash, pubkeyHash, afterChecksums);
            if (stream != null) {
                return stream;
            }
        }
        logger.warn("Exhausted all peers without successfully retrieving nanopub list for pubkey {} / type {}", pubkeyHash, typeHash);
        return Stream.empty();
    }

    /**
     * Retrieve a list of Nanopubs from one peer, optionally skipping ahead using checksums.
     *
     * @param peerUrl        The URL of the peer.
     * @param typeHash       The hash of the type of the list.
     * @param pubkeyHash     The hash of the pubkey of the list.
     * @param afterChecksums Comma-separated checksums for skip-ahead (geometric fallback), or null for full fetch.
     * @return A stream of MaybeNanopub objects, or null if the peer did not answer with the list
     * or is not one to load from: an HTTP error, a missing registry status or one other than
     * ready or updating, a registry that declares itself read-only, or a failed connection.
     */
    public static Stream<MaybeNanopub> retrieveNanopubsFromPeer(String peerUrl, String typeHash, String pubkeyHash, String afterChecksums) {
        if (!Utils.isPubkeyHash(pubkeyHash)) {
            logger.warn("Not asking peer {} for a list of '{}', which is not the hash of a pubkey", peerUrl, pubkeyHash);
            return null;
        }
        String requestUrl = peerUrl + "list/" + pubkeyHash + "/" + typeHash + ".jelly";
        if (afterChecksums != null) {
            requestUrl += "?afterChecksums=" + afterChecksums;
        }
        logger.debug("Fetching nanopub list from peer: {}", requestUrl);
        try {
            CloseableHttpResponse resp = NanopubUtils.getHttpClient().execute(new HttpGet(requestUrl));
            int httpStatus = resp.getStatusLine().getStatusCode();
            if (httpStatus < 200 || httpStatus >= 300) {
                logger.warn("Peer {} returned HTTP {} for nanopub list request {}; not using it", peerUrl, httpStatus, requestUrl);
                EntityUtils.consumeQuietly(resp.getEntity());
                return null;
            }
            Header nrStatus = resp.getFirstHeader("Nanopub-Registry-Status");
            if (nrStatus == null) {
                logger.warn("Peer {} did not return a Nanopub-Registry-Status header for {}; not using it", peerUrl, requestUrl);
                EntityUtils.consumeQuietly(resp.getEntity());
                return null;
            } else if (!isUsableStatus(nrStatus.getValue())) {
                logger.warn("Skipping peer {}: registry status is '{}' (expected 'ready' or 'updating')", peerUrl, nrStatus.getValue());
                EntityUtils.consumeQuietly(resp.getEntity());
                return null;
            }
            if (RegistryPeerConnector.isReadOnly(resp)) {
                // Its lists hold what the network held when its file was built, and nothing
                // since (issue #268).
                logger.debug("Skipping peer {}: it is read-only", peerUrl);
                EntityUtils.consumeQuietly(resp.getEntity());
                return null;
            }
            logger.debug("Successfully fetched nanopub list from peer {} (status: {})", peerUrl, nrStatus.getValue());
            InputStream is = resp.getEntity().getContent();
            return NanopubStream.fromByteStream(is).getAsNanopubs().onClose(() -> {
                try {
                    resp.close();
                } catch (IOException e) {
                    logger.debug("Error closing HTTP response from peer {}", peerUrl, e);
                }
            });
        } catch (UnsupportedOperationException | IllegalArgumentException | IOException ex) {
            // IllegalArgumentException: a request URL that is none, which fails for this
            // peer and list and must not fail the task that asks.
            logger.warn("Failed to fetch nanopub list from peer {} ({}): {}", peerUrl, requestUrl, ex.getMessage(), ex);
            return null;
        }
    }

    private static boolean isUsableStatus(String registryStatus) {
        return "ready".equals(registryStatus) || "updating".equals(registryStatus);
    }

    /**
     * A list of a pubkey as a peer reports it in {@code /list/<pubkey>.json}.
     *
     * @param size     the number of its entries
     * @param checksum the checksum of its last entry, which only depends on which nanopubs are on
     *                 the list, not on their order; null if the list is empty, or if the peer
     *                 does not report checksums (a version before issue #266)
     * @param loaded   whether the peer has loaded the list, which it says with the status
     *                 {@code loaded}; true as well if it gives no status. A list that is not
     *                 loaded does not show what the peer holds: for the list of all nanopubs of
     *                 a pubkey it has not approved yet, it holds them without listing them
     */
    public record PeerList(long size, String checksum, boolean loaded) {

        /**
         * A list the peer has loaded.
         */
        public PeerList(long size, String checksum) {
            this(size, checksum, true);
        }

    }

    /**
     * The lists of a pubkey on each peer that answers, for comparing them with this registry's:
     * by peer URL in random order, and for each peer by type hash ("$" for the list of all
     * nanopubs of the pubkey). Peers that are not reached, answer with an error, report a
     * registry status other than ready or updating, or declare themselves read-only are left
     * out.
     *
     * @param pubkeyHash the pubkey
     * @return the lists by peer, empty if no peer answered
     */
    public static Map<String, Map<String, PeerList>> retrieveListsFromPeers(String pubkeyHash) {
        List<String> peerUrls = new ArrayList<>(RegistryPeerConnector.livePeerUrls());
        Collections.shuffle(peerUrls);
        Map<String, Map<String, PeerList>> listsByPeer = new LinkedHashMap<>();
        for (String peerUrl : peerUrls) {
            String requestUrl = peerUrl + "list/" + pubkeyHash + ".json";
            try (CloseableHttpResponse resp = NanopubUtils.getHttpClient().execute(new HttpGet(requestUrl))) {
                int httpStatus = resp.getStatusLine().getStatusCode();
                Header nrStatus = resp.getFirstHeader("Nanopub-Registry-Status");
                if (httpStatus < 200 || httpStatus >= 300 || nrStatus == null || !isUsableStatus(nrStatus.getValue())
                        || RegistryPeerConnector.isReadOnly(resp)) {
                    logger.debug("Peer {} answered {} with HTTP {} and registry status {}, or is read-only; leaving it out", peerUrl, requestUrl, httpStatus,
                            nrStatus == null ? null : nrStatus.getValue());
                    EntityUtils.consumeQuietly(resp.getEntity());
                    continue;
                }
                Map<String, PeerList> lists;
                try (InputStream is = resp.getEntity().getContent()) {
                    lists = parsePeerLists(is);
                }
                listsByPeer.put(peerUrl, lists);
            } catch (IOException | RuntimeException ex) {
                logger.warn("Failed to fetch the lists of pubkey {} from peer {}: {}", pubkeyHash, peerUrl, ex.getMessage());
            }
        }
        return listsByPeer;
    }

    /**
     * Reads the lists of a pubkey from what a registry answers for {@code /list/<pubkey>.json}.
     *
     * @param is the answer's body
     * @return the lists by type hash ("$" for the list of all nanopubs of the pubkey)
     * @throws RuntimeException if it is not the JSON such an answer is made of
     */
    static Map<String, PeerList> parsePeerLists(InputStream is) {
        Map<String, PeerList> lists = new HashMap<>();
        for (JsonElement list : JsonParser.parseReader(new InputStreamReader(is, StandardCharsets.UTF_8)).getAsJsonArray()) {
            JsonObject l = list.getAsJsonObject();
            if (!l.has("type")) {
                continue;
            }
            String type = l.get("type").getAsString();
            if (!"$".equals(type) && !Utils.isPubkeyHash(type)) {
                // Not the hash of a type, which is written as that of a pubkey is. The types
                // a peer lists become a part of the URLs of requests to the peers.
                logger.warn("Leaving out a list of type '{}' of a peer, which is not the hash of a type", type);
                continue;
            }
            JsonElement checksum = l.get("checksum");
            JsonElement status = l.get("status");
            lists.put(type, new PeerList(listSize(l),
                    (checksum == null || checksum.isJsonNull()) ? null : checksum.getAsString(),
                    status == null || status.isJsonNull() || EntryStatus.loaded.getValue().equals(status.getAsString())));
        }
        return lists;
    }

    /**
     * The number of entries of a list, from its {@code maxPosition} in {@code /list/<pubkey>.json}.
     */
    private static long listSize(JsonObject list) {
        JsonElement maxPosition = list.get("maxPosition");
        if (maxPosition != null && maxPosition.isJsonObject()) {
            // A long in MongoDB's extended JSON, as a strict serializer writes it.
            maxPosition = maxPosition.getAsJsonObject().get("$numberLong");
        }
        return (maxPosition == null || maxPosition.isJsonNull()) ? 0 : maxPosition.getAsLong() + 1;
    }

    /**
     * Thrown by {@link #retrieveNanopub} for a nanopub that this registry does not hold and no
     * peer serves: one that was never published, has not arrived anywhere yet, or whose id is
     * not that of a nanopub. A caller for which that is an ordinary case catches this, and
     * nothing wider, so that a failing database is not taken for a missing nanopub.
     */
    public static class NanopubNotFoundException extends RuntimeException {

        public NanopubNotFoundException(String message) {
            super(message);
        }

    }

    /**
     * Gives a nanopub from this registry's store, or else from the peers, in which case it is
     * stored here too. The peers are asked several times, a moment apart, for a nanopub that
     * is on its way.
     *
     * @param mongoSession the MongoDB client session
     * @param nanopubId    the URI or artifact code of the nanopub
     * @return the nanopub
     * @throws NanopubNotFoundException if neither this registry nor any peer has it
     */
    public static Nanopub retrieveNanopub(ClientSession mongoSession, String nanopubId) {
        return retrieveNanopub(mongoSession, nanopubId, 11);
    }

    /**
     * Like {@link #retrieveNanopub(ClientSession, String)}, but asks the peers only once. For a
     * caller that comes back to the nanopub anyway, and for which one that nobody has is an
     * ordinary case: the trust calculation, resolving what endorsements name.
     *
     * @param mongoSession the MongoDB client session
     * @param nanopubId    the URI or artifact code of the nanopub
     * @return the nanopub
     * @throws NanopubNotFoundException if neither this registry nor any peer has it
     */
    public static Nanopub retrieveNanopubOnce(ClientSession mongoSession, String nanopubId) {
        return retrieveNanopub(mongoSession, nanopubId, 1);
    }

    private static Nanopub retrieveNanopub(ClientSession mongoSession, String nanopubId, int attempts) {
        Nanopub np = retrieveLocalNanopub(mongoSession, nanopubId);
        int tryCount = 0;
        while (np == null) {
            if (tryCount >= attempts) {
                logger.error("Giving up on retrieving nanopub {} after {} attempt(s)", nanopubId, tryCount);
                throw new NanopubNotFoundException("Could not load nanopub: " + nanopubId);
            } else if (tryCount > 0) {
                try {
                    Thread.sleep(100);
                } catch (InterruptedException ex) {
                    logger.warn("Thread interrupted while waiting to retry nanopub retrieval for {}", nanopubId, ex);
                }
            }
            logger.info("Nanopub {} not found locally; fetching from peers (attempt {} of {})", nanopubId, tryCount + 1, attempts);

            // TODO Reach out to other Nanopub Registries here:
            try {
                np = getNanopub(nanopubId);
            } catch (IllegalArgumentException | NullPointerException ex) {
                // Not the id of a nanopub, so no peer can have it, however often they are asked.
                throw new NanopubNotFoundException("Could not load nanopub: " + nanopubId + " (" + ex.getMessage() + ")");
            }
            if (np != null) {
                logger.debug("Retrieved nanopub {} from a peer; persisting it locally", nanopubId);
                RegistryDB.loadNanopub(mongoSession, np);
            } else {
                logger.debug("Attempt {} to retrieve nanopub {} from peers failed", tryCount + 1, nanopubId);
                tryCount = tryCount + 1;
            }
        }
        return np;
    }

    public static Nanopub retrieveLocalNanopub(ClientSession mongoSession, String nanopubId) {
        String ac = TrustyUriUtils.getArtifactCode(nanopubId);
        MongoCursor<Document> cursor = RegistryDB.get(mongoSession, Collection.NANOPUBS.toString(), new Document("_id", ac));
        if (!cursor.hasNext()) {
            return null;
        }
        try {
            // Parse from Jelly, not TriG (it's faster)
            return JellyUtils.readFromDB(((Binary) cursor.next().get("jelly")).getData());
        } catch (RDF4JException | MalformedNanopubException ex) {
            logger.error("Failed to parse locally stored Jelly content for nanopub '{}'; treating it as missing", nanopubId, ex);
            return null;
        }
    }

    // TODO Provide this method in nanopub-java (GetNanopub)
    private static Nanopub getNanopub(String uriOrArtifactCode) {
        // The live registries first, in random order, then the read-only ones and the
        // directories of stores. Those serve single nanopubs too, and are the only ones to
        // have a nanopub that is in a store and nowhere else, such as an introduction that an
        // endorsement names.
        List<String> peerUrls = new ArrayList<>(RegistryPeerConnector.livePeerUrls());
        Collections.shuffle(peerUrls);
        List<String> otherPeerUrls = new ArrayList<>(Utils.getPeerUrls());
        otherPeerUrls.removeAll(peerUrls);
        Collections.shuffle(otherPeerUrls);
        peerUrls.addAll(otherPeerUrls);
        String ac = GetNanopub.getArtifactCode(uriOrArtifactCode).toString();
        if (!ac.startsWith(RdfModule.MODULE_ID)) {
            throw new IllegalArgumentException("Not a trusty URI of type RA");
        }
        if (peerUrls.isEmpty()) {
            logger.warn("No peers configured; cannot fetch nanopub {}", ac);
        }
        while (!peerUrls.isEmpty()) {
            String peerUrl = peerUrls.removeFirst();
            try {
                Nanopub np = get(ac, peerUrl, NanopubUtils.getHttpClient());
                if (np != null) {
                    logger.debug("Successfully fetched nanopub {} from peer {}", ac, peerUrl);
                    return np;
                }
            } catch (IOException | RDF4JException | MalformedNanopubException ex) {
                logger.debug("Failed to fetch nanopub {} from peer {}: {}", ac, peerUrl, ex.getMessage(), ex);
            }
        }
        logger.warn("Could not fetch nanopub {} from any of the {} configured peer(s)", ac, Utils.getPeerUrls().size());
        return null;
    }

    // TODO Provide this method in nanopub-java (GetNanopub)
    private static Nanopub get(String artifactCode, String registryUrl, HttpClient httpClient)
            throws IOException, RDF4JException, MalformedNanopubException {
        HttpGet get = null;
        // TODO Get in Jelly format:
        String getUrl = registryUrl + "np/" + artifactCode;
        RegistryPeerConnector.PeerKind kind = RegistryPeerConnector.knownKind(registryUrl);
        if (kind == RegistryPeerConnector.PeerKind.DIRECTORY || kind == RegistryPeerConnector.PeerKind.READ_ONLY) {
            // Without following redirects: a directory serves a nanopub of one of its stores
            // itself, and has no reason to send this registry elsewhere.
            get = StoreDirectories.get(getUrl);
        } else {
            try {
                get = new HttpGet(getUrl);
            } catch (IllegalArgumentException ex) {
                throw new IOException("invalid URL: " + getUrl);
            }
        }
        get.setHeader("Accept", "application/trig");
        InputStream in = null;
        try {
            HttpResponse resp = httpClient.execute(get);
            if (!wasSuccessful(resp)) {
                EntityUtils.consumeQuietly(resp.getEntity());
                throw new IOException("Request to " + getUrl + " failed: " + resp.getStatusLine());
            }
            in = resp.getEntity().getContent();
            Nanopub nanopub = new NanopubImpl(in, RDFFormat.TRIG);
            if (!TrustyNanopubUtils.isValidTrustyNanopub(nanopub)) {
                throw new MalformedNanopubException("Nanopub retrieved from " + registryUrl + " is not a valid trusty nanopub");
            }
            if (!hasArtifactCode(nanopub, artifactCode)) {
                // A valid trusty nanopub, but not the one asked for: its code only verifies
                // its own content. Taken as not found on this peer.
                logger.warn("Peer {} answered the request for nanopub {} with another nanopub ({}); not using it", registryUrl, artifactCode, nanopub.getUri());
                return null;
            }
            return nanopub;
        } finally {
            if (in != null) {
                in.close();
            }
        }
    }

    /**
     * Whether a nanopub is the one an id names: whether the artifact code of its URI is the
     * one of the id. A nanopub looked up by its id is only then the one that was asked for,
     * however valid it is in itself.
     *
     * @param nanopub   the nanopub
     * @param nanopubId the URI or artifact code it was asked for by
     */
    static boolean hasArtifactCode(Nanopub nanopub, String nanopubId) {
        if (nanopub == null || nanopubId == null) {
            return false;
        }
        String expected = TrustyUriUtils.getArtifactCode(nanopubId);
        return expected != null && expected.equals(TrustyUriUtils.getArtifactCode(nanopub.getUri().stringValue()));
    }

    private static boolean wasSuccessful(HttpResponse resp) {
        int c = resp.getStatusLine().getStatusCode();
        return c >= 200 && c < 300;
    }

}