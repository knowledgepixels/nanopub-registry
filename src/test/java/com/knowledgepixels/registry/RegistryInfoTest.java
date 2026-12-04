package com.knowledgepixels.registry;

import com.knowledgepixels.registry.utils.FakeEnv;
import com.knowledgepixels.registry.utils.PageMocks;
import com.knowledgepixels.registry.utils.TestUtils;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoCollection;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

class RegistryInfoTest {

    private static final Long SETUP_ID = 1L;
    public static final Long TRUST_STATE_COUNTER = 0L;
    public static final String LAST_TRUST_STATE_UPDATE = "test_state";
    public static final String TRUST_STATE_HASH = "hash_value";
    public static final String TRUST_NETWORK_HASH = "network_hash_value";
    public static final String STATUS = "test_running";
    // What a registry stored at first launch, before the coverage settings were reported from
    // the running configuration. Such values can still sit in a database and must be ignored.
    public static final String STALE_COVERAGE_TYPES = "coverage_type";
    public static final String STALE_COVERAGE_AGENTS = "coverage_agent";
    // What the registry runs with.
    public static final String COVERAGE_TYPES = "http://example.org/TypeA http://example.org/TypeB";
    public static final String COVERAGE_AGENTS = "viaSetting abc123:5000";
    public static final String CURRENT_SETTING = "current_setting";
    public static final String ORIGINAL_SETTING = "original_setting";
    public static final Long AGENT_COUNT = 0L;
    public static final Long ACCOUNT_COUNT = 0L;
    public static final Long NANOPUB_COUNT = 102638L;
    public static final Long LOAD_COUNTER = 0L;
    public static final Boolean IS_TEST_INSTANCE = Boolean.FALSE;

    @BeforeEach
    void configureCoverage() {
        // Given with untidy whitespace: it is reported with single spaces.
        TestUtils.setupFakeEnv()
                .addVariable("REGISTRY_COVERAGE_TYPES", " http://example.org/TypeA\n http://example.org/TypeB ")
                .addVariable("REGISTRY_COVERAGE_AGENTS", "viaSetting   abc123:5000").build();
        CoverageFilter.init();
        AgentFilter.init();
    }

    @AfterEach
    void restoreCoverage() {
        TestUtils.setupFakeEnv().reset();
        CoverageFilter.init();
        AgentFilter.init();
    }

    @Test
    void reportsDisabledFeatureFlags() {
        FakeEnv fakeEnv = TestUtils.setupFakeEnv();
        fakeEnv.addVariable("REGISTRY_ENABLE_TRUST_CALCULATION", "false")
                .addVariable("REGISTRY_ENABLE_OPTIONAL_LOAD", "false").build();
        try (MockedStatic<RegistryDB> registry = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(registry);
            registry.when(() -> RegistryDB.getValue(db.session, Collection.SETTING.toString(), "current")).thenReturn(CURRENT_SETTING);
            registry.when(() -> RegistryDB.getValue(db.session, Collection.SETTING.toString(), "original")).thenReturn(ORIGINAL_SETTING);
            when(db.collection(Collection.ACCOUNTS.toString()).countDocuments(db.session)).thenReturn(ACCOUNT_COUNT);
            when(db.collection(Collection.NANOPUBS.toString()).estimatedDocumentCount()).thenReturn(NANOPUB_COUNT);

            String json = RegistryInfo.getLocal(db.session).asJson();

            assertTrue(json.contains("\"trustCalculationEnabled\":false"));
            assertTrue(json.contains("\"optionalLoadEnabled\":false"));
            // agentCount stays null and Gson drops it, so consumers can tell "not computed"
            // apart from "zero agents".
            assertFalse(json.contains("agentCount"));
            assertTrue(json.contains("\"accountCount\":" + ACCOUNT_COUNT), "the other counts are still reported");
        } finally {
            fakeEnv.reset();
        }
    }

