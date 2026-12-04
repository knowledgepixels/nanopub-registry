package com.knowledgepixels.registry;

import com.knowledgepixels.registry.utils.FakeEnv;
import com.knowledgepixels.registry.utils.TestUtils;
import com.mongodb.client.ClientSession;
import org.bson.Document;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.nanopub.Nanopub;
import org.nanopub.NanopubImpl;
import org.nanopub.testsuite.NanopubTestSuite;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;

import java.util.Map;

import static com.knowledgepixels.registry.RegistryDB.collection;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests what {@link NanopubLoader#loadFromPeer(ClientSession, Nanopub, String)} does with a
 * nanopub a peer serves, once quotas are enforced (issue #221). Which nanopubs are taken is
 * {@link PublishPolicyTest}'s business; this is about what happens to the ones that are not.
 */
@Testcontainers
class LoadFromPeerTest {

    @Container
    private static final MongoDBContainer mongoDBContainer = new MongoDBContainer("mongo:7.0.0");

    /**
     * A nanopub from the test suite, created on 2020-07-08.
     */
    private static final String DATED_AC = "RAjPRftIBK8ZbR2LausQpdsMbI39_eRe07AZwfHTsm2dY";

    private FakeEnv fakeEnv;
    private ClientSession session;

    @BeforeEach
    void setUp() throws Exception {
        fakeEnv = TestUtils.setupFakeEnv();
        TestUtils.setupDBEnv(mongoDBContainer, "nanopubRegistry");
        TestUtils.clearStaticFields(RegistryDB.class, "mongoClient", "mongoDB");
        RegistryDB.init();
        session = RegistryDB.getClient().startSession();
        CoverageFilter.init();
        AgentFilter.init();
        TestUtils.clearStaticFields(AgentFilter.class, Map.of("enforceQuota", true));
    }

    @AfterEach
    void tearDown() {
        TestUtils.clearStaticFields(AgentFilter.class, Map.of("enforceQuota", false));
        session.close();
        RegistryDB.getDB().drop();
        RegistryDB.getClient().close();
        fakeEnv.reset();
    }

    private static Nanopub nanopub() throws Exception {
        return new NanopubImpl(NanopubTestSuite.getLatest().getByArtifactCode(DATED_AC).getFirst().toFile());
    }

    private static Document account(String pubkeyHash, EntryStatus status) {
        return new Document("agent", "https://example.org/agent").append("pubkey", pubkeyHash)
                .append("status", status.getValue()).append("quota", 5);
    }

    /**
     * Five nanopubs on the pubkey's list of all its nanopubs, which is its quota.
     */
    private void seedFullList(String pubkeyHash) {
        RegistryDB.insert(session, "lists", new Document("pubkey", pubkeyHash)
                .append("type", "$").append("maxPosition", 4L).append("status", EntryStatus.loaded.getValue()));
    }

    private String statusOf(String collectionName, String pubkeyHash) {
        return collection(collectionName).find(session, new Document("pubkey", pubkeyHash)).first().getString("status");
    }

    private boolean held(String artifactCode) {
        return RegistryDB.has(session, Collection.NANOPUBS.toString(), artifactCode);
    }

    @Test
    void aNanopubOverTheQuotaIsNotStoredAndCapsTheAccount() throws Exception {
        Nanopub np = nanopub();
        String pubkey = RegistryDB.getPubkey(np);
        String pubkeyHash = Utils.getHash(pubkey);
        RegistryDB.insert(session, Collection.ACCOUNTS.toString(), account(pubkeyHash, EntryStatus.loaded));
        // A trust calculation under way, which has staged the account as it stands.
        RegistryDB.insert(session, "accounts_loading", account(pubkeyHash, EntryStatus.loaded));
        seedFullList(pubkeyHash);

        NanopubLoader.loadFromPeer(session, np, pubkey);

        assertFalse(held(DATED_AC), "a nanopub over the quota is left on the peers");
        assertEquals(EntryStatus.capped.getValue(), statusOf(Collection.ACCOUNTS.toString(), pubkeyHash),
                "the account is loaded as far as its quota allows, which a later quota increase resumes");
        assertEquals(EntryStatus.capped.getValue(), statusOf("accounts_loading", pubkeyHash),
                "the release of the calculation under way does not undo the mark");
    }

    @Test
    void aNanopubUnderTheQuotaIsStoredAndListed() throws Exception {
        Nanopub np = nanopub();
        String pubkey = RegistryDB.getPubkey(np);
        String pubkeyHash = Utils.getHash(pubkey);
        RegistryDB.insert(session, Collection.ACCOUNTS.toString(), account(pubkeyHash, EntryStatus.loaded));
        RegistryDB.insert(session, "lists", new Document("pubkey", pubkeyHash)
                .append("type", "$").append("status", EntryStatus.loaded.getValue()));

        NanopubLoader.loadFromPeer(session, np, pubkey);

        assertTrue(held(DATED_AC));
        assertTrue(RegistryDB.has(session, "listEntries", new Document("pubkey", pubkeyHash)
                .append("type", "$").append("np", DATED_AC)), "it is on the list of all nanopubs of its pubkey");
        assertEquals(EntryStatus.loaded.getValue(), statusOf(Collection.ACCOUNTS.toString(), pubkeyHash));
    }

    /**
     * Introductions and endorsements have a margin beyond the quota (issue #260).
     */
    @Test
    void anIntroductionOverTheQuotaIsTakenWithinTheMargin() throws Exception {
        Nanopub intro = new NanopubImpl(NanopubTestSuite.getLatest()
                .getByArtifactCode("RATq2i1SMq-Ci6-1MAFALTELRRSL7xAsI4iQOC3cgMldE").getFirst().toFile());
        String pubkey = RegistryDB.getPubkey(intro);
        String pubkeyHash = Utils.getHash(pubkey);
        // Ten nanopubs held under a quota of ten, which leaves a margin of one.
        RegistryDB.insert(session, Collection.ACCOUNTS.toString(), account(pubkeyHash, EntryStatus.capped).append("quota", 10));
        RegistryDB.insert(session, "lists", new Document("pubkey", pubkeyHash)
                .append("type", "$").append("maxPosition", 9L).append("status", EntryStatus.loaded.getValue()));

        NanopubLoader.loadFromPeer(session, intro, pubkey);

        assertTrue(held("RATq2i1SMq-Ci6-1MAFALTELRRSL7xAsI4iQOC3cgMldE"));
    }

    /**
     * An account that is approved and not loaded yet is LOAD_FULL's, which caps it itself if
     * it gets to the quota.
     */
    @Test
    void anAccountWaitingForTheFullLoadIsLeftToIt() throws Exception {
        Nanopub np = nanopub();
        String pubkey = RegistryDB.getPubkey(np);
        String pubkeyHash = Utils.getHash(pubkey);
        RegistryDB.insert(session, Collection.ACCOUNTS.toString(), account(pubkeyHash, EntryStatus.toLoad));
        seedFullList(pubkeyHash);

        NanopubLoader.loadFromPeer(session, np, pubkey);

        assertFalse(held(DATED_AC));
        assertEquals(EntryStatus.toLoad.getValue(), statusOf(Collection.ACCOUNTS.toString(), pubkeyHash));
    }

    @Test
    void withoutEnforcementANanopubOverTheQuotaIsTakenAsBefore() throws Exception {
        TestUtils.clearStaticFields(AgentFilter.class, Map.of("enforceQuota", false));
        Nanopub np = nanopub();
        String pubkey = RegistryDB.getPubkey(np);
        String pubkeyHash = Utils.getHash(pubkey);
        RegistryDB.insert(session, Collection.ACCOUNTS.toString(), account(pubkeyHash, EntryStatus.loaded));
        seedFullList(pubkeyHash);

        NanopubLoader.loadFromPeer(session, np, pubkey);

        assertTrue(held(DATED_AC));
        assertEquals(EntryStatus.loaded.getValue(), statusOf(Collection.ACCOUNTS.toString(), pubkeyHash));
    }

}
