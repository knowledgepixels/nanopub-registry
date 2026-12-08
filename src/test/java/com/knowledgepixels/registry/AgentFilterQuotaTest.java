package com.knowledgepixels.registry;

import com.knowledgepixels.registry.utils.FakeEnv;
import com.knowledgepixels.registry.utils.PageMocks;
import com.knowledgepixels.registry.utils.TestUtils;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;
import org.bson.Document;
import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;
import org.nanopub.Nanopub;
import org.nanopub.NanopubCreator;
import org.nanopub.vocabulary.NPX;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/**
 * Tests for {@link AgentFilter}'s runtime decisions — quota lookup, publish
 * authorization and quota exhaustion. {@link AgentFilterTest} covers config parsing.
 * <p>
 * Quota enforcement is read from {@code REGISTRY_ENFORCE_QUOTA} via
 * {@code System.getenv} rather than the injectable env reader, so it is toggled
 * here by writing the resolved static field directly.
 */
class AgentFilterQuotaTest {

    private static final String PUBKEY = "pubkeyhash1234";
    private static final String EXPLICIT_PUBKEY = "explicitpubkey";

    private FakeEnv fakeEnv;

    @BeforeEach
    void setUp() {
        fakeEnv = TestUtils.setupFakeEnv();
    }

    @AfterEach
    void tearDown() {
        setEnforceQuota(false);
        fakeEnv.reset();
    }

    private static void setEnforceQuota(boolean value) {
        TestUtils.clearStaticFields(AgentFilter.class, Map.of("enforceQuota", value));
    }

    /**
     * Stubs the one {@code accounts} lookup that {@code getQuota} performs, which asks for
     * every status a quota is read from at once.
     */
    private static void stubAccount(PageMocks.Db db, Document result) {
        MongoCollection<Document> accounts = db.collection(Collection.ACCOUNTS.toString());
        FindIterable<Document> it = PageMocks.findIterable(result == null ? List.of() : List.of(result));
        when(accounts.find(eq(db.session), eq(new Document("pubkey", PUBKEY)
                .append("status", new Document("$in", List.of("loaded", "toLoad", "capped")))))).thenReturn(it);
    }

    private static void stubDollarList(PageMocks.Db db, Document result) {
        db.stubGetOne("lists", new Document("pubkey", PUBKEY).append("type", "$"), result);
    }

    // --- getQuota ------------------------------------------------------------

    @Test
    void explicitPubkeyQuotaTakesPrecedence() {
        fakeEnv.addVariable("REGISTRY_COVERAGE_AGENTS", "viaSetting " + EXPLICIT_PUBKEY + ":5000").build();
        AgentFilter.init();

        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);