    @Test
    void getLocal() {
        ClientSession mockSession = mock(ClientSession.class);
        try (MockedStatic<RegistryDB> registry = mockStatic(RegistryDB.class)) {
            registry.when(() -> RegistryDB.getMaxValue(mockSession, Collection.NANOPUBS.toString(), "counter")).thenReturn(LOAD_COUNTER);
            registry.when(() -> RegistryDB.getValue(mockSession, Collection.SETTING.toString(), "current")).thenReturn(CURRENT_SETTING);
            registry.when(() -> RegistryDB.getValue(mockSession, Collection.SETTING.toString(), "original")).thenReturn(ORIGINAL_SETTING);

            MongoCollection mockServerInfoCollection = mock(MongoCollection.class);
            MongoCollection mockAgentsCollection = mock(MongoCollection.class);
            MongoCollection mockAccountsCollection = mock(MongoCollection.class);
            MongoCollection mockNanopubsCollection = mock(MongoCollection.class);

            registry.when(() -> RegistryDB.collection(Collection.SERVER_INFO.toString())).thenReturn(mockServerInfoCollection);
            registry.when(() -> RegistryDB.collection(Collection.AGENTS.toString())).thenReturn(mockAgentsCollection);
            registry.when(() -> RegistryDB.collection(Collection.ACCOUNTS.toString())).thenReturn(mockAccountsCollection);
            registry.when(() -> RegistryDB.collection(Collection.NANOPUBS.toString())).thenReturn(mockNanopubsCollection);

            java.util.List<org.bson.Document> serverInfoDocs = java.util.List.of(
                    new org.bson.Document("_id", "setupId").append("value", SETUP_ID),
                    new org.bson.Document("_id", "trustStateCounter").append("value", TRUST_STATE_COUNTER),
                    new org.bson.Document("_id", "lastTrustStateUpdate").append("value", LAST_TRUST_STATE_UPDATE),
                    new org.bson.Document("_id", "trustStateHash").append("value", TRUST_STATE_HASH),
                    new org.bson.Document("_id", "trustNetworkHash").append("value", TRUST_NETWORK_HASH),
                    new org.bson.Document("_id", "status").append("value", STATUS),
                    new org.bson.Document("_id", "coverageTypes").append("value", STALE_COVERAGE_TYPES),
                    new org.bson.Document("_id", "coverageAgents").append("value", STALE_COVERAGE_AGENTS),
                    new org.bson.Document("_id", "testInstance").append("value", IS_TEST_INSTANCE)
            );
            var mockFindIterable = mock(com.mongodb.client.FindIterable.class);
            when(mockServerInfoCollection.find(mockSession)).thenReturn(mockFindIterable);
            when(mockFindIterable.iterator()).thenAnswer(invocation -> {
                java.util.Iterator<org.bson.Document> it = serverInfoDocs.iterator();
                com.mongodb.client.MongoCursor<org.bson.Document> cursor = mock(com.mongodb.client.MongoCursor.class);
                when(cursor.hasNext()).thenAnswer(inv -> it.hasNext());
                when(cursor.next()).thenAnswer(inv -> it.next());
                return cursor;
            });
            when(mockFindIterable.spliterator()).thenAnswer(invocation -> serverInfoDocs.spliterator());

            when(mockAgentsCollection.countDocuments(mockSession)).thenReturn(AGENT_COUNT);
            when(mockAccountsCollection.countDocuments(mockSession)).thenReturn(ACCOUNT_COUNT);
            when(mockNanopubsCollection.estimatedDocumentCount()).thenReturn(NANOPUB_COUNT);

            RegistryInfo registryInfo = RegistryInfo.getLocal(mockSession);
            String expectedJson = "{"
                                  + "\"registryVersion\":\"" + Utils.getVersion() + "\","
                                  + "\"setupId\":" + SETUP_ID + ","
                                  + "\"trustStateCounter\":" + TRUST_STATE_COUNTER + ","
                                  + "\"lastTrustStateUpdate\":\"" + LAST_TRUST_STATE_UPDATE + "\","
                                  + "\"trustStateHash\":\"" + TRUST_STATE_HASH + "\","
                                  + "\"trustNetworkHash\":\"" + TRUST_NETWORK_HASH + "\","
                                  + "\"status\":\"" + STATUS + "\","
                                  + "\"coverageTypes\":\"" + COVERAGE_TYPES + "\","
                                  + "\"coverageAgents\":\"" + COVERAGE_AGENTS + "\","
                                  + "\"quotaAuthorities\":[],"
                                  + "\"currentSetting\":\"" + CURRENT_SETTING + "\","
                                  + "\"originalSetting\":\"" + ORIGINAL_SETTING + "\","
                                  + "\"agentCount\":" + AGENT_COUNT + ","
                                  + "\"accountCount\":" + ACCOUNT_COUNT + ","
                                  + "\"nanopubCount\":" + NANOPUB_COUNT + ","
                                  + "\"loadCounter\":" + LOAD_COUNTER + ","
                                  + "\"isTestInstance\":" + IS_TEST_INSTANCE + ","
                                  + "\"isLocalInstance\":false,"
                                  + "\"optionalLoadEnabled\":true,"
                                  + "\"trustCalculationEnabled\":true,"
                                  + "\"isReadOnly\":false"
                                  + "}";
            assertEquals(expectedJson, registryInfo.asJson());
            // An exact count of the nanopubs is a full collection scan, too costly for a
            // snapshot served on every status poll (issue #211).
            verify(mockNanopubsCollection, never()).countDocuments(any(ClientSession.class));
            verify(mockNanopubsCollection, never()).countDocuments();
        }
    }

