package com.knowledgepixels.registry;

import com.mongodb.ErrorCategory;
import com.mongodb.MongoWriteException;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoCursor;
import org.apache.http.HttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.methods.HttpHead;
import org.apache.http.util.EntityUtils;
import org.bson.Document;
import org.nanopub.NanopubUtils;
import org.nanopub.jelly.NanopubStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import static com.knowledgepixels.registry.RegistryDB.*;

/**
 * Checks peer Nanopub Registries for new nanopublications and loads them.
 */
public class RegistryPeerConnector {

    private RegistryPeerConnector() {}

    private static final Logger logger = LoggerFactory.getLogger(RegistryPeerConnector.class);

    /**
     * What a peer is, as far as syncing with it goes.
     */
    enum PeerKind {
        /**
         * A registry that takes new nanopubs, to sync with.
         */
        LIVE,
        /**
         * A read-only registry: nothing is loaded from it as a peer (issue #268).
         */
        READ_ONLY,
        /**
         * A directory of stores, followed by {@link StoreDirectories}.
         */
        DIRECTORY
    }

    private record KnownKind(PeerKind kind, long until) {
    }

    /**
     * How long it is remembered that a peer is read-only or a directory, in milliseconds.
     * Until then it is not asked again what it is, which would otherwise happen on every pass
     * of the loading loop, about once a second.
     */
    static final long PEER_KIND_TTL_MS = 10 * 60 * 1000;

    private static final Map<String, KnownKind> peerKinds = new ConcurrentHashMap<>();

    /**
     * What a peer is known to be, or null if it has not been asked lately.
     */
    static PeerKind knownKind(String peerUrl) {
        KnownKind known = peerKinds.get(peerUrl);
        return known == null || known.until() < System.currentTimeMillis() ? null : known.kind();
    }

    static void rememberKind(String peerUrl, PeerKind kind) {
        peerKinds.put(peerUrl, new KnownKind(kind, System.currentTimeMillis() + PEER_KIND_TTL_MS));
    }

    /**
     * Forgets what the peers are known to be. For tests.
     */
    static void forgetKinds() {
        peerKinds.clear();
    }

    /**
     * The peers to load lists from and to sync with: all of {@link Utils#getPeerUrls()} but
     * the ones known to be read-only or a directory, which do not serve this registry any
     * list. One that has not been asked lately is included; the request then tells.
     */
    static List<String> livePeerUrls() {
        List<String> live = new ArrayList<>();
        for (String peerUrl : Utils.getPeerUrls()) {
            PeerKind kind = knownKind(peerUrl);
            if (kind == null || kind == PeerKind.LIVE) {
                live.add(peerUrl);
            }
        }
        return live;
    }

    public static void checkPeers(ClientSession s) {
        List<String> peerUrls = new ArrayList<>(Utils.getPeerUrls());
        Collections.shuffle(peerUrls);

        for (String peerUrl : peerUrls) {
            try {
                checkPeer(s, peerUrl);
            } catch (Exception ex) {
                logger.warn("Failed to check peer {}: {} ({})", peerUrl, ex.getMessage(), ex.getClass().getSimpleName(), ex);
            }
        }
    }