            // No account lookup should be needed at all for an explicitly configured pubkey.
            assertEquals(5000, AgentFilter.getQuota(db.session, EXPLICIT_PUBKEY));
        }
    }

    @Test
    void loadedAccountQuotaIsUsedWhenViaSetting() {
        fakeEnv.addVariable("REGISTRY_COVERAGE_AGENTS", "viaSetting").build();
        AgentFilter.init();

        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            stubAccount(db, new Document("pubkey", PUBKEY).append("quota", 1234));

            assertEquals(1234, AgentFilter.getQuota(db.session, PUBKEY));
        }
    }

    @Test
    void approvedButNotYetLoadedAccountsAlsoGetTheirQuota() {
        fakeEnv.addVariable("REGISTRY_COVERAGE_AGENTS", "viaSetting").build();
        AgentFilter.init();

        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            stubAccount(db, new Document("pubkey", PUBKEY).append("status", "toLoad").append("quota", 99));

            // An agent approved by the trust network can publish before its backlog is loaded.
            assertEquals(99, AgentFilter.getQuota(db.session, PUBKEY));
        }
    }

    /**
     * A capped account has spent its quota, but it is still an approved account: reading no
     * quota from it would make it indistinguishable from a pubkey nobody has approved.
     */
    @Test
    void cappedAccountsStillReportTheirQuota() {
        fakeEnv.addVariable("REGISTRY_COVERAGE_AGENTS", "viaSetting").build();
        AgentFilter.init();

        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            stubAccount(db, new Document("pubkey", PUBKEY).append("status", "capped").append("quota", 2814));

            assertEquals(2814, AgentFilter.getQuota(db.session, PUBKEY));

            setEnforceQuota(true);
            stubDollarList(db, new Document("maxPosition", 3635L));
            assertTrue(AgentFilter.isAllowed(db.session, PUBKEY),
                    "a capped account is authorized; what it is out of is quota");
            assertTrue(AgentFilter.isOverQuota(db.session, PUBKEY));
        }
    }

    @Test
    void unknownPubkeyHasNoQuota() {
        fakeEnv.addVariable("REGISTRY_COVERAGE_AGENTS", "viaSetting").build();
        AgentFilter.init();

        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            stubAccount(db, null);

            assertEquals(-1, AgentFilter.getQuota(db.session, PUBKEY));
        }
    }

    @Test
    void accountsAreNotConsultedWhenViaSettingIsOff() {
        fakeEnv.addVariable("REGISTRY_COVERAGE_AGENTS", EXPLICIT_PUBKEY + ":10").build();
        AgentFilter.init();

        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            // Deliberately no account stubs: touching the collection would NPE.

            assertEquals(-1, AgentFilter.getQuota(db.session, PUBKEY));
        }
    }

    // --- isAllowed -----------------------------------------------------------

    @Test
    void everyoneIsAllowedWhenEnforcementIsOff() {
        fakeEnv.addVariable("REGISTRY_COVERAGE_AGENTS", "viaSetting").build();
        AgentFilter.init();
        setEnforceQuota(false);

        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);

            // No DB stubs needed: the check short-circuits before any lookup.
            assertTrue(AgentFilter.isAllowed(db.session, PUBKEY));
        }
    }

    @Test
    void unknownPubkeyIsRejectedWhenEnforcementIsOn() {
        fakeEnv.addVariable("REGISTRY_COVERAGE_AGENTS", "viaSetting").build();
        AgentFilter.init();
        setEnforceQuota(true);

        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            stubAccount(db, null);

            assertFalse(AgentFilter.isAllowed(db.session, PUBKEY));
        }
    }

    @Test
    void knownPubkeyIsAllowedWhenEnforcementIsOn() {
        fakeEnv.addVariable("REGISTRY_COVERAGE_AGENTS", "viaSetting").build();
        AgentFilter.init();
        setEnforceQuota(true);

        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            stubAccount(db, new Document("pubkey", PUBKEY).append("quota", 10));

            assertTrue(AgentFilter.isAllowed(db.session, PUBKEY));
        }
    }

    // --- isOverQuota ---------------------------------------------------------

    @Test
    void nobodyIsOverQuotaWhenEnforcementIsOff() {
        fakeEnv.addVariable("REGISTRY_COVERAGE_AGENTS", "viaSetting").build();
        AgentFilter.init();
        setEnforceQuota(false);

        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);

            assertFalse(AgentFilter.isOverQuota(db.session, PUBKEY));
        }
    }

    @Test
    void disallowedPubkeyCountsAsOverQuota() {
        fakeEnv.addVariable("REGISTRY_COVERAGE_AGENTS", "viaSetting").build();
        AgentFilter.init();
        setEnforceQuota(true);

        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            stubAccount(db, null);

            assertTrue(AgentFilter.isOverQuota(db.session, PUBKEY));
        }
    }

    @Test
    void pubkeyUnderItsQuotaMayStillPublish() {
        fakeEnv.addVariable("REGISTRY_COVERAGE_AGENTS", "viaSetting").build();
        AgentFilter.init();
        setEnforceQuota(true);

        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            stubAccount(db, new Document("pubkey", PUBKEY).append("quota", 10));
            // maxPosition is zero-based, so 8 means 9 nanopubs published.
            stubDollarList(db, new Document("maxPosition", 8L));

            assertFalse(AgentFilter.isOverQuota(db.session, PUBKEY));
        }
    }

    @Test
    void pubkeyAtItsQuotaIsOver() {
        fakeEnv.addVariable("REGISTRY_COVERAGE_AGENTS", "viaSetting").build();
        AgentFilter.init();
        setEnforceQuota(true);

        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            stubAccount(db, new Document("pubkey", PUBKEY).append("quota", 10));
            // maxPosition 9 means 10 nanopubs, which exactly fills a quota of 10.
            stubDollarList(db, new Document("maxPosition", 9L));

            assertTrue(AgentFilter.isOverQuota(db.session, PUBKEY));
        }
    }

    @Test
    void pubkeyWithNoListYetIsUnderQuota() {
        fakeEnv.addVariable("REGISTRY_COVERAGE_AGENTS", "viaSetting").build();
        AgentFilter.init();
        setEnforceQuota(true);

        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            stubAccount(db, new Document("pubkey", PUBKEY).append("quota", 10));
            stubDollarList(db, null);

            assertFalse(AgentFilter.isOverQuota(db.session, PUBKEY));
        }
    }

    @Test
    void zeroQuotaBlocksImmediately() {
        fakeEnv.addVariable("REGISTRY_COVERAGE_AGENTS", PUBKEY + ":0").build();
        AgentFilter.init();
        setEnforceQuota(true);

        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            stubDollarList(db, null);

            // A quota of 0 is still "allowed" (>= 0) but leaves no room to publish.
            assertTrue(AgentFilter.isAllowed(db.session, PUBKEY));
            assertTrue(AgentFilter.isOverQuota(db.session, PUBKEY));
        }
    }

    // --- the margin for maintenance nanopubs (issue #260) ---------------------

    private static int count = 0;

    private static IRI iri(String value) {
        return SimpleValueFactory.getInstance().createIRI(value);
    }

    /**
     * An unsigned nanopub with one assertion statement and, if given, a declared type.
     * {@link AgentFilter#isMaintenance} looks at the types only.
     */
    private static Nanopub nanopub(IRI predicate, IRI declaredType) throws Exception {
        NanopubCreator creator = new NanopubCreator("http://example.org/np" + (count++) + "/");
        creator.addAssertionStatement(iri("http://example.org/agent"), predicate, iri("https://w3id.org/np/RAsomething"));
        if (declaredType != null) {
            creator.addPubinfoStatement(NPX.HAS_NANOPUB_TYPE, declaredType);
        }
        creator.addProvenanceStatement(iri("http://www.w3.org/ns/prov#wasAttributedTo"), iri("http://example.org/agent"));
        creator.addPubinfoStatement(iri("http://purl.org/dc/terms/creator"), iri("http://example.org/agent"));
        return creator.finalizeNanopub();
    }

    private static Nanopub endorsement() throws Exception {
        return nanopub(iri(NanopubLoader.ENDORSE_TYPE), null);
    }

    private static Nanopub plain() throws Exception {
        return nanopub(iri("http://example.org/says"), null);
    }

    /** Stubs an approved account of PUBKEY with the given quota, holding the given number of nanopubs. */
    private static void stubAccountHolding(PageMocks.Db db, int quota, long held) {
        stubAccount(db, new Document("pubkey", PUBKEY).append("status", "capped").append("quota", quota));
        stubDollarList(db, held == 0 ? null : new Document("maxPosition", held - 1));
    }

    @Test
    void introductionsAndEndorsementsAreMaintenanceNanopubs() throws Exception {
        assertTrue(AgentFilter.isMaintenance(endorsement(), PUBKEY));
        assertTrue(AgentFilter.isMaintenance(nanopub(iri("http://example.org/says"), iri(NanopubLoader.INTRO_TYPE)), PUBKEY));
        assertFalse(AgentFilter.isMaintenance(plain(), PUBKEY));
    }

    @Test
    void aRetractionIsNotAMaintenanceNanopub() throws Exception {
        assertFalse(AgentFilter.isMaintenance(nanopub(NPX.RETRACTS, null), PUBKEY),
                "retractions and new versions count against the quota like any other nanopub");
    }

    @Test
    void aQuotaGrantIsAMaintenanceNanopubOnlyFromAQuotaAuthority() throws Exception {
        Nanopub grant = nanopub(QuotaGrant.HAS_QUOTA, QuotaGrant.QUOTA_GRANT);
        assertFalse(AgentFilter.isMaintenance(grant, PUBKEY));

        String authority = "a".repeat(64);
        fakeEnv.addVariable("REGISTRY_QUOTA_AUTHORITIES", authority).build();
        AgentFilter.init();
        assertTrue(AgentFilter.isMaintenance(grant, authority));
        assertTrue(AgentFilter.isMaintenanceList(QuotaGrant.QUOTA_GRANT_TYPE_HASH, authority));
        assertFalse(AgentFilter.isMaintenanceList(QuotaGrant.QUOTA_GRANT_TYPE_HASH, PUBKEY));
    }

    @Test
    void theListsOfIntroductionsAndEndorsementsAreMaintenanceLists() {
        assertTrue(AgentFilter.isMaintenanceList(NanopubLoader.INTRO_TYPE_HASH, PUBKEY));
        assertTrue(AgentFilter.isMaintenanceList(NanopubLoader.ENDORSE_TYPE_HASH, PUBKEY));
        assertFalse(AgentFilter.isMaintenanceList("$", PUBKEY));
    }

    @Test
    void aMaintenanceNanopubGetsInBeyondTheQuotaWithinTheMargin() throws Exception {
        setEnforceQuota(true);
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            stubAccountHolding(db, 1000, 1009);

            assertTrue(AgentFilter.isOverQuotaFor(db.session, PUBKEY, plain()));
            assertFalse(AgentFilter.isOverQuotaFor(db.session, PUBKEY, endorsement()),
                    "the margin is 1% of the quota by default");
        }
    }

    @Test
    void nothingGetsInBeyondTheMargin() throws Exception {
        setEnforceQuota(true);
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            stubAccountHolding(db, 1000, 1010);

            assertTrue(AgentFilter.isOverQuotaFor(db.session, PUBKEY, endorsement()));
        }
    }

    @Test
    void theMarginIsRoundedUp() {
        assertEquals(10, AgentFilter.maintenanceMargin(1000));
        assertEquals(11, AgentFilter.maintenanceMargin(1001));
        assertEquals(1, AgentFilter.maintenanceMargin(10), "a small quota still leaves room for one");
        assertEquals(0, AgentFilter.maintenanceMargin(0));
    }

    @Test
    void aSmallQuotaStillLeavesRoomForOneMaintenanceNanopub() throws Exception {
        setEnforceQuota(true);
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            stubAccountHolding(db, 10, 10);

            assertFalse(AgentFilter.isOverQuotaFor(db.session, PUBKEY, endorsement()));
        }
    }

    @Test
    void theMarginIsASetting() throws Exception {
        fakeEnv.addVariable("REGISTRY_QUOTA_MAINTENANCE_MARGIN", "5").build();
        setEnforceQuota(true);
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            stubAccountHolding(db, 100, 104);
            assertFalse(AgentFilter.isOverQuotaFor(db.session, PUBKEY, endorsement()));

            stubAccountHolding(db, 100, 105);
            assertTrue(AgentFilter.isOverQuotaFor(db.session, PUBKEY, endorsement()));
        }
    }

    @Test
    void aMarginOfZeroTakesNothingBeyondTheQuota() throws Exception {
        fakeEnv.addVariable("REGISTRY_QUOTA_MAINTENANCE_MARGIN", "0").build();
        setEnforceQuota(true);
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            stubAccountHolding(db, 100, 100);

            assertTrue(AgentFilter.isOverQuotaFor(db.session, PUBKEY, endorsement()));
        }
    }

    @Test
    void aQuotaOfZeroLeavesNoMargin() throws Exception {
        setEnforceQuota(true);
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            stubAccountHolding(db, 0, 0);

            assertTrue(AgentFilter.isOverQuotaFor(db.session, PUBKEY, endorsement()),
                    "a quota of 0 shuts an account off");
        }
    }

    // --- seemsToFit (issue #287) ----------------------------------------------

    /**
     * A list fits if what the source has more of it than this registry fits into the room
     * the quota has left: here 40 of 100, with a list of 30 held already.
     */
    @Test
    void aListFitsIfWhatItHasMoreFitsIntoTheRoomLeft() {
        fakeEnv.addVariable("REGISTRY_COVERAGE_AGENTS", "viaSetting").build();
        AgentFilter.init();
        setEnforceQuota(true);
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            stubAccountHolding(db, 100, 60);
            db.stubGetOne("lists", new Document("pubkey", PUBKEY).append("type", "typeA"), new Document("maxPosition", 29L));
            db.stubGetOne("lists", new Document("pubkey", PUBKEY).append("type", "typeB"), null);

            assertEquals(40, AgentFilter.getRoom(db.session, PUBKEY));
            assertTrue(AgentFilter.seemsToFit(db.session, PUBKEY, "typeA", 70), "30 held, 40 more, room for 40");
            assertFalse(AgentFilter.seemsToFit(db.session, PUBKEY, "typeA", 71), "one more than fits");
            assertTrue(AgentFilter.seemsToFit(db.session, PUBKEY, "typeB", 40), "a list this registry has nothing of");
            assertFalse(AgentFilter.seemsToFit(db.session, PUBKEY, "typeB", 41));
            assertTrue(AgentFilter.seemsToFit(db.session, PUBKEY, "typeA", 10), "a shorter list than the one held");
        }
    }

    /**
     * Lists of maintenance nanopubs are taken whatever their size, as they have a margin
     * beyond the quota, and so is any list where no quota is enforced.
     */
    @Test
    void maintenanceListsAndUnenforcedQuotasAlwaysFit() {
        fakeEnv.addVariable("REGISTRY_COVERAGE_AGENTS", "viaSetting").build();
        AgentFilter.init();
        setEnforceQuota(true);
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            stubAccountHolding(db, 100, 100);

            assertEquals(0, AgentFilter.getRoom(db.session, PUBKEY));
            assertTrue(AgentFilter.seemsToFit(db.session, PUBKEY, NanopubLoader.INTRO_TYPE_HASH, 1000));
            assertTrue(AgentFilter.seemsToFit(db.session, PUBKEY, NanopubLoader.ENDORSE_TYPE_HASH, 1000));
            db.stubGetOne("lists", new Document("pubkey", PUBKEY).append("type", "typeA"), null);
            assertFalse(AgentFilter.seemsToFit(db.session, PUBKEY, "typeA", 1));

            setEnforceQuota(false);
            assertEquals(Long.MAX_VALUE, AgentFilter.getRoom(db.session, PUBKEY));
            assertTrue(AgentFilter.seemsToFit(db.session, PUBKEY, "typeA", 1000));
        }
    }

    @Test
    void underItsQuotaAPubkeyTakesAnything() throws Exception {
        setEnforceQuota(true);
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            stubAccountHolding(db, 100, 99);

            assertFalse(AgentFilter.isOverQuotaFor(db.session, PUBKEY, plain()));
        }
    }

}