    @Test
    void asJson() {
        ClientSession mockSession = mock(ClientSession.class);
        try (MockedStatic<RegistryDB> registry = mockStatic(RegistryDB.class)) {
            registry.when(() -> RegistryDB.getMaxValue(mockSession, Collection.NANOPUBS.toString(), "counter")).thenReturn(LOAD_COUNTER);
            registry.when(() -> RegistryDB.getValue(mockSession, Collection.SETTING.toString(), "current")).thenReturn(CURRENT_SETTING);
            registry.when(() -> RegistryDB.getValue(mockSession, Collection.SETTING.toString(), "original")).thenReturn(ORIGINAL_SETTING);

            MongoCollection mockServerInfoCollection = mock(MongoCollection.class);
            MongoCollection mockAgentsCollection = mock(MongoCollection.class);
            MongoCollection mockAccountsCollection = mock(MongoCollection.class);
            MongoCollection mockNanopubsCollection = mock(MongoCollection.class);

            registry.when(() -> RegistryDB.collection(Collection.SERVER_INFO.toString())).thenReturn(mockServerInfoCollection);
            registry.when(() -> RegistryDB.collection(Collection.AGENTS.toString())).thenReturn(mockAgentsCollection);
            registry.when(() -> RegistryDB.collection(Collection.ACCOUNTS.toString())).thenReturn(mockAccountsCollection);
            registry.when(() -> RegistryDB.collection(Collection.NANOPUBS.toString())).thenReturn(mockNanopubsCollection);

            java.util.List<org.bson.Document> serverInfoDocs = java.util.List.of(
                    new org.bson.Document("_id", "setupId").append("value", SETUP_ID),
                    new org.bson.Document("_id", "trustStateCounter").append("value", TRUST_STATE_COUNTER),
                    new org.bson.Document("_id", "lastTrustStateUpdate").append("value", LAST_TRUST_STATE_UPDATE),
                    new org.bson.Document("_id", "trustStateHash").append("value", TRUST_STATE_HASH),
                    new org.bson.Document("_id", "status").append("value", STATUS),
                    new org.bson.Document("_id", "coverageTypes").append("value", STALE_COVERAGE_TYPES),
                    new org.bson.Document("_id", "coverageAgents").append("value", STALE_COVERAGE_AGENTS),
                    new org.bson.Document("_id", "testInstance").append("value", IS_TEST_INSTANCE)
            );
            var mockFindIterable = mock(com.mongodb.client.FindIterable.class);
            when(mockServerInfoCollection.find(mockSession)).thenReturn(mockFindIterable);
            when(mockFindIterable.iterator()).thenAnswer(invocation -> {
                java.util.Iterator<org.bson.Document> it = serverInfoDocs.iterator();
                com.mongodb.client.MongoCursor<org.bson.Document> cursor = mock(com.mongodb.client.MongoCursor.class);
                when(cursor.hasNext()).thenAnswer(inv -> it.hasNext());
                when(cursor.next()).thenAnswer(inv -> it.next());
                return cursor;
            });
            when(mockFindIterable.spliterator()).thenAnswer(invocation -> serverInfoDocs.spliterator());

            when(mockAgentsCollection.countDocuments(mockSession)).thenReturn(AGENT_COUNT);
            when(mockAccountsCollection.countDocuments(mockSession)).thenReturn(ACCOUNT_COUNT);
            when(mockNanopubsCollection.estimatedDocumentCount()).thenReturn(NANOPUB_COUNT);

            RegistryInfo registryInfo = RegistryInfo.getLocal(mockSession);
            String expectedJson = "{"
                                  + "\"registryVersion\":\"" + Utils.getVersion() + "\","
                                  + "\"setupId\":" + SETUP_ID + ","
                                  + "\"trustStateCounter\":" + TRUST_STATE_COUNTER + ","
                                  + "\"lastTrustStateUpdate\":\"" + LAST_TRUST_STATE_UPDATE + "\","
                                  + "\"trustStateHash\":\"" + TRUST_STATE_HASH + "\","
                                  + "\"status\":\"" + STATUS + "\","
                                  + "\"coverageTypes\":\"" + COVERAGE_TYPES + "\","
                                  + "\"coverageAgents\":\"" + COVERAGE_AGENTS + "\","
                                  + "\"quotaAuthorities\":[],"
                                  + "\"currentSetting\":\"" + CURRENT_SETTING + "\","
                                  + "\"originalSetting\":\"" + ORIGINAL_SETTING + "\","
                                  + "\"agentCount\":" + AGENT_COUNT + ","
                                  + "\"accountCount\":" + ACCOUNT_COUNT + ","
                                  + "\"nanopubCount\":" + NANOPUB_COUNT + ","
                                  + "\"loadCounter\":" + LOAD_COUNTER + ","
                                  + "\"isTestInstance\":" + IS_TEST_INSTANCE + ","
                                  + "\"isLocalInstance\":false,"
                                  + "\"optionalLoadEnabled\":true,"
                                  + "\"trustCalculationEnabled\":true,"
                                  + "\"isReadOnly\":false"
                                  + "}";
            assertEquals(expectedJson, registryInfo.asJson());
        }
    }

    /**
     * A read-only registry serves what its registry file was built with, whatever the process
     * is configured with, and as it computes no quotas it applies no grants.
     */
    @Test
    void readOnlyReportsTheCoverageOfItsRegistryFile() {
        TestUtils.setupFakeEnv()
                .addVariable(ReadOnlyMode.ENV, "http://rete:7878/sparql")
                .addVariable("REGISTRY_COVERAGE_TYPES", COVERAGE_TYPES)
                .addVariable("REGISTRY_QUOTA_AUTHORITIES", "a".repeat(64)).build();
        CoverageFilter.init();
        AgentFilter.init();
        assertEquals(List.of("a".repeat(64)), AgentFilter.getQuotaAuthorities().stream().toList(), "the process has an authority configured");

        Map<String, Object> fromFile = Map.of("coverageTypes", "http://example.org/TypeC");
        assertEquals("http://example.org/TypeC", RegistryInfo.coverageTypes(fromFile));
        assertEquals("viaSetting", RegistryInfo.coverageAgents(fromFile), "the default when the file names none");
        assertEquals(List.of(), RegistryInfo.quotaAuthorities());
    }

}