    static void checkPeer(ClientSession s, String peerUrl) throws IOException {
        PeerKind known = knownKind(peerUrl);
        if (known == PeerKind.DIRECTORY) {
            StoreDirectories.check(s, peerUrl);
            return;
        } else if (known == PeerKind.READ_ONLY) {
            return;
        }
        logger.info("Checking peer: {}", peerUrl);

        HttpResponse resp = NanopubUtils.getHttpClient().execute(new HttpHead(peerUrl));
        int httpStatus = resp.getStatusLine().getStatusCode();
        String reason = resp.getStatusLine().getReasonPhrase();
        EntityUtils.consumeQuietly(resp.getEntity());
        if (httpStatus < 200 || httpStatus >= 300) {
            logger.warn("Failed to reach peer {}: HTTP {} {} ; skipping", peerUrl, httpStatus, reason);
            return;
        }

        if (isTestInstance(resp)) {
            logger.info("Skipping peer {} because it is a test instance", peerUrl);
            return;
        }

        if (isDirectory(resp)) {
            // A directory of stores: it serves no stream and no lists itself. What its stores
            // hold is taken from them, each read once (see StoreDirectories). With the
            // following of directories switched off, it is left alone like a read-only peer.
            logger.info("Peer {} is a directory of stores{}", peerUrl, StoreDirectories.isEnabled() ? "" : "; not following it (REGISTRY_STORE_CHECK_INTERVAL is 0)");
            rememberKind(peerUrl, PeerKind.DIRECTORY);
            StoreDirectories.check(s, peerUrl);
            return;
        }

        if (isReadOnly(resp)) {
            // A read-only registry serves a fixed set of nanopubs built from what the network
            // held at some point, and follows nobody: it has nothing a live registry lacks, and
            // syncing with it only costs the download of all it has (issue #268).
            logger.info("Skipping peer {} because it is read-only", peerUrl);
            rememberKind(peerUrl, PeerKind.READ_ONLY);
            return;
        }

        String status = getHeader(resp, "Nanopub-Registry-Status");
        if (!"ready".equals(status) && !"updating".equals(status)) {
            logger.warn("Skipping peer {}: registry status is '{}' (expected 'ready' or 'updating')", peerUrl, status);
            return;
        }

        String setupHeader = getHeader(resp, "Nanopub-Registry-Setup-Id");
        String loadCounterHeader = getHeader(resp, "Nanopub-Registry-Load-Counter");
        Long peerSetupId = getHeaderLong(resp, "Nanopub-Registry-Setup-Id");
        Long peerLoadCounter = getHeaderLong(resp, "Nanopub-Registry-Load-Counter");
        if (peerSetupId == null || peerLoadCounter == null) {
            logger.warn("Skipping peer {}: missing or invalid headers. Nanopub-Registry-Setup-Id='{}', Nanopub-Registry-Load-Counter='{}'", peerUrl, setupHeader, loadCounterHeader);
            return;
        }

        syncWithPeer(s, peerUrl, peerSetupId, peerLoadCounter);
    }

    static void syncWithPeer(ClientSession s, String peerUrl, long peerSetupId, long peerLoadCounter) {
        Document peerState = getPeerState(s, peerUrl);
        Long lastSetupId = peerState != null ? peerState.getLong("setupId") : null;
        Long lastLoadCounter = peerState != null ? peerState.getLong("loadCounter") : null;

        if (lastSetupId != null && !lastSetupId.equals(peerSetupId)) {
            logger.info("Peer {} was reset: setupId changed from {} -> {}; resetting tracking state", peerUrl, lastSetupId, peerSetupId);
            deletePeerState(s, peerUrl);
            lastLoadCounter = null;
        }

        long effectiveCounter = lastLoadCounter != null ? lastLoadCounter : 0;

        if (lastLoadCounter != null && lastLoadCounter.equals(peerLoadCounter)) {
            logger.info("Peer {} has no new nanopubs (loadCounter unchanged: {})", peerUrl, peerLoadCounter);
        } else if (lastLoadCounter != null) {
            // Fetch all nanopubs added since our last known position.
            logger.info("Peer {} has new nanopubs (loadCounter {} -> {}), fetching recent", peerUrl, lastLoadCounter, peerLoadCounter);
            long lastReceived = loadRecentNanopubs(s, peerUrl, lastLoadCounter);
            if (lastReceived > 0) {
                effectiveCounter = lastReceived;
                logger.info("Updated effective counter for {} to {}", peerUrl, effectiveCounter);
            } else {
                logger.info("No nanopubs were successfully received from {} when fetching recent entries", peerUrl);
            }
            // Only discover new pubkeys when the peer has new data
            discoverPubkeys(s, peerUrl);
        } else if (startsNewPeersAtTheirCurrentCounter()) {
            // What the peer holds already is not downloaded: see startsNewPeersAtTheirCurrentCounter.
            logger.info("Peer {} is new to this registry; starting pubkey discovery, and following it from its load counter {} on", peerUrl, peerLoadCounter);
            discoverPubkeys(s, peerUrl);
            effectiveCounter = peerLoadCounter;
        } else {
            logger.info("Peer {} is new to this registry; starting pubkey discovery and initial sync", peerUrl);
            discoverPubkeys(s, peerUrl);
        }
        updatePeerState(s, peerUrl, peerSetupId, effectiveCounter);
        logger.debug("Peer {} state updated: setupId={}, loadCounter={}", peerUrl, peerSetupId, effectiveCounter);
    }

