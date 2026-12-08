package com.knowledgepixels.registry;

import com.knowledgepixels.registry.utils.FakeEnv;
import com.knowledgepixels.registry.utils.TestUtils;
import com.mongodb.client.ClientSession;
import net.trustyuri.TrustyUriUtils;
import org.apache.http.HttpEntity;
import org.apache.http.HttpVersion;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpUriRequest;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.message.BasicHeader;
import org.apache.http.message.BasicStatusLine;
import org.bson.Document;
import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.nanopub.Nanopub;
import org.nanopub.NanopubCreator;
import org.nanopub.NanopubImpl;
import org.nanopub.NanopubUtils;
import org.nanopub.extra.security.SignNanopub;
import org.nanopub.extra.security.SignatureAlgorithm;
import org.nanopub.extra.security.TransformContext;
import org.nanopub.jelly.MaybeNanopub;
import org.nanopub.testsuite.NanopubTestSuite;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static com.knowledgepixels.registry.NanopubLoader.ENDORSE_TYPE_HASH;
import static com.knowledgepixels.registry.NanopubLoader.INTRO_TYPE_HASH;
import static com.knowledgepixels.registry.RegistryDB.collection;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.when;

/**
 * Taking from a store what this registry lacks: what is taken, what is recorded as done, and
 * what a store is asked for.
 */
@Testcontainers
class StoreSyncTest {

    private static final String STORE = "https://stores.example.org/r/a/";
    private static final String OTHER_STORE = "https://stores.example.org/r/b/";
    private static final String CHECKSUM = "c1";
    private static final IRI AGENT = SimpleValueFactory.getInstance().createIRI("https://example.org/agent");

    @Container
    private final MongoDBContainer mongoDBContainer = new MongoDBContainer("mongo:7.0.0");

    private FakeEnv fakeEnv;
    private ClientSession session;

    /**
     * Two nanopubs of one pubkey, and the checksums of a list of the first, and of both.
     */
    private Nanopub np0, np1;
    private String pubkey, afterFirst, afterBoth;

    private static KeyPair agentKey, otherKey;

    @BeforeEach
    void setUp() throws Exception {
        fakeEnv = TestUtils.setupFakeEnv();
        TestUtils.setupDBEnv(mongoDBContainer, "nanopubRegistry");
        TestUtils.clearStaticFields(RegistryDB.class, "mongoClient", "mongoDB");
        RegistryDB.init();
        CoverageFilter.init();
        AgentFilter.init();
        StoreSync.forgetAll();
        StoreDirectories.forgetAll();
        session = RegistryDB.getClient().startSession();

        np0 = new NanopubImpl(NanopubTestSuite.getLatest().getByArtifactCode("RArZHDDWzq3MYkBQ5FyWrhJJnfVYuE6Y9BmipJQVLLjNY").getFirst().toFile());
        np1 = new NanopubImpl(NanopubTestSuite.getLatest().getByArtifactCode("RAjPRftIBK8ZbR2LausQpdsMbI39_eRe07AZwfHTsm2dY").getFirst().toFile());
        pubkey = Utils.getHash(RegistryDB.getPubkey(np0));
        afterFirst = NanopubUtils.updateXorChecksum(np0.getUri(), NanopubUtils.INIT_CHECKSUM);
        afterBoth = NanopubUtils.updateXorChecksum(np1.getUri(), afterFirst);
    }

    @AfterEach
    void tearDown() throws Exception {
        session.close();
        RegistryDB.getDB().drop();
        RegistryDB.getClient().close();
        TestUtils.clearStaticFields(AgentFilter.class, Map.of("enforceQuota", false));
        var pending = TrustUpdateTrigger.class.getDeclaredField("pending");
        pending.setAccessible(true);
        ((java.util.concurrent.atomic.AtomicBoolean) pending.get(null)).set(false);
        StoreSync.forgetAll();
        TestUtils.cleanupDataDir();
        fakeEnv.reset();
    }

    // ------------------------------------------------------------------ helpers

    private static String ac(Nanopub np) {
        return TrustyUriUtils.getArtifactCode(np.getUri().stringValue());
    }