    /**
     * Whether a peer that is new to this registry, or has a new setupId, is followed from its
     * current load counter on, instead of from 0, which downloads every nanopub it holds
     * (issue #267).
     *
     * <p>
     * Under quota enforcement that download brings little. What the registry holds already is
     * skipped, and of the rest only the nanopubs of approved accounts within their quotas are
     * taken, and recent ones of other pubkeys. The first are on the peer's lists, which
     * {@link Task#LOAD_FULL} loads from every peer for an account it loads, and compares with
     * every peer's from time to time for the accounts that are loaded
     * ({@link Task#compareNextLoadedAccount}, issue #271). So the download is left out when both
     * are on. Recent nanopubs of pubkeys that are not approved are then not taken from what a
     * new peer holds already; they get onto the lists the same way once their pubkey is approved.
     *
     * <p>
     * Without enforcement the stream is how a registry gets the nanopubs of pubkeys it has not
     * approved, so it is read from the start.
     */
    static boolean startsNewPeersAtTheirCurrentCounter() {
        return AgentFilter.isQuotaEnforced()
                && !"false".equals(Utils.getEnv("REGISTRY_PERFORM_FULL_LOAD", null))
                && Task.listComparisonIntervalMs() > 0;
    }

    /**
     * Fetches nanopubs from a peer after the given counter.
     *
     * @return the counter of the last successfully received nanopub, or -1 if none were received
     */
    private static long loadRecentNanopubs(ClientSession s, String peerUrl, long afterCounter) {
        String requestUrl = peerUrl + "nanopubs.jelly?afterCounter=" + afterCounter;
        logger.info("Fetching recent nanopubs from {} (afterCounter={})", peerUrl, afterCounter);
        AtomicLong lastReceivedCounter = new AtomicLong(-1);
        try {
            HttpResponse resp = NanopubUtils.getHttpClient().execute(new HttpGet(requestUrl));
            int httpStatus = resp.getStatusLine().getStatusCode();
            String reason = resp.getStatusLine().getReasonPhrase();
            if (httpStatus < 200 || httpStatus >= 300) {
                EntityUtils.consumeQuietly(resp.getEntity());
                logger.warn("Fetching recent nanopubs from {} failed: HTTP {} {} ; skipping", requestUrl, httpStatus, reason);
                return -1;
            }
            try (InputStream is = resp.getEntity().getContent()) {
                NanopubLoader.loadStreamInParallel(
                        NanopubStream.fromByteStream(is).getAsNanopubs().peek(m -> {
                            // Track counter in the main thread as items are consumed from the stream
                            if (m.isSuccess() && m.getCounter() > 0) {
                                lastReceivedCounter.set(m.getCounter());
                            }
                        }),
                        np -> {
                            try (ClientSession workerSession = RegistryDB.getClient().startSession()) {
                                if (!CoverageFilter.isCovered(workerSession, np)) {
                                    return;
                                }
                                String pubkey = RegistryDB.getPubkey(np);
                                if (pubkey != null) {
                                    // Under quota enforcement, only what this registry would
                                    // take in a POST (issue #221).
                                    NanopubLoader.loadFromPeer(workerSession, np, pubkey);
                                }
                            }
                        });
            }
        } catch (IOException ex) {
            logger.warn("Failed to fetch recent nanopubs from {} (request: {}): {} ({})", peerUrl, requestUrl, ex.getMessage(), ex.getClass().getSimpleName(), ex);
        }
        logger.info("Last received counter from {}: {}", peerUrl, lastReceivedCounter.get());
        return lastReceivedCounter.get();
    }

    /**
     * A peer that lists more pubkeys than this has none of them taken.
     */
    static final int MAX_PUBKEYS_PER_PEER = 100_000;

    static void discoverPubkeys(ClientSession s, String peerUrl) {
        logger.info("Discovering pubkeys from peer: {}", peerUrl);
        try {
            List<String> peerPubkeys = Utils.retrieveListFromJsonUrl(peerUrl + "pubkeys.json");
            if (peerPubkeys == null) {
                logger.warn("Peer {} gives no list of pubkeys", peerUrl);
                return;
            }
            if (peerPubkeys.size() > MAX_PUBKEYS_PER_PEER) {
                logger.warn("Peer {} lists {} pubkeys, more than the {} that are taken from a peer; taking none", peerUrl, peerPubkeys.size(), MAX_PUBKEYS_PER_PEER);
                return;
            }
            int discovered = 0;
            int refused = 0;
            logger.debug("Retrieved {} pubkeys from {} for discovery", peerPubkeys.size(), peerUrl);
            for (String pubkeyHash : peerPubkeys) {
                if (!Utils.isPubkeyHash(pubkeyHash)) {
                    // What the peer gives is stored, shown and asked the peers for. Only what
                    // can be the hash of a pubkey is taken.
                    refused++;
                    continue;
                }
                Document filter = new Document("pubkey", pubkeyHash).append("type", NanopubLoader.INTRO_TYPE_HASH);
                if (!has(s, "lists", filter)) {
                    try {
                        insert(s, "lists", new Document("pubkey", pubkeyHash)
                                .append("type", NanopubLoader.INTRO_TYPE_HASH)
                                .append("status", EntryStatus.encountered.getValue()));
                    } catch (MongoWriteException e) {
                        if (e.getError().getCategory() != ErrorCategory.DUPLICATE_KEY) {
                            throw e;
                        } else {
                            logger.debug("Pubkey {} was inserted concurrently by another worker", pubkeyHash);
                        }
                    }
                    discovered++;
                } else if (!has(s, "lists", new Document(filter).append("status", EntryStatus.loaded.getValue()))) {
                    // Set status to encountered if not already loaded (fixes null-status entries from older code)
                    collection("lists").updateMany(s, filter,
                            new Document("$set", new Document("status", EntryStatus.encountered.getValue())));
                    discovered++;
                }
            }
            if (refused > 0) {
                logger.warn("Peer {} lists {} entries that are not hashes of pubkeys; not taken", peerUrl, refused);
            }
            logger.info("Discovered {} new pubkeys from peer {}", discovered, peerUrl);
        } catch (Exception ex) {
            logger.warn("Failed to discover pubkeys from {}: {} ({})", peerUrl, ex.getMessage(), ex.getClass().getSimpleName(), ex);
        }
    }

    static Document getPeerState(ClientSession s, String peerUrl) {
        try (MongoCursor<Document> cursor = collection(Collection.PEER_STATE.toString())
                .find(s, new Document("_id", peerUrl)).cursor()) {
            return cursor.hasNext() ? cursor.next() : null;
        }
    }

    static void updatePeerState(ClientSession s, String peerUrl, long setupId, long loadCounter) {
        collection(Collection.PEER_STATE.toString()).updateOne(s,
                new Document("_id", peerUrl),
                new Document("$set", new Document("_id", peerUrl)
                        .append("setupId", setupId)
                        .append("loadCounter", loadCounter)
                        .append("lastChecked", System.currentTimeMillis())),
                new com.mongodb.client.model.UpdateOptions().upsert(true));
    }

    static void deletePeerState(ClientSession s, String peerUrl) {
        collection(Collection.PEER_STATE.toString()).deleteOne(s, new Document("_id", peerUrl));
    }

    static boolean isTestInstance(HttpResponse resp) {
        return "true".equals(getHeader(resp, "Nanopub-Registry-Test-Instance"));
    }

    /**
     * Whether a peer declares itself a directory of stores: a read-only registry that serves
     * its info and single nanopubs, and lists the stores it hosts (see {@link StoreDirectories}).
     */
    static boolean isDirectory(HttpResponse resp) {
        return "true".equals(getHeader(resp, "Nanopub-Registry-Directory"));
    }

    /**
     * Whether a registry declares itself read-only: one that serves a fixed set of nanopubs,
     * accepts none and follows no peer. Its status is "ready" all the same, so that clients read
     * from it.
     */
    static boolean isReadOnly(HttpResponse resp) {
        return "true".equals(getHeader(resp, "Nanopub-Registry-Read-Only"));
    }

    static String getHeader(HttpResponse resp, String name) {
        return resp.getFirstHeader(name) != null ? resp.getFirstHeader(name).getValue() : null;
    }

    static Long getHeaderLong(HttpResponse resp, String name) {
        String value = getHeader(resp, name);
        if (value == null || "null".equals(value)) {
            return null;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException ex) {
            logger.debug("Failed to parse header {} value '{}' as long", name, value);
            return null;
        }
    }

}