    private static KeyPair newRsaKey() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return generator.generateKeyPair();
    }

    private static KeyPair agentKey() throws Exception {
        if (agentKey == null) {
            agentKey = newRsaKey();
        }
        return agentKey;
    }

    private static KeyPair otherKey() throws Exception {
        if (otherKey == null) {
            otherKey = newRsaKey();
        }
        return otherKey;
    }

    /**
     * An endorsement by {@link #AGENT} of some introduction, signed with the given key.
     */
    private static Nanopub endorsement(KeyPair key) throws Exception {
        SimpleValueFactory vf = SimpleValueFactory.getInstance();
        NanopubCreator creator = new NanopubCreator("http://example.org/endorsement" + System.nanoTime() + "/");
        creator.addAssertionStatement(AGENT, Utils.APPROVES_OF, vf.createIRI("https://w3id.org/np/RA" + "x".repeat(43)));
        creator.addProvenanceStatement(vf.createIRI("http://www.w3.org/ns/prov#wasAttributedTo"), AGENT);
        creator.addPubinfoStatement(vf.createIRI("http://purl.org/dc/terms/creator"), AGENT);
        creator.addTimestamp(new Date());
        return SignNanopub.signAndTransform(creator.finalizeNanopub(),
                new TransformContext(SignatureAlgorithm.RSA, key, AGENT, false, false, false));
    }

    /**
     * A nanopub that is neither an introduction nor an endorsement, signed with the given key.
     */
    private static Nanopub plain(KeyPair key) throws Exception {
        SimpleValueFactory vf = SimpleValueFactory.getInstance();
        NanopubCreator creator = new NanopubCreator("http://example.org/plain" + System.nanoTime() + "/");
        creator.addAssertionStatement(vf.createIRI("http://example.org/a"), vf.createIRI("http://example.org/b"), vf.createIRI("http://example.org/c"));
        creator.addAssertionStatement(vf.createIRI("http://example.org/a"), vf.createIRI("http://example.org/d"), vf.createIRI("http://example.org/e"));
        creator.addProvenanceStatement(vf.createIRI("http://www.w3.org/ns/prov#wasAttributedTo"), AGENT);
        creator.addPubinfoStatement(vf.createIRI("http://purl.org/dc/terms/creator"), AGENT);
        creator.addTimestamp(new Date());
        return SignNanopub.signAndTransform(creator.finalizeNanopub(),
                new TransformContext(SignatureAlgorithm.RSA, key, AGENT, false, false, false));
    }

    private void seed(String collectionName, Document doc) {
        RegistryDB.insert(session, collectionName, doc);
    }

    /**
     * Puts a store on record that holds nanopubs of the given pubkey.
     */
    private void seedRow(String store, String pubkeyHash) {
        if (collection(StoreDirectories.STORES).find(session, new Document("_id", store)).first() == null) {
            seed(StoreDirectories.STORES, new Document("_id", store).append("directory", "https://stores.example.org/").append("checksum", CHECKSUM));
        }
        seed(StoreDirectories.STORE_PUBKEYS, new Document("store", store).append("checksum", CHECKSUM).append("pubkey", pubkeyHash));
    }

    private Document row(String store, String pubkeyHash) {
        return collection(StoreDirectories.STORE_PUBKEYS).find(session, new Document("store", store).append("pubkey", pubkeyHash)).first();
    }

    /**
     * Makes the pubkey of the two nanopubs a loaded account with the given quota, holding the
     * given ones of them, with a store on record that holds nanopubs of it.
     */
    private void seedLoadedAccount(int quota, Nanopub... held) {
        fakeEnv.addVariable("REGISTRY_COVERAGE_AGENTS", "viaSetting " + pubkey + ":" + quota).build();
        AgentFilter.init();
        TestUtils.clearStaticFields(AgentFilter.class, Map.of("enforceQuota", true));
        for (Nanopub np : held) {
            assertTrue(RegistryDB.loadNanopub(session, np, pubkey, "$"));
        }
        seed(Collection.ACCOUNTS.toString(), new Document("agent", "A").append("pubkey", pubkey)
                .append("status", EntryStatus.loaded.getValue()).append("quota", quota));
        seedRow(STORE, pubkey);
    }

    private String accountStatus() {
        return collection(Collection.ACCOUNTS.toString()).find(session, new Document("pubkey", pubkey)).first().getString("status");
    }

    private static List<StoreSync.Entry> entries(Nanopub... nps) {
        List<StoreSync.Entry> entries = new ArrayList<>();
        String checksum = NanopubUtils.INIT_CHECKSUM;
        for (Nanopub np : nps) {
            checksum = NanopubUtils.updateXorChecksum(np.getUri(), checksum);
            entries.add(new StoreSync.Entry(ac(np), checksum));
        }
        return entries;
    }

    private static String checksumOf(Nanopub... nps) {
        return entries(nps).getLast().checksum();
    }

    /**
     * Has the store serve a list of the given nanopubs, and the part of it after any of them.
     */
    private void storeServes(MockedStatic<StoreSync> sync, String store, String pubkeyHash, String typeHash, Nanopub... nps) {
        List<StoreSync.Entry> entries = entries(nps);
        sync.when(() -> StoreSync.retrieveListsFromStore(store, CHECKSUM, pubkeyHash))
                .thenReturn(Map.of(typeHash, new NanopubLoader.PeerList(nps.length, entries.getLast().checksum())));
        sync.when(() -> StoreSync.retrieveEntriesFromStore(store, CHECKSUM, pubkeyHash, typeHash, nps.length)).thenReturn(entries);
        for (int i = 0; i < nps.length; i++) {
            String after = i == 0 ? null : entries.get(i - 1).checksum();
            List<Nanopub> rest = List.of(nps).subList(i, nps.length);
            sync.when(() -> StoreSync.retrieveNanopubsFromStore(store, CHECKSUM, pubkeyHash, typeHash, after))
                    .thenAnswer(invocation -> rest.stream().map(MaybeNanopub::new));
        }
    }

    /**
     * Has the store serve several lists of a pubkey, by type hash, each from its start.
     */
    private void storeServesLists(MockedStatic<StoreSync> sync, String store, String pubkeyHash, Map<String, List<Nanopub>> lists) {
        Map<String, NanopubLoader.PeerList> peerLists = new java.util.HashMap<>();
        lists.forEach((typeHash, nps) -> {
            List<StoreSync.Entry> entries = entries(nps.toArray(new Nanopub[0]));
            peerLists.put(typeHash, new NanopubLoader.PeerList(nps.size(), entries.getLast().checksum()));
            sync.when(() -> StoreSync.retrieveEntriesFromStore(store, CHECKSUM, pubkeyHash, typeHash, nps.size())).thenReturn(entries);
            sync.when(() -> StoreSync.retrieveNanopubsFromStore(store, CHECKSUM, pubkeyHash, typeHash, null))
                    .thenAnswer(invocation -> nps.stream().map(MaybeNanopub::new));
        });
        sync.when(() -> StoreSync.retrieveListsFromStore(store, CHECKSUM, pubkeyHash)).thenReturn(peerLists);
    }

    private static MockedStatic<StoreSync> store() {
        return mockStatic(StoreSync.class, CALLS_REAL_METHODS);
    }

    private static void verifyNoNanopubsAsked(MockedStatic<StoreSync> sync) {
        sync.verify(() -> StoreSync.retrieveNanopubsFromStore(anyString(), anyString(), anyString(), anyString(), any()), never());
    }

    // ------------------------------------------------------------------ full lists

    /**
     * What a loaded account lacks and a store holds is taken, going on from the first nanopub
     * that is missing, and recorded as done, after which the store is not asked again.
     */
    @Test
    void takesWhatALoadedAccountLacks() throws Exception {
        seedLoadedAccount(10, np0);
        try (MockedStatic<StoreSync> sync = store()) {
            storeServes(sync, STORE, pubkey, "$", np0, np1);

            StoreSync.next(session);

            assertEquals(afterBoth, RegistryDB.getListChecksum(session, pubkey, "$"));
            sync.verify(() -> StoreSync.retrieveNanopubsFromStore(STORE, CHECKSUM, pubkey, "$", afterFirst), times(1));
            assertEquals(StoreSync.coverageFingerprint(), row(STORE, pubkey).getString("fullDone"));

            StoreSync.next(session);
            StoreSync.forgetAll();
            StoreSync.next(session);
            sync.verify(() -> StoreSync.retrieveListsFromStore(anyString(), anyString(), anyString()), times(1));
        }
        assertEquals(EntryStatus.loaded.getValue(), accountStatus());
    }

    @Test
    void aStoreThatHoldsTheSameNanopubsCostsOneRequest() throws Exception {
        seedLoadedAccount(10, np1, np0);
        try (MockedStatic<StoreSync> sync = store()) {
            storeServes(sync, STORE, pubkey, "$", np0, np1);

            StoreSync.next(session);

            assertNotNull(row(STORE, pubkey).getString("fullDone"), "equal checksums: the same nanopubs, in whatever order");
            sync.verify(() -> StoreSync.retrieveEntriesFromStore(anyString(), anyString(), anyString(), anyString(), anyLong()), never());
            verifyNoNanopubsAsked(sync);
        }
    }

    /**
     * The usual case for a store built from what the network held at some point: this registry
     * has all of it and more. That shows in the store's entries, and no nanopub is downloaded.
     */
    @Test
    void aStoreThatHoldsLessDownloadsNoNanopub() throws Exception {
        seedLoadedAccount(10, np0, np1);
        try (MockedStatic<StoreSync> sync = store()) {
            storeServes(sync, STORE, pubkey, "$", np1);

            StoreSync.next(session);

            assertNotNull(row(STORE, pubkey).getString("fullDone"));
            sync.verify(() -> StoreSync.retrieveEntriesFromStore(STORE, CHECKSUM, pubkey, "$", 1), times(1));
            verifyNoNanopubsAsked(sync);
        }
    }

    /**
     * What the quota keeps out is not recorded as done, but as waiting for a larger quota, and
     * taken once it has grown. The account stays loaded throughout: its status is part of the
     * published trust state, and a registry that got the same nanopubs from a live peer does
     * not mark it capped either.
     */
    @Test
    void whatTheQuotaKeepsOutIsTakenOnceItHasGrown() throws Exception {
        seedLoadedAccount(1, np0);
        try (MockedStatic<StoreSync> sync = store()) {
            storeServes(sync, STORE, pubkey, "$", np0, np1);

            StoreSync.next(session);
            assertEquals(1, row(STORE, pubkey).getInteger("blockedAtQuota"));
            assertNull(row(STORE, pubkey).get("fullDone"));
            assertEquals(afterFirst, RegistryDB.getListChecksum(session, pubkey, "$"));
            assertEquals(EntryStatus.loaded.getValue(), accountStatus());
            verifyNoNanopubsAsked(sync);

            StoreSync.forgetAll();
            StoreSync.next(session);
            sync.verify(() -> StoreSync.retrieveListsFromStore(anyString(), anyString(), anyString()), times(1));

            fakeEnv.addVariable("REGISTRY_COVERAGE_AGENTS", "viaSetting " + pubkey + ":10").build();
            AgentFilter.init();
            TestUtils.clearStaticFields(AgentFilter.class, Map.of("enforceQuota", true));
            collection(Collection.ACCOUNTS.toString()).updateOne(session, new Document("pubkey", pubkey), new Document("$set", new Document("quota", 10)));
            StoreSync.forgetAll();
            StoreSync.next(session);

            assertEquals(afterBoth, RegistryDB.getListChecksum(session, pubkey, "$"));
            assertNotNull(row(STORE, pubkey).getString("fullDone"));
            assertNull(row(STORE, pubkey).get("blockedAtQuota"));
        }
    }

    /**
     * A list that does not fit into the room the quota has left is left out as a whole: the
     * quota is not filled up with a part of it (issue #287). Three nanopubs of a pubkey whose
     * quota takes two, in a store that has a list of one of them and a list of the two others.
     * The first list is taken. The second, and the list of all three, are not, and not even
     * their entries are asked for, as their sizes tell. Once the quota has room for all the
     * store holds, the rest is taken from the list of all.
     */
    @Test
    void aListThatDoesNotFitIsLeftOutAsAWhole() throws Exception {
        Nanopub np2 = new NanopubImpl(NanopubTestSuite.getLatest().getByArtifactCode("RAl53C75tDbAoDF0RZzKu1DUVtJbWnV2w9UdHXw-oBmOw").getFirst().toFile());
        assertEquals(pubkey, Utils.getHash(RegistryDB.getPubkey(np2)));
        seedLoadedAccount(2);
        try (MockedStatic<StoreSync> sync = store()) {
            storeServesLists(sync, STORE, pubkey, Map.of("typeA", List.of(np0), "typeB", List.of(np1, np2), "$", List.of(np0, np1, np2)));

            StoreSync.next(session);

            assertEquals(afterFirst, RegistryDB.getListChecksum(session, pubkey, "$"), "the short list is in, and nothing of the long one");
            assertEquals(1, AgentFilter.getRoom(session, pubkey), "the room that is left stays free");
            assertEquals(2, row(STORE, pubkey).getInteger("blockedAtQuota"));
            assertNull(row(STORE, pubkey).get("fullDone"));
            assertEquals(EntryStatus.loaded.getValue(), accountStatus());
            sync.verify(() -> StoreSync.retrieveNanopubsFromStore(anyString(), anyString(), anyString(), eq("typeB"), any()), never());
            sync.verify(() -> StoreSync.retrieveNanopubsFromStore(anyString(), anyString(), anyString(), eq("$"), any()), never());
            sync.verify(() -> StoreSync.retrieveEntriesFromStore(anyString(), anyString(), anyString(), eq("typeB"), anyLong()), never());
            sync.verify(() -> StoreSync.retrieveEntriesFromStore(anyString(), anyString(), anyString(), eq("$"), anyLong()), never());

            fakeEnv.addVariable("REGISTRY_COVERAGE_AGENTS", "viaSetting " + pubkey + ":4").build();
            AgentFilter.init();
            TestUtils.clearStaticFields(AgentFilter.class, Map.of("enforceQuota", true));
            collection(Collection.ACCOUNTS.toString()).updateOne(session, new Document("pubkey", pubkey), new Document("$set", new Document("quota", 4)));
            sync.when(() -> StoreSync.retrieveNanopubsFromStore(STORE, CHECKSUM, pubkey, "$", afterFirst))
                    .thenAnswer(invocation -> java.util.stream.Stream.of(new MaybeNanopub(np1), new MaybeNanopub(np2)));
            StoreSync.forgetAll();
            StoreSync.next(session);

            assertEquals(checksumOf(np0, np1, np2), RegistryDB.getListChecksum(session, pubkey, "$"));
            assertNotNull(row(STORE, pubkey).getString("fullDone"));
            assertNull(row(STORE, pubkey).get("blockedAtQuota"));
        }
    }

    /**
     * The sizes do not tell if this registry's list has a nanopub that the store's has not:
     * the store's list is then no longer than what fits, and still holds more new nanopubs
     * than there is room for. Its entries tell, and the list is left out as a whole.
     */
    @Test
    void aListThatLacksMoreThanItsSizeTellsIsLeftOutToo() throws Exception {
        Nanopub np2 = new NanopubImpl(NanopubTestSuite.getLatest().getByArtifactCode("RAl53C75tDbAoDF0RZzKu1DUVtJbWnV2w9UdHXw-oBmOw").getFirst().toFile());
        seedLoadedAccount(2, np0);
        try (MockedStatic<StoreSync> sync = store()) {
            storeServesLists(sync, STORE, pubkey, Map.of("$", List.of(np1, np2)));

            StoreSync.next(session);

            assertEquals(afterFirst, RegistryDB.getListChecksum(session, pubkey, "$"));
            assertEquals(2, row(STORE, pubkey).getInteger("blockedAtQuota"));
            sync.verify(() -> StoreSync.retrieveEntriesFromStore(STORE, CHECKSUM, pubkey, "$", 2), times(1));
            verifyNoNanopubsAsked(sync);
        }
    }

    /**
     * Something on a store's list that this registry does not take, here a nanopub signed with
     * another key, does not keep the row due for ever: a pass that adds nothing ends it.
     */
    @Test
    void whatCannotBeTakenDoesNotKeepARowDue() throws Exception {
        seedLoadedAccount(10, np0);
        Nanopub foreign = plain(otherKey());
        try (MockedStatic<StoreSync> sync = store()) {
            storeServes(sync, STORE, pubkey, "$", np0, foreign);

            StoreSync.next(session);

            assertEquals(afterFirst, RegistryDB.getListChecksum(session, pubkey, "$"));
            assertNotNull(row(STORE, pubkey).getString("fullDone"));
        }
    }

    @Test
    void anAccountThatIsNotLoadedIsNotAskedFor() throws Exception {
        seedLoadedAccount(10, np0);
        collection(Collection.ACCOUNTS.toString()).updateOne(session, new Document("pubkey", pubkey),
                new Document("$set", new Document("status", EntryStatus.capped.getValue())));
        seedRow(STORE, "f".repeat(64));
        try (MockedStatic<StoreSync> sync = store()) {
            StoreSync.next(session);
            sync.verify(() -> StoreSync.retrieveListsFromStore(anyString(), anyString(), anyString()), never());
        }
    }

    @Test
    void aChangeOfTheCoveredTypesMakesARowDueAgain() throws Exception {
        seedLoadedAccount(10, np0, np1);
        collection(StoreDirectories.STORE_PUBKEYS).updateOne(session, new Document("store", STORE),
                new Document("$set", new Document("fullDone", "types: http://example.org/SomeType")));
        try (MockedStatic<StoreSync> sync = store()) {
            storeServes(sync, STORE, pubkey, "$", np0, np1);

            StoreSync.next(session);

            sync.verify(() -> StoreSync.retrieveListsFromStore(STORE, CHECKSUM, pubkey), times(1));
            assertEquals(StoreSync.coverageFingerprint(), row(STORE, pubkey).getString("fullDone"));
        }
    }

    // ------------------------------------------------------------------ what goes wrong

    /**
     * A store that does not skip ahead as asked serves what this registry has already. It is
     * not taken for a store that has nothing more: nothing is recorded, and it is left alone
     * for a while.
     */
    @Test
    void aStoreThatDoesNotGoOnWhereAskedIsNotRecordedAsDone() throws Exception {
        seedLoadedAccount(10, np0);
        try (MockedStatic<StoreSync> sync = store()) {
            storeServes(sync, STORE, pubkey, "$", np0, np1);
            sync.when(() -> StoreSync.retrieveNanopubsFromStore(STORE, CHECKSUM, pubkey, "$", afterFirst))
                    .thenAnswer(invocation -> Stream.of(new MaybeNanopub(np0), new MaybeNanopub(np1)));

            StoreSync.next(session);
            assertNull(row(STORE, pubkey).get("fullDone"));
            assertEquals(afterFirst, RegistryDB.getListChecksum(session, pubkey, "$"));

            StoreSync.next(session);
            sync.verify(() -> StoreSync.retrieveListsFromStore(anyString(), anyString(), anyString()), times(1));
        }
    }

    @Test
    void aListThatEndsEarlyIsNotRecordedAsDone() throws Exception {
        seedLoadedAccount(10);
        try (MockedStatic<StoreSync> sync = store()) {
            storeServes(sync, STORE, pubkey, "$", np0, np1);
            sync.when(() -> StoreSync.retrieveNanopubsFromStore(STORE, CHECKSUM, pubkey, "$", null))
                    .thenAnswer(invocation -> Stream.of(new MaybeNanopub(np0)));

            StoreSync.next(session);

            assertNull(row(STORE, pubkey).get("fullDone"));
            assertEquals(afterFirst, RegistryDB.getListChecksum(session, pubkey, "$"), "what did come is kept");
        }
    }

    /**
     * A store that fails is left alone for a while, and the others are gone on with.
     */
    @Test
    void aStoreThatFailsDoesNotKeepTheOthersWaiting() throws Exception {
        seedLoadedAccount(10, np0);
        seedRow(OTHER_STORE, pubkey);
        try (MockedStatic<StoreSync> sync = store()) {
            storeServes(sync, OTHER_STORE, pubkey, "$", np0, np1);
            sync.when(() -> StoreSync.retrieveListsFromStore(STORE, CHECKSUM, pubkey)).thenThrow(new IOException("HTTP 503"));

            StoreSync.next(session);
            StoreSync.next(session);
            StoreSync.next(session);

            sync.verify(() -> StoreSync.retrieveListsFromStore(STORE, CHECKSUM, pubkey), Mockito.atMost(1));
            assertNotNull(row(OTHER_STORE, pubkey).getString("fullDone"));
            assertNull(row(STORE, pubkey).get("fullDone"));
            assertEquals(afterBoth, RegistryDB.getListChecksum(session, pubkey, "$"));
        }
    }

    @Test
    void aStoreThatIsNotListedAnyMoreIsNotAsked() throws Exception {
        seedLoadedAccount(10, np0);
        collection(StoreDirectories.STORES).updateOne(session, new Document("_id", STORE), new Document("$set", new Document("unlistedSince", new Date())));
        try (MockedStatic<StoreSync> sync = store()) {
            StoreSync.next(session);
            sync.verify(() -> StoreSync.retrieveListsFromStore(anyString(), anyString(), anyString()), never());
        }
    }

    @Test
    void switchedOffNothingIsAsked() throws Exception {
        seedLoadedAccount(10, np0);
        fakeEnv.addVariable("REGISTRY_STORE_CHECK_INTERVAL", "0").build();
        try (MockedStatic<StoreSync> sync = store()) {
            StoreSync.next(session);
            sync.verify(() -> StoreSync.retrieveListsFromStore(anyString(), anyString(), anyString()), never());
        }
    }

    // ------------------------------------------------------------------ core lists

    /**
     * Makes the pubkey of {@link #agentKey()} one whose core lists this registry keeps, as
     * LOAD_CORE does for an account the trust calculation reaches, with a store on record.
     */
    private String seedReachedPubkey() throws Exception {
        String ph = Utils.getHash(RegistryDB.getPubkey(endorsement(agentKey())));
        seed("lists", new Document("pubkey", ph).append("type", INTRO_TYPE_HASH).append("status", EntryStatus.loaded.getValue()));
        seed("lists", new Document("pubkey", ph).append("type", ENDORSE_TYPE_HASH).append("status", EntryStatus.loaded.getValue()));
        seedRow(STORE, ph);
        return ph;
    }

    private List<String> endorsementsListed(String ph) {
        List<String> nps = new ArrayList<>();
        for (Document d : collection("listEntries").find(session, new Document("pubkey", ph).append("type", ENDORSE_TYPE_HASH))) {
            nps.add(d.getString("np"));
        }
        return nps;
    }

    /**
     * An endorsement that only a store holds gets on this registry's endorsement list, from
     * which the next trust calculation counts it, whatever the pubkey's quota. It is recorded
     * as done, and the store is not asked for the core lists of that pubkey again.
     */
    @Test
    void takesAnEndorsementOnlyAStoreHolds() throws Exception {
        String ph = seedReachedPubkey();
        Nanopub endorsement = endorsement(agentKey());
        try (MockedStatic<StoreSync> sync = store()) {
            storeServes(sync, STORE, ph, ENDORSE_TYPE_HASH, endorsement);

            StoreSync.next(session);

            assertEquals(List.of(ac(endorsement)), endorsementsListed(ph));
            assertNotNull(row(STORE, ph).getDate("coreDone"));
            var pending = TrustUpdateTrigger.class.getDeclaredField("pending");
            pending.setAccessible(true);
            assertTrue(((java.util.concurrent.atomic.AtomicBoolean) pending.get(null)).get(),
                    "the trust calculation is asked to run early, as it is when an endorsement is published here");

            StoreSync.next(session);
            StoreSync.forgetAll();
            StoreSync.next(session);
            sync.verify(() -> StoreSync.retrieveListsFromStore(anyString(), anyString(), anyString()), times(1));
        }
    }

    /**
     * A list of a type is for the nanopubs of that type. Any other nanopub of the pubkey that a
     * store has on it is passed over: it would be stored whatever the pubkey's quota.
     */
    @Test
    void passesOverANanopubThatDoesNotBelongOnACoreList() throws Exception {
        String ph = seedReachedPubkey();
        Nanopub endorsement = endorsement(agentKey());
        Nanopub other = plain(agentKey());
        try (MockedStatic<StoreSync> sync = store()) {
            storeServes(sync, STORE, ph, ENDORSE_TYPE_HASH, other, endorsement);

            StoreSync.next(session);

            assertEquals(List.of(ac(endorsement)), endorsementsListed(ph));
            assertNull(collection(Collection.NANOPUBS.toString()).find(session, new Document("_id", ac(other))).first(), "not even stored");
            assertNotNull(row(STORE, ph).getDate("coreDone"));
        }
    }

    @Test
    void thePubkeyOfNoReachedAccountIsNotAskedFor() throws Exception {
        seedRow(STORE, "e".repeat(64));
        try (MockedStatic<StoreSync> sync = store()) {
            StoreSync.next(session);
            sync.verify(() -> StoreSync.retrieveListsFromStore(anyString(), anyString(), anyString()), never());
        }
    }

    @Test
    void aCoreListThatEndsEarlyIsNotRecordedAsDone() throws Exception {
        String ph = seedReachedPubkey();
        Nanopub first = endorsement(agentKey());
        Nanopub second = endorsement(agentKey());
        try (MockedStatic<StoreSync> sync = store()) {
            storeServes(sync, STORE, ph, ENDORSE_TYPE_HASH, first, second);
            sync.when(() -> StoreSync.retrieveNanopubsFromStore(STORE, CHECKSUM, ph, ENDORSE_TYPE_HASH, null))
                    .thenAnswer(invocation -> Stream.of(new MaybeNanopub(first)));

            StoreSync.next(session);

            assertNull(row(STORE, ph).get("coreDone"));
            assertEquals(List.of(ac(first)), endorsementsListed(ph));
        }
    }

    // ------------------------------------------------------------------ the requests themselves

    private static CloseableHttpResponse response(int status, String body, String... headers) throws IOException {
        CloseableHttpResponse resp = mock(CloseableHttpResponse.class);
        when(resp.getStatusLine()).thenReturn(new BasicStatusLine(HttpVersion.HTTP_1_1, status, "Reason"));
        for (int i = 0; i < headers.length; i += 2) {
            when(resp.getFirstHeader(headers[i])).thenReturn(new BasicHeader(headers[i], headers[i + 1]));
        }
        HttpEntity entity = mock(HttpEntity.class);
        when(resp.getEntity()).thenReturn(entity);
        when(entity.getContent()).thenAnswer(i -> new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
        return resp;
    }

    private static final String[] AS_THE_STORE = {"Nanopub-Registry-Read-Only", "true", "Nanopub-Registry-Store-Checksum", CHECKSUM};

    /**
     * Runs a request against a store that gives the one answer.
     */
    private static <T> T asking(CloseableHttpResponse answer, org.junit.jupiter.api.function.ThrowingSupplier<T> request) throws Throwable {
        try (MockedStatic<NanopubUtils> http = mockStatic(NanopubUtils.class, CALLS_REAL_METHODS)) {
            CloseableHttpClient client = mock(CloseableHttpClient.class);
            http.when(NanopubUtils::getHttpClient).thenReturn(client);
            when(client.execute(any(HttpUriRequest.class))).thenReturn(answer);
            return request.get();
        }
    }

    @Test
    void readsTheListsAndEntriesOfAStore() throws Throwable {
        String lists = "[{\"pubkey\":\"" + pubkey + "\",\"type\":\"$\",\"maxPosition\":1,\"checksum\":\"" + afterBoth + "\"}]";
        assertEquals(Map.of("$", new NanopubLoader.PeerList(2, afterBoth)),
                asking(response(200, lists, AS_THE_STORE), () -> StoreSync.retrieveListsFromStore(STORE, CHECKSUM, pubkey)));

        String entries = "[\n{\"pubkey\": \"" + pubkey + "\", \"type\": \"$\", \"position\": 0, \"np\": \"" + ac(np0) + "\", \"checksum\": \"" + afterFirst + "\", \"invalidated\": false},\n"
                         + "{\"pubkey\": \"" + pubkey + "\", \"type\": \"$\", \"position\": 1, \"np\": \"" + ac(np1) + "\", \"checksum\": \"" + afterBoth + "\"}\n]";
        assertEquals(entries(np0, np1),
                asking(response(200, entries, AS_THE_STORE), () -> StoreSync.retrieveEntriesFromStore(STORE, CHECKSUM, pubkey, "$", 2)));
        assertThrows(IOException.class,
                () -> asking(response(200, entries, AS_THE_STORE), () -> StoreSync.retrieveEntriesFromStore(STORE, CHECKSUM, pubkey, "$", 3)),
                "fewer entries than the store said");
        assertThrows(IOException.class,
                () -> asking(response(200, entries, AS_THE_STORE), () -> StoreSync.retrieveEntriesFromStore(STORE, CHECKSUM, pubkey, "$", 1)),
                "more entries than the store said");
    }

    /**
     * An answer counts only if it is the answer of the store the row is for: a read-only
     * registry that announces the checksum on record.
     */
    @Test
    void anAnswerThatIsNotTheStoresIsRefused() {
        String lists = "[]";
        assertThrows(IOException.class, () -> asking(response(200, lists, "Nanopub-Registry-Read-Only", "true", "Nanopub-Registry-Store-Checksum", "c2"),
                () -> StoreSync.retrieveListsFromStore(STORE, CHECKSUM, pubkey)), "another checksum: the file behind the store was swapped");
        assertThrows(IOException.class, () -> asking(response(200, lists, "Nanopub-Registry-Store-Checksum", CHECKSUM),
                () -> StoreSync.retrieveListsFromStore(STORE, CHECKSUM, pubkey)), "not read-only");
        assertThrows(IOException.class, () -> asking(response(503, "down", AS_THE_STORE),
                () -> StoreSync.retrieveListsFromStore(STORE, CHECKSUM, pubkey)));
        assertThrows(IOException.class, () -> asking(response(200, "not JSON", AS_THE_STORE),
                () -> StoreSync.retrieveListsFromStore(STORE, CHECKSUM, pubkey)));
        assertThrows(IOException.class, () -> asking(response(200, lists, "Nanopub-Registry-Read-Only", "true"),
                () -> StoreSync.retrieveNanopubsFromStore(STORE, CHECKSUM, pubkey, "$", null)), "no checksum announced");
    }

}
