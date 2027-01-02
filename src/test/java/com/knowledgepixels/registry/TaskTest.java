package com.knowledgepixels.registry;

import com.knowledgepixels.registry.db.IndexInitializer;
import com.knowledgepixels.registry.utils.FakeEnv;
import com.knowledgepixels.registry.utils.TestUtils;
import com.mongodb.MongoTimeoutException;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Sorts;
import org.bson.Document;
import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.nanopub.Nanopub;
import org.nanopub.NanopubCreator;
import net.trustyuri.TrustyUriUtils;
import org.nanopub.NanopubImpl;
import org.nanopub.NanopubUtils;
import org.nanopub.SimpleTimestampPattern;
import org.nanopub.extra.index.IndexUtils;
import org.nanopub.extra.security.KeyDeclaration;
import org.nanopub.extra.security.SignNanopub;
import org.nanopub.extra.security.SignatureAlgorithm;
import org.nanopub.extra.security.TransformContext;
import org.nanopub.extra.setting.IntroNanopub;
import org.nanopub.jelly.MaybeNanopub;
import org.nanopub.testsuite.NanopubTestSuite;
import org.nanopub.vocabulary.NPX;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;

import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static com.knowledgepixels.registry.RegistryDB.collection;
import static com.knowledgepixels.registry.RegistryDB.getValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mockStatic;

/**
 * Exercises the {@link Task} state machine against a real MongoDB.
 * <p>
 * Every task is driven directly through {@link Task#runTask}, with the database seeded
 * into the state that task expects, so each one can be checked in isolation: what it
 * writes, and which task it hands over to. Peer URLs are pinned to an empty list, which
 * makes {@code retrieveNanopubsFromPeers} return an empty stream — the tasks therefore
 * run their full logic without any network access.
 */
@Testcontainers
class TaskTest {

    /**
     * Shared across the class; each test gets a clean database because {@link #tearDown}
     * drops it and {@link #setUp} re-initialises the schema. A replica set, as in production,
     * so that the task runner's transactions are real.
     */
    @Container
    private static final MongoDBContainer mongoDBContainer = new MongoDBContainer("mongo:7.0.0").withReplicaSet();

    /**
     * Stands in for the artifact code of the setting nanopub in fixtures.
     */
    private static final String SETTING_ID = "RAsettingArtifactCode";

    /**
     * An agent introduction from the nanopub test suite: one declared RSA key, a
     * {@code foaf:name} and a creation timestamp — everything LOAD_DECLARATIONS reads.
     */
    private static final String INTRO_AC = "RATq2i1SMq-Ci6-1MAFALTELRRSL7xAsI4iQOC3cgMldE";

    /**
     * An index nanopub from the test suite, used as the agent intro collection that
     * {@code test-setting.trig} points at.
     */
    private static final String AGENT_INDEX_AC = "RApww43dy8UvCoEc8QKOaXhojCTgao3ZXX_d6V_jVBo6s";

    private FakeEnv fakeEnv;
    private ClientSession session;

    @BeforeEach
    void setUp() throws NoSuchFieldException, IllegalAccessException {
        // Set up fake environment - note that this must be done before RegistryDB.init() is called
        fakeEnv = TestUtils.setupFakeEnv();
        TestUtils.setupDBEnv(mongoDBContainer, "nanopubRegistry");
        TestUtils.clearStaticFields(RegistryDB.class, "mongoClient", "mongoDB");

        // Initialize RegistryDB
        RegistryDB.init();

        // Clear static fields in Task class - this must always be run after the RegistryDB is initialized
        TestUtils.clearStaticFields(Task.class, new HashMap<>() {{
            put("tasksCollection", collection(Collection.TASKS.toString()));
            // Otherwise a comparison of an earlier test would keep the next ones from looking.
            put("nextListComparisonAt", 0L);
        }});

        // No peers: every peer fetch yields an empty stream, keeping these tests off the network.
        TestUtils.clearStaticFields(Utils.class, Map.of("peerUrls", List.of()));
        // The setting is cached statically; drop any copy another test class loaded.
        TestUtils.clearStaticFields(Utils.class, "settingNp");
        CoverageFilter.init();
        AgentFilter.init();

        session = RegistryDB.getClient().startSession();
    }

    @AfterEach
    void tearDown() throws Exception {
        session.close();
        RegistryDB.getDB().drop();
        RegistryDB.getClient().close();
        TestUtils.clearStaticFields(AgentFilter.class, Map.of("enforceQuota", false));
        TestUtils.clearStaticFields(Utils.class, "settingNp", "peerUrls");
        TestUtils.cleanupDataDir();
        fakeEnv.reset();
    }

    // ---------------------------------------------------------------- helpers

    /**
     * Runs INIT_DB and LOAD_CONFIG, leaving the registry in the {@code launching} state
     * with a setupId and a trust state counter of 0.
     */
    private void bootstrap() throws Exception {
        Task.runTask(Task.INIT_DB, Task.INIT_DB.asDocument());
        Task.runTask(Task.LOAD_CONFIG, Task.LOAD_CONFIG.asDocument());
    }

    /**
     * Makes the registry's setting file available and points the environment at it.
     */
    private void useSettingFile() throws Exception {
        TestUtils.copyResourceToDataDir("setting.trig");
        fakeEnv.addVariable("REGISTRY_SETTING_FILE", TestUtils.getDataDir().resolve("setting.trig").toString()).build();
    }

    /**
     * Points the registry at the test fixture setting, whose agent intro collection is an
     * index nanopub from the test suite rather than the live one.
     */
    private void useTestSuiteSettingFile() throws Exception {
        Path settingFile = TestUtils.copyClasspathResourceToDataDir("test-setting.trig");
        fakeEnv.addVariable("REGISTRY_SETTING_FILE", settingFile.toString()).build();
    }

    /**
     * Stores a nanopub from the nanopub test suite in the local nanopub store, so the
     * loader resolves it locally instead of asking a peer for it.
     */
    private Nanopub seedTestSuiteNanopub(String artifactCode) throws Exception {
        Nanopub np = new NanopubImpl(
                NanopubTestSuite.getLatest().getByArtifactCode(artifactCode).getFirst().toFile());
        assertTrue(RegistryDB.loadNanopub(session, np),
                "the test suite nanopub is signed and accepted by the store");
        return np;
    }

    private void setStatus(ServerStatus status) {
        RegistryDB.setValue(session, Collection.SERVER_INFO.toString(), "status", status.toString());
    }

    private void seed(String collectionName, Document doc) {
        RegistryDB.insert(session, collectionName, doc);
    }

    private List<Document> all(String collectionName) {
        return collection(collectionName).find(session).into(new ArrayList<>());
    }

    private Document one(String collectionName, Document filter) {
        return collection(collectionName).find(session, filter).first();
    }

    /**
     * Empties the task queue so a test only sees what the task under test scheduled.
     */
    private void clearQueue() {
        collection(Collection.TASKS.toString()).deleteMany(session, new Document());
    }

    private List<String> queuedActions() {
        return all(Collection.TASKS.toString()).stream().map(d -> d.getString("action")).toList();
    }

    private Document queuedTask(Task task) {
        return one(Collection.TASKS.toString(), new Document("action", task.name()));
    }

    /**
     * Runs the task {@code predecessor} just queued, and removes it from the queue so that
     * {@link #queuedActions()} still reports only what the chain scheduled last.
     * <p>
     * Issue #128 split every task that cannot be transactional away from the writes it used
     * to make: the DDL and network half stays in the original task, the derived writes move
     * to a successor it schedules. Tests that assert on those writes have to run both halves.
     */
    private void runQueuedSuccessor(Task predecessor, Task successor) throws Exception {
        Document taskDoc = queuedTask(successor);
        assertNotNull(taskDoc, predecessor.name() + " schedules " + successor.name());
        collection(Collection.TASKS.toString()).deleteMany(session, new Document("action", successor.name()));
        Task.runTask(successor, taskDoc);
    }

    /**
     * Puts the registry in a state where a task operating on the {@code *_loading}
     * collections can run: indexes created, setting id available, queue empty.
     */
    private void prepareLoadingCollections() throws Exception {
        bootstrap();
        IndexInitializer.initLoadingCollections(session);
        RegistryDB.setValue(session, Collection.SETTING.toString(), "current", SETTING_ID);
        clearQueue();
    }

    /**
     * What the tasks of the trust calculation leave behind for the next one: the staged
     * accounts and agents, and the server info, each in a fixed order.
     */
    private Map<String, List<Document>> trustCalculationState() {
        Map<String, List<Document>> state = new HashMap<>();
        for (String name : List.of("accounts_loading", "agents_loading", Collection.SERVER_INFO.toString())) {
            state.put(name, collection(name).find(session).sort(Sorts.ascending("_id")).into(new ArrayList<>()));
        }
        return state;
    }

    /**
     * Runs a task, puts part of what it wrote back the way a run that failed part-way would
     * have left it, and runs it again. A task that does not run in a transaction is run again
     * on top of a failed run (issue #238), so the second run has to come to the same result as
     * the first, and must not queue the successor the first one queued already.
     */
    private void assertRunningAgainCompletesAPartialRun(Task task, Runnable undoPartOfTheRun) throws Exception {
        assertFalse(task.runAsTransaction(), "only a task without a transaction is run again on top of its own writes");
        clearQueue();
        Task.runTask(task, task.asDocument());
        Map<String, List<Document>> result = trustCalculationState();
        List<String> queued = queuedActions();
        assertEquals(1, queued.size());

        undoPartOfTheRun.run();
        Task.runTask(task, task.asDocument());

        assertEquals(result, trustCalculationState());
        assertEquals(queued, queuedActions(), "the successor is queued once");
    }

    private void setStatusOf(String collectionName, Document filter, EntryStatus status) {
        collection(collectionName).updateMany(session, filter,
                new Document("$set", new Document("status", status.getValue())));
    }

    // ------------------------------------------------------- INIT_DB / config

    @Test
    void initDB() throws Exception {
        Task.runTask(Task.INIT_DB, Task.INIT_DB.asDocument());

        assertEquals(ServerStatus.launching.toString(), getValue(session, Collection.SERVER_INFO.toString(), "status"));
        assertNotNull(RegistryDB.getValue(session, Collection.SERVER_INFO.toString(), "setupId"));
        assertNotNull(RegistryDB.getValue(session, Collection.SERVER_INFO.toString(), "testInstance"));
        assertEquals(1, RegistryDB.collection(Collection.TASKS.toString()).countDocuments(session));
        assertEquals(RegistryDB.collection(Collection.TASKS.toString()).find(session).first().getString("action"), Task.LOAD_CONFIG.asDocument().getString("action"));
    }

    @Test
    void initDBRefusesToReinitialiseAnExistingDatabase() throws Exception {
        Task.runTask(Task.INIT_DB, Task.INIT_DB.asDocument());

        // A second INIT_DB would mint a new setupId and invalidate every peer's tracking state.
        assertThrows(RuntimeException.class, () -> Task.runTask(Task.INIT_DB, Task.INIT_DB.asDocument()));
    }

    @Test
    void loadConfig() throws Exception {
        Task.runTask(Task.INIT_DB, Task.INIT_DB.asDocument());
        Task.runTask(Task.LOAD_CONFIG, Task.LOAD_CONFIG.asDocument());

        assertNull(RegistryDB.getValue(session, Collection.SERVER_INFO.toString(), "coverageTypes"));
        assertNull(RegistryDB.getValue(session, Collection.SERVER_INFO.toString(), "coverageAgents"));

        // The queue holds the LOAD_CONFIG that INIT_DB scheduled and the LOAD_SETTING that
        // LOAD_CONFIG scheduled. Both can carry the same not-before millisecond, so the queue
        // is checked by what is in it, not by its order.
        assertEquals(List.of(Task.LOAD_CONFIG.name(), Task.LOAD_SETTING.name()), queuedActions().stream().sorted().toList());
    }

    @Test
    void loadConfigRequiresTheLaunchingStatus() throws Exception {
        bootstrap();
        setStatus(ServerStatus.ready);

        assertThrows(IllegalTaskStatusException.class,
                () -> Task.runTask(Task.LOAD_CONFIG, Task.LOAD_CONFIG.asDocument()));
    }

    @Test
    void loadSetting() throws Exception {
        bootstrap();
        useSettingFile();

        Task.runTask(Task.LOAD_SETTING, Task.LOAD_SETTING.asDocument());

        assertNotNull(RegistryDB.getValue(session, Collection.SETTING.toString(), "original"));
        assertNotNull(RegistryDB.getValue(session, Collection.SETTING.toString(), "current"));

        assertNotNull(RegistryDB.getValue(session, Collection.SETTING.toString(), "bootstrap-services"));

        assertEquals(ServerStatus.coreLoading.toString(), getValue(session, Collection.SERVER_INFO.toString(), "status"));
        // LOAD_SETTING schedules both LOAD_FULL and INIT_COLLECTIONS with no delay;
        // relative order between them is not significant — LOAD_FULL's status guard
        // handles either execution order.
        List<String> actions = queuedActions();
        assertTrue(actions.contains(Task.LOAD_FULL.name()));
        assertTrue(actions.contains(Task.INIT_COLLECTIONS.name()));
    }

    @Test
    void loadSettingSkipsTheFullLoadWhenItIsDisabled() throws Exception {
        bootstrap();
        useSettingFile();
        fakeEnv.addVariable("REGISTRY_PERFORM_FULL_LOAD", "false").build();
        clearQueue();

        Task.runTask(Task.LOAD_SETTING, Task.LOAD_SETTING.asDocument());

        // A core-only registry serves the trust state without mirroring everyone's nanopubs.
        assertEquals(List.of(Task.INIT_COLLECTIONS.name()), queuedActions());
        assertEquals(ServerStatus.coreLoading.toString(), getValue(session, Collection.SERVER_INFO.toString(), "status"));
    }

    @Test
    void loadSettingRequiresTheLaunchingStatus() throws Exception {
        bootstrap();
        useSettingFile();
        setStatus(ServerStatus.updating);

        assertThrows(IllegalTaskStatusException.class,
                () -> Task.runTask(Task.LOAD_SETTING, Task.LOAD_SETTING.asDocument()));
    }

    // ------------------------------------------------------- INIT_COLLECTIONS

    @Test
    void initCollectionsRequiresALoadingStatus() throws Exception {
        bootstrap();
        setStatus(ServerStatus.ready);

        // INIT_COLLECTIONS rebuilds the *_loading collections from scratch; running it while
        // the registry is serving would discard a live trust state.
        assertThrows(IllegalTaskStatusException.class,
                () -> Task.runTask(Task.INIT_COLLECTIONS, Task.INIT_COLLECTIONS.asDocument()));
    }

    @Test
    void initCollectionsSeedsExplicitPubkeysWhenTrustCalculationIsDisabled() throws Exception {
        bootstrap();
        fakeEnv.addVariable("REGISTRY_ENABLE_TRUST_CALCULATION", "false")
                .addVariable("REGISTRY_COVERAGE_AGENTS", "viaSetting PK1:500 PK2:900").build();
        AgentFilter.init();
        setStatus(ServerStatus.coreLoading);
        clearQueue();

        Task.runTask(Task.INIT_COLLECTIONS, Task.INIT_COLLECTIONS.asDocument());
        runQueuedSuccessor(Task.INIT_COLLECTIONS, Task.SEED_TRUST_STATE);

        // With no trust network to walk there is nothing to expand: the explicitly
        // configured pubkeys become accounts directly and the cycle jumps to the end.
        assertEquals(2, all("accounts_loading").size());
        Document pk1 = one("accounts_loading", new Document("pubkey", "PK1"));
        assertEquals(EntryStatus.toLoad.getValue(), pk1.getString("status"));
        assertEquals(500, pk1.getInteger("quota"));
        assertEquals(0, pk1.getInteger("depth"));
        assertEquals(900, one("accounts_loading", new Document("pubkey", "PK2")).getInteger("quota"));
        assertTrue(all("trustPaths_loading").isEmpty(), "no root trust path is built");
        assertTrue(all("endorsements_loading").isEmpty(), "no endorsements are fetched");
        assertEquals(List.of(Task.FINALIZE_TRUST_STATE.name()), queuedActions());
    }

    @Test
    void initCollectionsDoesNotDuplicateExplicitPubkeysOnRerun() throws Exception {
        bootstrap();
        fakeEnv.addVariable("REGISTRY_ENABLE_TRUST_CALCULATION", "false")
                .addVariable("REGISTRY_COVERAGE_AGENTS", "PK1:500").build();
        AgentFilter.init();
        setStatus(ServerStatus.coreLoading);

        // INIT_COLLECTIONS runs once per update cycle, so seeding has to be idempotent.
        Task.runTask(Task.INIT_COLLECTIONS, Task.INIT_COLLECTIONS.asDocument());
        runQueuedSuccessor(Task.INIT_COLLECTIONS, Task.SEED_TRUST_STATE);
        Task.runTask(Task.INIT_COLLECTIONS, Task.INIT_COLLECTIONS.asDocument());
        runQueuedSuccessor(Task.INIT_COLLECTIONS, Task.SEED_TRUST_STATE);

        assertEquals(1, all("accounts_loading").size());
    }

    /**
     * Seeded as 'toLoad' on every cycle, explicit pubkeys were that again after every release,
     * and none was ever published (issue #241).
     */
    @Test
    void seedTrustStateKeepsWhatTheLoaderMadeOfExplicitPubkeysWhenTrustCalculationIsDisabled() throws Exception {
        bootstrap();
        fakeEnv.addVariable("REGISTRY_ENABLE_TRUST_CALCULATION", "false")
                .addVariable("REGISTRY_COVERAGE_AGENTS", "PK1:500 PK2:900 PK3:100").build();
        AgentFilter.init();
        seed(Collection.ACCOUNTS.toString(), new Document("agent", "").append("pubkey", "PK1")
                .append("status", EntryStatus.loaded.getValue()).append("depth", 0).append("quota", 500));
        // PK2 holds ten nanopubs, which was its quota until it was configured higher.
        seed(Collection.ACCOUNTS.toString(), new Document("agent", "").append("pubkey", "PK2")
                .append("status", EntryStatus.capped.getValue()).append("depth", 0).append("quota", 10));
        seed("lists", new Document("pubkey", "PK2").append("type", "$").append("maxPosition", 9L));
        setStatus(ServerStatus.updating);
        clearQueue();

        Task.runTask(Task.INIT_COLLECTIONS, Task.INIT_COLLECTIONS.asDocument());
        runQueuedSuccessor(Task.INIT_COLLECTIONS, Task.SEED_TRUST_STATE);

        assertEquals(EntryStatus.loaded.getValue(), one("accounts_loading", new Document("pubkey", "PK1")).getString("status"));
        Document pk2 = one("accounts_loading", new Document("pubkey", "PK2"));
        assertEquals(EntryStatus.capped.getValue(), pk2.getString("status"));
        assertEquals(900, pk2.getInteger("quota"));
        assertEquals(true, pk2.get(Task.RESUME_LOAD), "the rest of PK2 is to be loaded");
        assertEquals(EntryStatus.toLoad.getValue(), one("accounts_loading", new Document("pubkey", "PK3")).getString("status"));
        assertEquals(2, getValue(session, Collection.SERVER_INFO.toString(), "accountsNewlyToLoad"),
                "PK2 and PK3 are handed to the loader");
        assertEquals(List.of(Task.FINALIZE_TRUST_STATE.name()), queuedActions());
    }

    @Test
    void initCollectionsSeedsTheRootFromTheAgentIntroCollection() throws Exception {
        bootstrap();
        useTestSuiteSettingFile();
        RegistryDB.setValue(session, Collection.SETTING.toString(), "current", SETTING_ID);
        Nanopub agentIndex = seedTestSuiteNanopub(AGENT_INDEX_AC);
        setStatus(ServerStatus.coreLoading);
        clearQueue();

        Task.runTask(Task.INIT_COLLECTIONS, Task.INIT_COLLECTIONS.asDocument());
        runQueuedSuccessor(Task.INIT_COLLECTIONS, Task.SEED_TRUST_STATE);

        // The root of the trust network: the base agent, at depth 0, holding the full ratio.
        Document root = one("trustPaths_loading", new Document("_id", "$"));
        assertNotNull(root);
        assertEquals(1.0, root.getDouble("ratio"), 1e-12);
        assertEquals("extended", root.getString("type"));
        assertEquals(EntryStatus.visited.getValue(),
                one("accounts_loading", new Document("agent", "$")).getString("status"));

        // One endorsement per element of the intro collection, all waiting to be fetched.
        int elementCount = IndexUtils.castToIndex(agentIndex).getElements().size();
        assertTrue(elementCount > 0, "the test suite index has elements to endorse");
        List<Document> endorsements = all("endorsements_loading");
        assertEquals(elementCount, endorsements.size());
        for (Document e : endorsements) {
            assertEquals("$", e.getString("agent"));
            assertEquals(EntryStatus.toRetrieve.getValue(), e.getString("status"));
            assertEquals(SETTING_ID, e.getString("source"), "the endorsement is traced back to the setting");
            assertNotNull(e.getString("endorsedNanopub"));
        }

        Document next = queuedTask(Task.LOAD_DECLARATIONS);
        assertNotNull(next);
        assertEquals(1, next.getInteger("depth"), "the iteration starts one level below the root");
    }


    private Nanopub seededAgentIndex;

    /**
     * Prepares the run of SEED_TRUST_STATE that INIT_COLLECTIONS queues, and returns its task
     * document.
     */
    private Document queuedSeedTrustState() throws Exception {
        bootstrap();
        useTestSuiteSettingFile();
        RegistryDB.setValue(session, Collection.SETTING.toString(), "current", SETTING_ID);
        seededAgentIndex = seedTestSuiteNanopub(AGENT_INDEX_AC);
        setStatus(ServerStatus.coreLoading);
        clearQueue();
        Task.runTask(Task.INIT_COLLECTIONS, Task.INIT_COLLECTIONS.asDocument());
        Document seedTask = queuedTask(Task.SEED_TRUST_STATE);
        assertNotNull(seedTask);
        return seedTask;
    }

    private void assertSeededOnce() throws Exception {
        assertEquals(1, all("trustPaths_loading").size(), "one root trust path");
        assertEquals(1.0, one("trustPaths_loading", new Document("_id", "$")).getDouble("ratio"), 1e-12);
        assertEquals(1, all("accounts_loading").size(), "one root account");
        int elementCount = IndexUtils.castToIndex(seededAgentIndex).getElements().size();
        assertEquals(elementCount, all("endorsements_loading").size(), "one endorsement per element of the intro collection");
        assertEquals(List.of(Task.LOAD_DECLARATIONS.name()), queuedActions(), "and the next step queued once");
    }

    /**
     * SEED_TRUST_STATE's writes are not rolled back when it fails, and it is then run again
     * (issue #238). A run that fails after its last write, e.g. while the task is being
     * removed from the queue, leaves everything in place: the next run must not trip over it.
     */
    @Test
    void seedTrustStateCanBeRunAgainAfterItsWritesWereMade() throws Exception {
        Document seedTask = queuedSeedTrustState();

        Task.runTask(Task.SEED_TRUST_STATE, seedTask);
        Task.runTask(Task.SEED_TRUST_STATE, seedTask);

        assertSeededOnce();
    }

    /**
     * A run that fails after inserting the root trust path, its first write, used to leave a
     * task that failed on that same insert every time it was run again (issue #238).
     */
    @Test
    void seedTrustStateCompletesARunThatFailedAfterItsFirstWrite() throws Exception {
        Document seedTask = queuedSeedTrustState();
        seed("trustPaths_loading", new Document("_id", "$").append("sorthash", "")
                .append("agent", "$").append("pubkey", "$").append("depth", 0)
                .append("ratio", 1.0d).append("type", "extended"));

        Task.runTask(Task.SEED_TRUST_STATE, seedTask);

        assertSeededOnce();
    }

    // ------------------------------------------------------ LOAD_DECLARATIONS

    /**
     * Seeds an endorsement of the test suite's intro nanopub, as INIT_COLLECTIONS would.
     */
    private void seedIntroEndorsement(String endorsedArtifactCode, String source) {
        seed("endorsements_loading", new Document("agent", "$").append("pubkey", "$")
                .append("endorsedNanopub", endorsedArtifactCode).append("source", source)
                .append("status", EntryStatus.toRetrieve.getValue()));
    }

    @Test
    void loadDeclarationsTurnsAnIntroIntoATrustEdgeAndAccount() throws Exception {
        prepareLoadingCollections();
        Nanopub introNp = seedTestSuiteNanopub(INTRO_AC);
        seedIntroEndorsement(INTRO_AC, SETTING_ID);

        Task.runTask(Task.LOAD_DECLARATIONS, Task.LOAD_DECLARATIONS.asDocument().append("depth", 1));

        // Expectations are derived from the intro itself, so the test survives test suite
        // updates while still proving the task read the real declaration.
        IntroNanopub intro = new IntroNanopub(introNp);
        String expectedAgent = intro.getUser().stringValue();
        KeyDeclaration key = intro.getKeyDeclarations().iterator().next();
        String expectedPubkeyHash = Utils.getHash(key.getPublicKeyString());
        String expectedName = Utils.extractIntroName(intro);
        assertNotNull(expectedName, "the test suite intro declares a foaf:name");

        List<Document> edges = all("trustEdges");
        assertEquals(1, edges.size(), "one declared key means one trust edge");
        Document edge = edges.getFirst();
        assertEquals("$", edge.getString("fromAgent"));
        assertEquals("$", edge.getString("fromPubkey"));
        assertEquals(expectedAgent, edge.getString("toAgent"));
        assertEquals(expectedPubkeyHash, edge.getString("toPubkey"));
        assertEquals(SETTING_ID, edge.getString("source"));
        assertFalse(edge.getBoolean("invalidated"), "nothing has retracted this declaration");

        Document account = one("accounts_loading", new Document("agent", expectedAgent));
        assertNotNull(account);
        assertEquals(expectedPubkeyHash, account.getString("pubkey"));
        assertEquals(EntryStatus.seen.getValue(), account.getString("status"));
        assertEquals(1, account.getInteger("depth"));
        assertEquals(expectedName, account.getString("name"));
        assertEquals(introNp.getUri().stringValue(), account.getString("introNanopub"),
                "the authorizing intro is recorded alongside the name");
        assertNotNull(account.getDate("nameCreatedAt"), "the intro's creation time is kept for the name policy");

        assertEquals(EntryStatus.retrieved.getValue(),
                one("endorsements_loading", new Document("endorsedNanopub", INTRO_AC)).getString("status"));
        assertNotNull(queuedTask(Task.EXPAND_TRUST_PATHS));
    }

    @Test
    void loadDeclarationsKeepsOneAccountWhenTheSameIntroIsEndorsedTwice() throws Exception {
        prepareLoadingCollections();
        Nanopub introNp = seedTestSuiteNanopub(INTRO_AC);
        // Two endorsers vouch for the same intro; each is its own trust edge, but the
        // (agent, pubkey) account exists only once.
        seedIntroEndorsement(INTRO_AC, SETTING_ID);
        seedIntroEndorsement(INTRO_AC, "RAotherEndorsingNanopub");

        Task.runTask(Task.LOAD_DECLARATIONS, Task.LOAD_DECLARATIONS.asDocument().append("depth", 1));

        String agent = new IntroNanopub(introNp).getUser().stringValue();
        assertEquals(2, all("trustEdges").size());
        assertEquals(1, all("accounts_loading").stream()
                .filter(d -> agent.equals(d.getString("agent"))).count());
        // The second pass meets the very same introduction, which does not take precedence
        // over itself, so the recorded name is left as it was.
        assertEquals(Utils.extractIntroName(new IntroNanopub(introNp)),
                one("accounts_loading", new Document("agent", agent)).getString("name"));
    }

    private static final IRI INTRODUCED = SimpleValueFactory.getInstance().createIRI("http://example.org/introduced");

    private static KeyPair introducedKey;

    /**
     * Stores an introduction of {@link #INTRODUCED} that declares one and the same key each
     * time, with the given name (or none) and creation time.
     */
    private Nanopub storeIntro(String name, long createdAt) throws Exception {
        return storeIntro(name, creator -> creator.addTimestamp(new Date(createdAt)));
    }

    /**
     * Adds the creation time to an introduction that {@link #storeIntro(String, Timestamping)}
     * makes.
     */
    private interface Timestamping {
        void addTo(NanopubCreator creator) throws Exception;
    }

    /**
     * Stores an introduction of {@link #INTRODUCED} that declares one and the same key each
     * time, with the given name (or none), and its creation time written as given.
     */
    private Nanopub storeIntro(String name, Timestamping timestamping) throws Exception {
        if (introducedKey == null) {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            introducedKey = generator.generateKeyPair();
        }
        SimpleValueFactory vf = SimpleValueFactory.getInstance();
        NanopubCreator creator = new NanopubCreator("http://example.org/intro" + System.nanoTime() + "/");
        IRI keyDeclaration = vf.createIRI(creator.getNanopubUri() + "key");
        creator.addAssertionStatement(keyDeclaration, NPX.DECLARED_BY, INTRODUCED);
        creator.addAssertionStatement(keyDeclaration, NPX.HAS_ALGORITHM, vf.createLiteral("RSA"));
        creator.addAssertionStatement(keyDeclaration, NPX.HAS_PUBLIC_KEY,
                vf.createLiteral(Base64.getEncoder().encodeToString(introducedKey.getPublic().getEncoded())));
        if (name != null) {
            creator.addAssertionStatement(INTRODUCED, vf.createIRI("http://xmlns.com/foaf/0.1/name"), vf.createLiteral(name));
        }
        creator.addProvenanceStatement(vf.createIRI("http://www.w3.org/ns/prov#wasAttributedTo"), INTRODUCED);
        creator.addPubinfoStatement(vf.createIRI("http://purl.org/dc/terms/creator"), INTRODUCED);
        timestamping.addTo(creator);
        Nanopub intro = SignNanopub.signAndTransform(creator.finalizeNanopub(),
                new TransformContext(SignatureAlgorithm.RSA, introducedKey, INTRODUCED, false, false, false));
        assertTrue(RegistryDB.loadNanopub(session, intro));
        return intro;
    }

    /**
     * Runs LOAD_DECLARATIONS over the given introductions, endorsed in the given order, and
     * returns the account they declare.
     */
    private Document accountDeclaredBy(Nanopub... introsInOrder) throws Exception {
        for (String c : List.of("accounts_loading", "endorsements_loading", "trustEdges")) {
            collection(c).deleteMany(session, new Document());
        }
        clearQueue();
        for (Nanopub intro : introsInOrder) {
            seedIntroEndorsement(TrustyUriUtils.getArtifactCode(intro.getUri().stringValue()), SETTING_ID);
        }
        Task.runTask(Task.LOAD_DECLARATIONS, Task.LOAD_DECLARATIONS.asDocument().append("depth", 1));
        Document account = one("accounts_loading", new Document("agent", INTRODUCED.stringValue()));
        assertNotNull(account, "the introductions declare an account");
        return account;
    }

    private static void assertTakenFrom(Nanopub intro, String name, Document account) {
        assertEquals(intro.getUri().stringValue(), account.getString("introNanopub"));
        assertEquals(name, account.getString("name"));
        assertEquals(SimpleTimestampPattern.getCreationTime(intro).getTime(), account.getDate("nameCreatedAt"),
                "name, creation time and introduction come from the same one introduction");
    }

    /**
     * An account's name, name timestamp and introduction are published, so which of several
     * introductions they are taken from must not depend on the order the endorsements happen
     * to be processed in: that order is not fixed from one cycle to the next, and a choice
     * that flipped with it would publish a new trust state each time (issue #223).
     */
    @Test
    void loadDeclarationsTakesTheLaterIntroductionWhateverTheOrder() throws Exception {
        prepareLoadingCollections();
        Nanopub earlier = storeIntro("Earlier Name", 1_600_000_000_000L);
        Nanopub later = storeIntro("Later Name", 1_700_000_000_000L);

        assertTakenFrom(later, "Later Name", accountDeclaredBy(earlier, later));
        assertTakenFrom(later, "Later Name", accountDeclaredBy(later, earlier));
    }

    /**
     * The registry stores an introduction whose creation time is typed {@code xsd:dateTime}
     * but does not parse. Reading that time throws, and an endorsement of such an
     * introduction must not stop the trust calculation (issue #244): the introduction counts
     * as undated instead.
     */
    @Test
    void loadDeclarationsTakesAnIntroductionWithAMalformedTimestampAsUndated() throws Exception {
        prepareLoadingCollections();
        SimpleValueFactory vf = SimpleValueFactory.getInstance();
        Nanopub malformed;
        // nanopub-java refuses to sign a nanopublication with an ill-typed literal, but ones
        // signed before it did, or signed by other tools, exist, and the registry stores them.
        // Signing here is made to skip that check to get one.
        try (MockedStatic<NanopubUtils> utils = mockStatic(NanopubUtils.class, Mockito.CALLS_REAL_METHODS)) {
            utils.when(() -> NanopubUtils.getIllTypedLiteralStatements(any())).thenReturn(List.of());
            malformed = storeIntro("Malformed Name", creator -> creator.addPubinfoStatement(
                    vf.createIRI("http://purl.org/dc/terms/created"),
                    vf.createLiteral("the day before yesterday", vf.createIRI("http://www.w3.org/2001/XMLSchema#dateTime"))));
        }
        assertThrows(IllegalArgumentException.class, () -> SimpleTimestampPattern.getCreationTime(malformed),
                "the timestamp does not parse");

        Document account = accountDeclaredBy(malformed);
        assertEquals(malformed.getUri().stringValue(), account.getString("introNanopub"));
        assertEquals("Malformed Name", account.getString("name"));
        assertNull(account.get("nameCreatedAt"), "the introduction counts as undated");
        assertEquals(EntryStatus.retrieved.getValue(),
                one("endorsements_loading", new Document()).getString("status"),
                "the endorsement is processed like any other");

        // As undated, it ranks behind a dated introduction, whatever the order.
        Nanopub dated = storeIntro("Dated Name", 1_600_000_000_000L);
        assertTakenFrom(dated, "Dated Name", accountDeclaredBy(malformed, dated));
        assertTakenFrom(dated, "Dated Name", accountDeclaredBy(dated, malformed));
    }

    @Test
    void loadDeclarationsBreaksATieBetweenIntroductionsWhateverTheOrder() throws Exception {
        prepareLoadingCollections();
        // Created at the same time: the one with the smaller URI is taken.
        Nanopub one = storeIntro("One Name", 1_700_000_000_000L);
        Nanopub other = storeIntro("Other Name", 1_700_000_000_000L);
        boolean oneFirst = one.getUri().stringValue().compareTo(other.getUri().stringValue()) < 0;
        Nanopub expected = oneFirst ? one : other;
        String expectedName = oneFirst ? "One Name" : "Other Name";

        assertTakenFrom(expected, expectedName, accountDeclaredBy(one, other));
        assertTakenFrom(expected, expectedName, accountDeclaredBy(other, one));
    }

    @Test
    void loadDeclarationsPrefersAnIntroductionWithANameWhateverTheOrder() throws Exception {
        prepareLoadingCollections();
        Nanopub named = storeIntro("A Name", 1_600_000_000_000L);
        // Later, but it gives no name.
        Nanopub unnamed = storeIntro(null, 1_700_000_000_000L);

        assertTakenFrom(named, "A Name", accountDeclaredBy(named, unnamed));
        assertTakenFrom(named, "A Name", accountDeclaredBy(unnamed, named));
    }

    private static KeyPair newKey() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return generator.generateKeyPair();
    }

    private static String pubkeyHashOf(KeyPair key) {
        return Utils.getHash(Base64.getEncoder().encodeToString(key.getPublic().getEncoded()));
    }

    /**
     * Stores an introduction of the given agent that declares the given keys and is signed
     * with {@code signedWith}, which may or may not be one of them.
     */
    private Nanopub storeIntroOf(IRI agent, KeyPair signedWith, KeyPair... declared) throws Exception {
        SimpleValueFactory vf = SimpleValueFactory.getInstance();
        NanopubCreator creator = new NanopubCreator("http://example.org/intro" + System.nanoTime() + "/");
        for (int i = 0; i < declared.length; i++) {
            IRI keyDeclaration = vf.createIRI(creator.getNanopubUri() + "key" + i);
            creator.addAssertionStatement(keyDeclaration, NPX.DECLARED_BY, agent);
            creator.addAssertionStatement(keyDeclaration, NPX.HAS_ALGORITHM, vf.createLiteral("RSA"));
            creator.addAssertionStatement(keyDeclaration, NPX.HAS_PUBLIC_KEY,
                    vf.createLiteral(Base64.getEncoder().encodeToString(declared[i].getPublic().getEncoded())));
        }
        creator.addProvenanceStatement(vf.createIRI("http://www.w3.org/ns/prov#wasAttributedTo"), agent);
        creator.addPubinfoStatement(vf.createIRI("http://purl.org/dc/terms/creator"), agent);
        creator.addTimestamp(new Date(1_700_000_000_000L));
        Nanopub intro = SignNanopub.signAndTransform(creator.finalizeNanopub(),
                new TransformContext(SignatureAlgorithm.RSA, signedWith, agent, false, false, false));
        assertTrue(RegistryDB.loadNanopub(session, intro));
        return intro;
    }

    private void seedEndorsementOf(Nanopub intro, String source) {
        seedIntroEndorsement(TrustyUriUtils.getArtifactCode(intro.getUri().stringValue()), source);
    }

    private void runLoadDeclarations() throws Exception {
        Task.runTask(Task.LOAD_DECLARATIONS, Task.LOAD_DECLARATIONS.asDocument().append("depth", 1));
    }

    private boolean isMarkedAsSignedWithItsKey(IRI agent, KeyPair key) {
        Document account = one("accounts_loading",
                new Document("agent", agent.stringValue()).append("pubkey", pubkeyHashOf(key)));
        assertNotNull(account, "the introduction declares the account");
        return account.getBoolean(Task.INTRO_SIGNED_WITH_KEY, false);
    }

    /**
     * An introduction that declares a key and is signed with it can only come from the holder
     * of that key. LOAD_DECLARATIONS notes that on the account, for ASSIGN_PUBKEYS to decide
     * between several claimants of one key.
     */
    @Test
    void loadDeclarationsMarksAnAccountWhoseIntroductionIsSignedWithTheDeclaredKey() throws Exception {
        prepareLoadingCollections();
        KeyPair key = newKey();
        seedEndorsementOf(storeIntroOf(INTRODUCED, key, key), SETTING_ID);

        runLoadDeclarations();

        assertTrue(isMarkedAsSignedWithItsKey(INTRODUCED, key));
    }

    @Test
    void loadDeclarationsDoesNotMarkAnAccountWhoseIntroductionAnotherKeySigned() throws Exception {
        prepareLoadingCollections();
        KeyPair declared = newKey();
        seedEndorsementOf(storeIntroOf(INTRODUCED, newKey(), declared), SETTING_ID);

        runLoadDeclarations();

        assertFalse(isMarkedAsSignedWithItsKey(INTRODUCED, declared));
        // Nothing else about the account depends on it: such a key is declared as before.
        Document account = one("accounts_loading", new Document("agent", INTRODUCED.stringValue()));
        assertEquals(EntryStatus.seen.getValue(), account.getString("status"));
        assertEquals(1, all("trustEdges").size());
    }

    @Test
    void loadDeclarationsMarksOnlyTheKeyAnIntroductionOfSeveralKeysIsSignedWith() throws Exception {
        prepareLoadingCollections();
        KeyPair signing = newKey();
        KeyPair other = newKey();
        seedEndorsementOf(storeIntroOf(INTRODUCED, signing, signing, other), SETTING_ID);

        runLoadDeclarations();

        assertTrue(isMarkedAsSignedWithItsKey(INTRODUCED, signing));
        assertFalse(isMarkedAsSignedWithItsKey(INTRODUCED, other));
    }

    /**
     * One such introduction is enough, whichever of the account's introductions is met first
     * and whichever of them gives the account its name.
     */
    @Test
    void loadDeclarationsMarksAnAccountIfAnyOfItsIntroductionsIsSignedWithTheKeyWhateverTheOrder() throws Exception {
        prepareLoadingCollections();
        KeyPair key = newKey();
        Nanopub signedWithIt = storeIntroOf(INTRODUCED, key, key);
        Nanopub signedWithAnother = storeIntroOf(INTRODUCED, newKey(), key);

        for (List<Nanopub> order : List.of(List.of(signedWithIt, signedWithAnother), List.of(signedWithAnother, signedWithIt))) {
            for (String c : List.of("accounts_loading", "endorsements_loading", "trustEdges")) {
                collection(c).deleteMany(session, new Document());
            }
            clearQueue();
            // Endorsements are taken in no fixed order, so each is run by itself here.
            for (Nanopub intro : order) {
                seedEndorsementOf(intro, SETTING_ID);
                runLoadDeclarations();
                clearQueue();
            }
            assertTrue(isMarkedAsSignedWithItsKey(INTRODUCED, key), "order: " + order.indexOf(signedWithIt));
        }
    }

    /**
     * As for the account's trust paths, an endorsement that was retracted counts for nothing:
     * the introduction it named is not one the account is endorsed with.
     */
    @Test
    void loadDeclarationsDoesNotCountAnIntroductionReachedOverAnInvalidatedEdge() throws Exception {
        prepareLoadingCollections();
        KeyPair key = newKey();
        Nanopub intro = storeIntroOf(INTRODUCED, key, key);
        String retracted = "RAretractedEndorsement";
        seed("trustEdges", new Document("fromAgent", "$").append("fromPubkey", "$")
                .append("toAgent", INTRODUCED.stringValue()).append("toPubkey", pubkeyHashOf(key))
                .append("source", retracted).append("invalidated", true));
        seedEndorsementOf(intro, retracted);

        runLoadDeclarations();

        assertFalse(isMarkedAsSignedWithItsKey(INTRODUCED, key));
    }

    /**
     * The edges from the setting this registry was started with are followed even when they
     * are marked invalidated (issue #60), and count here as they do for the trust paths.
     */
    @Test
    void loadDeclarationsCountsAnIntroductionEndorsedByTheBootstrapSettingThoughInvalidated() throws Exception {
        prepareLoadingCollections();
        KeyPair key = newKey();
        Nanopub intro = storeIntroOf(INTRODUCED, key, key);
        seed("trustEdges", new Document("fromAgent", "$").append("fromPubkey", "$")
                .append("toAgent", INTRODUCED.stringValue()).append("toPubkey", pubkeyHashOf(key))
                .append("source", SETTING_ID).append("invalidated", true));
        seedEndorsementOf(intro, SETTING_ID);

        runLoadDeclarations();

        assertTrue(isMarkedAsSignedWithItsKey(INTRODUCED, key));
    }

    @Test
    void loadDeclarationsDiscardsEndorsementsOfNonIntroNanopubs() throws Exception {
        prepareLoadingCollections();
        // An index nanopub is a perfectly valid nanopub, but it declares no user, so it
        // cannot authorize anyone.
        seedTestSuiteNanopub(AGENT_INDEX_AC);
        seedIntroEndorsement(AGENT_INDEX_AC, SETTING_ID);

        Task.runTask(Task.LOAD_DECLARATIONS, Task.LOAD_DECLARATIONS.asDocument().append("depth", 1));

        assertEquals(EntryStatus.discarded.getValue(),
                one("endorsements_loading", new Document("endorsedNanopub", AGENT_INDEX_AC)).getString("status"));
        assertTrue(all("trustEdges").isEmpty());
        assertTrue(all("accounts_loading").isEmpty());
    }

    /**
     * An endorsement can name a nanopub that neither this registry nor any peer holds: one that
     * was never published, or not yet. Such an endorsement is passed over for this cycle, and
     * the ones after it are still resolved. If the task failed instead, it would be run again
     * right away and fail the same way, and the trust calculation would never finish.
     */
    @Test
    void loadDeclarationsDiscardsAnEndorsementOfANanopubNobodyServes() throws Exception {
        prepareLoadingCollections();
        String missingAc = "RA" + "x".repeat(43);
        seedIntroEndorsement(missingAc, SETTING_ID);
        seedTestSuiteNanopub(INTRO_AC);
        seedIntroEndorsement(INTRO_AC, SETTING_ID);

        try (MockedStatic<NanopubLoader> loader = mockStatic(NanopubLoader.class, Mockito.CALLS_REAL_METHODS)) {
            loader.when(() -> NanopubLoader.retrieveNanopubOnce(any(), Mockito.eq(missingAc)))
                    .thenThrow(new NanopubLoader.NanopubNotFoundException("Could not load nanopub: " + missingAc));

            Task.runTask(Task.LOAD_DECLARATIONS, Task.LOAD_DECLARATIONS.asDocument().append("depth", 1));
        }

        assertEquals(EntryStatus.discarded.getValue(),
                one("endorsements_loading", new Document("endorsedNanopub", missingAc)).getString("status"));
        assertEquals(EntryStatus.retrieved.getValue(),
                one("endorsements_loading", new Document("endorsedNanopub", INTRO_AC)).getString("status"),
                "the endorsement after it is resolved all the same");
        assertNotNull(queuedTask(Task.EXPAND_TRUST_PATHS), "and the cycle moves on");
    }

    /**
     * An endorsement names one nanopub by its artifact code. Should the lookup give another
     * one, however valid, it does not stand in for the one named: no trust edge is built on it.
     */
    @Test
    void loadDeclarationsDiscardsAnEndorsementResolvedToAnotherNanopub() throws Exception {
        prepareLoadingCollections();
        String endorsedAc = "RA" + "x".repeat(43);
        seedIntroEndorsement(endorsedAc, SETTING_ID);
        Nanopub otherIntro = new NanopubImpl(NanopubTestSuite.getLatest().getByArtifactCode(INTRO_AC).getFirst().toFile());

        try (MockedStatic<NanopubLoader> loader = mockStatic(NanopubLoader.class, Mockito.CALLS_REAL_METHODS)) {
            loader.when(() -> NanopubLoader.retrieveNanopubOnce(any(), Mockito.eq(endorsedAc))).thenReturn(otherIntro);

            Task.runTask(Task.LOAD_DECLARATIONS, Task.LOAD_DECLARATIONS.asDocument().append("depth", 1));
        }

        assertEquals(EntryStatus.discarded.getValue(),
                one("endorsements_loading", new Document("endorsedNanopub", endorsedAc)).getString("status"));
        assertTrue(all("trustEdges").isEmpty());
        assertTrue(all("accounts_loading").isEmpty());
        assertNotNull(queuedTask(Task.EXPAND_TRUST_PATHS), "and the cycle moves on");
    }

    /**
     * The trusty URI an endorsement names need not be that of a nanopub: a file's, say. No peer
     * is asked for it over and over, and the endorsement is passed over like any other that
     * cannot be resolved.
     */
    @Test
    void loadDeclarationsDiscardsAnEndorsementOfSomethingThatIsNoNanopub() throws Exception {
        prepareLoadingCollections();
        String fileAc = "FA" + "x".repeat(43);
        seedIntroEndorsement(fileAc, SETTING_ID);

        long start = System.currentTimeMillis();
        Task.runTask(Task.LOAD_DECLARATIONS, Task.LOAD_DECLARATIONS.asDocument().append("depth", 1));

        assertEquals(EntryStatus.discarded.getValue(),
                one("endorsements_loading", new Document("endorsedNanopub", fileAc)).getString("status"));
        assertTrue(System.currentTimeMillis() - start < 900, "without the retries meant for a nanopub that is on its way");
        assertNotNull(queuedTask(Task.EXPAND_TRUST_PATHS));
    }

    /**
     * A failing database is not a missing nanopub: the task fails, to be run again, and no
     * endorsement is discarded on the strength of it.
     */
    @Test
    void loadDeclarationsFailsWhenTheStoreCannotBeRead() throws Exception {
        prepareLoadingCollections();
        seedTestSuiteNanopub(INTRO_AC);
        seedIntroEndorsement(INTRO_AC, SETTING_ID);

        try (MockedStatic<NanopubLoader> loader = mockStatic(NanopubLoader.class, Mockito.CALLS_REAL_METHODS)) {
            loader.when(() -> NanopubLoader.retrieveNanopubOnce(any(), Mockito.eq(INTRO_AC)))
                    .thenThrow(new com.mongodb.MongoException("connection lost"));

            assertThrows(com.mongodb.MongoException.class,
                    () -> Task.runTask(Task.LOAD_DECLARATIONS, Task.LOAD_DECLARATIONS.asDocument().append("depth", 1)));
        }

        assertEquals(EntryStatus.toRetrieve.getValue(),
                one("endorsements_loading", new Document("endorsedNanopub", INTRO_AC)).getString("status"));
    }

    @Test
    void loadDeclarationsWithNothingToRetrieveMovesOnToExpansion() throws Exception {
        prepareLoadingCollections();

        Task.runTask(Task.LOAD_DECLARATIONS, Task.LOAD_DECLARATIONS.asDocument().append("depth", 3));

        Document next = queuedTask(Task.EXPAND_TRUST_PATHS);
        assertNotNull(next, "expansion is scheduled even when no declarations were pending");
        assertEquals(3, next.getInteger("depth"), "the depth is carried over unchanged");
    }

    // ----------------------------------------------------- EXPAND_TRUST_PATHS

    /**
     * Seeds the root account and trust path that INIT_COLLECTIONS would create.
     */
    private void seedRootTrustPath(double ratio) {
        seed("accounts_loading", new Document("agent", "$").append("pubkey", "$")
                .append("status", EntryStatus.visited.getValue()).append("depth", 0));
        seed("trustPaths_loading", new Document("_id", "$").append("sorthash", "")
                .append("agent", "$").append("pubkey", "$").append("depth", 0)
                .append("ratio", ratio).append("type", "extended"));
    }

    private void seedTrustEdge(String toAgent, String toPubkey, boolean invalidated) {
        seed("trustEdges", new Document("fromAgent", "$").append("fromPubkey", "$")
                .append("toAgent", toAgent).append("toPubkey", toPubkey)
                .append("source", "RAsourceNanopub").append("invalidated", invalidated));
    }

    @Test
    void expandTrustPathsSplitsRatioPerAgentThenPerKey() throws Exception {
        prepareLoadingCollections();
        seedRootTrustPath(1.0);
        // Agent B holds two keys, agent C one. The ratio is divided by agents first, then
        // by that agent's keys, so a multi-key agent gains no extra weight.
        seedTrustEdge("B", "Q1", false);
        seedTrustEdge("B", "Q2", false);
        seedTrustEdge("C", "R", false);

        Task.runTask(Task.EXPAND_TRUST_PATHS, Task.EXPAND_TRUST_PATHS.asDocument().append("depth", 1));

        assertEquals(0.225, one("trustPaths_loading", new Document("_id", "$ B|Q1")).getDouble("ratio"), 1e-12);
        assertEquals(0.225, one("trustPaths_loading", new Document("_id", "$ B|Q2")).getDouble("ratio"), 1e-12);
        assertEquals(0.45, one("trustPaths_loading", new Document("_id", "$ C|R")).getDouble("ratio"), 1e-12);

        // 90% was handed to the children; the parent keeps the remaining 10% and is no
        // longer extendable.
        Document root = one("trustPaths_loading", new Document("_id", "$"));
        assertEquals(0.1, root.getDouble("ratio"), 1e-12);
        assertEquals("primary", root.getString("type"));

        assertEquals(EntryStatus.expanded.getValue(),
                one("accounts_loading", new Document("agent", "$")).getString("status"));

        Document next = queuedTask(Task.LOAD_CORE);
        assertNotNull(next);
        assertEquals(1, next.getInteger("depth"));
        assertEquals(0, next.getInteger("load-count"));
    }

    @Test
    void expandTrustPathsIgnoresInvalidatedEdges() throws Exception {
        prepareLoadingCollections();
        seedRootTrustPath(1.0);
        seedTrustEdge("B", "Q", false);
        seedTrustEdge("C", "R", true);

        Task.runTask(Task.EXPAND_TRUST_PATHS, Task.EXPAND_TRUST_PATHS.asDocument().append("depth", 1));

        assertNotNull(one("trustPaths_loading", new Document("_id", "$ B|Q")));
        assertNull(one("trustPaths_loading", new Document("_id", "$ C|R")),
                "a retracted key declaration must not extend the trust network");
        // The invalidated edge is not counted when dividing, so B gets the full 90%.
        assertEquals(0.9, one("trustPaths_loading", new Document("_id", "$ B|Q")).getDouble("ratio"), 1e-12);
    }

    @Test
    void expandTrustPathsDefersAccountsWithoutATrustPathYet() throws Exception {
        prepareLoadingCollections();
        // Visited at depth 0 but no matching trust path: the account is pushed to the next
        // depth so a later iteration can pick it up, rather than being dropped.
        seed("accounts_loading", new Document("agent", "A").append("pubkey", "P")
                .append("status", EntryStatus.visited.getValue()).append("depth", 0));

        Task.runTask(Task.EXPAND_TRUST_PATHS, Task.EXPAND_TRUST_PATHS.asDocument().append("depth", 1));

        Document account = one("accounts_loading", new Document("agent", "A"));
        assertEquals(EntryStatus.visited.getValue(), account.getString("status"));
        assertEquals(1, account.getInteger("depth"));
    }


    /**
     * EXPAND_TRUST_PATHS's writes are not rolled back when it fails, and it is then run again
     * (issue #238). A run that fails after inserting some of an account's child paths used to
     * fail on the same inserts every time it was run again.
     */
    @Test
    void expandTrustPathsCompletesARunThatInsertedSomeChildPaths() throws Exception {
        prepareLoadingCollections();
        seedRootTrustPath(1.0);
        seedTrustEdge("B", "Q1", false);
        seedTrustEdge("B", "Q2", false);
        seedTrustEdge("C", "R", false);
        // What the failed run had inserted before it stopped:
        seed("trustPaths_loading", new Document("_id", "$ C|R").append("sorthash", "x")
                .append("agent", "C").append("pubkey", "R").append("depth", 1)
                .append("ratio", 0.45).append("type", "extended"));

        Task.runTask(Task.EXPAND_TRUST_PATHS, Task.EXPAND_TRUST_PATHS.asDocument().append("depth", 1));

        assertEquals(4, all("trustPaths_loading").size(), "the root and its three children, once each");
        assertEquals(0.225, one("trustPaths_loading", new Document("_id", "$ B|Q1")).getDouble("ratio"), 1e-12);
        assertEquals(0.225, one("trustPaths_loading", new Document("_id", "$ B|Q2")).getDouble("ratio"), 1e-12);
        assertEquals(0.45, one("trustPaths_loading", new Document("_id", "$ C|R")).getDouble("ratio"), 1e-12);
        assertEquals(0.1, one("trustPaths_loading", new Document("_id", "$")).getDouble("ratio"), 1e-12);
        assertEquals(EntryStatus.expanded.getValue(),
                one("accounts_loading", new Document("agent", "$")).getString("status"));
    }

    /**
     * A run that fails after marking an account's trust path as expanded, but before marking
     * the account, has handed out the path's ratio already. Running it again must not do that
     * a second time, nor expand another of the account's paths (issue #238).
     */
    @Test
    void expandTrustPathsDoesNotExpandAnAccountASecondTime() throws Exception {
        prepareLoadingCollections();
        // Account A|P was reached over two paths; only the one with the higher ratio is expanded.
        seed("accounts_loading", new Document("agent", "A").append("pubkey", "P")
                .append("status", EntryStatus.visited.getValue()).append("depth", 1));
        seedTrustPath("$ A|P", 1, 0.5, "extended");
        seedTrustPath("$ X|Y A|P", 1, 0.3, "extended");
        seed("trustEdges", new Document("fromAgent", "A").append("fromPubkey", "P")
                .append("toAgent", "D").append("toPubkey", "S")
                .append("source", "RAsourceNanopub").append("invalidated", false));
        Task.runTask(Task.EXPAND_TRUST_PATHS, Task.EXPAND_TRUST_PATHS.asDocument().append("depth", 2));
        assertEquals(0.45, one("trustPaths_loading", new Document("_id", "$ A|P D|S")).getDouble("ratio"), 1e-12);

        // As the failed run would have left it: the path is marked, the account is not, and
        // nothing is queued yet.
        collection("accounts_loading").updateOne(session, new Document("agent", "A"),
                new Document("$set", new Document("status", EntryStatus.visited.getValue())));
        clearQueue();

        Task.runTask(Task.EXPAND_TRUST_PATHS, Task.EXPAND_TRUST_PATHS.asDocument().append("depth", 2));

        Document expandedPath = one("trustPaths_loading", new Document("_id", "$ A|P"));
        assertEquals("primary", expandedPath.getString("type"));
        assertEquals(0.05, expandedPath.getDouble("ratio"), 1e-12, "the self share is taken once");
        assertEquals(0.45, one("trustPaths_loading", new Document("_id", "$ A|P D|S")).getDouble("ratio"), 1e-12);
        assertEquals("extended", one("trustPaths_loading", new Document("_id", "$ X|Y A|P")).getString("type"),
                "the account's other path is not expanded");
        assertNull(one("trustPaths_loading", new Document("_id", "$ X|Y A|P D|S")));
        Document account = one("accounts_loading", new Document("agent", "A"));
        assertEquals(EntryStatus.expanded.getValue(), account.getString("status"));
        assertEquals(1, account.getInteger("depth"), "and the account stays at its depth");
        assertEquals(List.of(Task.LOAD_CORE.name()), queuedActions());
    }

    /**
     * A run that fails after queuing its successor, e.g. while the task is being removed from
     * the queue, must not queue a second one when it is run again: the rest of the cycle would
     * run twice (issue #238).
     */
    @Test
    void expandTrustPathsQueuesItsSuccessorOnce() throws Exception {
        prepareLoadingCollections();
        seedRootTrustPath(1.0);
        seedTrustEdge("B", "Q", false);
        Document expandTask = Task.EXPAND_TRUST_PATHS.asDocument().append("depth", 1);

        Task.runTask(Task.EXPAND_TRUST_PATHS, expandTask);
        Task.runTask(Task.EXPAND_TRUST_PATHS, expandTask);

        assertEquals(List.of(Task.LOAD_CORE.name()), queuedActions());
        assertEquals(0.1, one("trustPaths_loading", new Document("_id", "$")).getDouble("ratio"), 1e-12);
        assertEquals(0.9, one("trustPaths_loading", new Document("_id", "$ B|Q")).getDouble("ratio"), 1e-12);
    }

    // ------------------------------------------------------------- LOAD_CORE

    @Test
    void loadCoreFinishesTheIterationWhenNoAccountsRemain() throws Exception {
        prepareLoadingCollections();

        Task.runTask(Task.LOAD_CORE, Task.LOAD_CORE.asDocument().append("depth", 2).append("load-count", 7));

        Document next = queuedTask(Task.FINISH_ITERATION);
        assertNotNull(next);
        assertEquals(2, next.getInteger("depth"));
        assertEquals(7, next.getInteger("load-count"), "the load count is carried into the decision");
    }

    @Test
    void loadCoreSkipsAccountsWithoutATrustPath() throws Exception {
        prepareLoadingCollections();
        seed("accounts_loading", new Document("agent", "A").append("pubkey", "P")
                .append("status", EntryStatus.seen.getValue()).append("depth", 1));

        Task.runTask(Task.LOAD_CORE, Task.LOAD_CORE.asDocument().append("depth", 1).append("load-count", 0));

        assertEquals(EntryStatus.skipped.getValue(),
                one("accounts_loading", new Document("agent", "A")).getString("status"));
        // A skipped account is not a load, so the count must not advance.
        assertEquals(0, queuedTask(Task.LOAD_CORE).getInteger("load-count"));
    }

    @Test
    void loadCoreSkipsNegligibleTrustButStillRecordsThePubkey() throws Exception {
        prepareLoadingCollections();
        seed("accounts_loading", new Document("agent", "A").append("pubkey", "P")
                .append("status", EntryStatus.seen.getValue()).append("depth", 1));
        seed("trustPaths_loading", new Document("_id", "$ A|P").append("sorthash", "x")
                .append("agent", "A").append("pubkey", "P").append("depth", 1)
                .append("ratio", 1e-12).append("type", "extended"));

        Task.runTask(Task.LOAD_CORE, Task.LOAD_CORE.asDocument().append("depth", 1).append("load-count", 0));

        assertEquals(EntryStatus.skipped.getValue(),
                one("accounts_loading", new Document("agent", "A")).getString("status"));
        // Below the ratio floor the core is not fetched, but the pubkey is remembered so
        // RUN_OPTIONAL_LOAD can still pick it up later.
        Document list = one("lists", new Document("pubkey", "P").append("type", NanopubLoader.INTRO_TYPE_HASH));
        assertNotNull(list);
        assertEquals(EntryStatus.encountered.getValue(), list.getString("status"));
        assertEquals(1, queuedTask(Task.LOAD_CORE).getInteger("load-count"));
    }

    @Test
    void loadCoreMarksAnAccountVisitedOnceItsCoreIsLoaded() throws Exception {
        prepareLoadingCollections();
        seed("accounts_loading", new Document("agent", "A").append("pubkey", "P")
                .append("status", EntryStatus.seen.getValue()).append("depth", 1));
        seed("trustPaths_loading", new Document("_id", "$ A|P").append("sorthash", "x")
                .append("agent", "A").append("pubkey", "P").append("depth", 1)
                .append("ratio", 0.5).append("type", "extended"));

        // With no peers the intro and endorsement streams are empty, so this exercises the
        // bookkeeping around the fetch rather than the fetch itself.
        Task.runTask(Task.LOAD_CORE, Task.LOAD_CORE.asDocument().append("depth", 1).append("load-count", 0));

        assertEquals(EntryStatus.visited.getValue(),
                one("accounts_loading", new Document("agent", "A")).getString("status"));
        assertEquals(EntryStatus.loaded.getValue(),
                one("lists", new Document("pubkey", "P").append("type", NanopubLoader.INTRO_TYPE_HASH)).getString("status"));
        assertEquals(EntryStatus.loaded.getValue(),
                one("lists", new Document("pubkey", "P").append("type", NanopubLoader.ENDORSE_TYPE_HASH)).getString("status"));
        // The full list is only marked as encountered here; LOAD_FULL loads it later.
        assertEquals(EntryStatus.encountered.getValue(),
                one("lists", new Document("pubkey", "P").append("type", "$")).getString("status"));
        assertEquals(1, queuedTask(Task.LOAD_CORE).getInteger("load-count"));
    }

    /**
     * The lists of a pubkey that were there before LOAD_CORE got to it are marked as loaded too:
     * the intro list of a pubkey that was only encountered so far, and an endorsement list that
     * got its entries from elsewhere. They used to keep their status, so that the nanopubs
     * published for the pubkey afterwards were stored without being put on its core lists.
     */
    @Test
    void loadCoreMarksListsLoadedThatWereThereBefore() throws Exception {
        prepareLoadingCollections();
        seed("lists", new Document("pubkey", "P").append("type", NanopubLoader.INTRO_TYPE_HASH)
                .append("status", EntryStatus.encountered.getValue()));
        seed("lists", new Document("pubkey", "P").append("type", NanopubLoader.ENDORSE_TYPE_HASH)
                .append("maxPosition", -1L));
        seed("accounts_loading", new Document("agent", "A").append("pubkey", "P")
                .append("status", EntryStatus.seen.getValue()).append("depth", 1));
        seed("trustPaths_loading", new Document("_id", "$ A|P").append("sorthash", "x")
                .append("agent", "A").append("pubkey", "P").append("depth", 1)
                .append("ratio", 0.5).append("type", "extended"));

        Task.runTask(Task.LOAD_CORE, Task.LOAD_CORE.asDocument().append("depth", 1).append("load-count", 0));

        assertEquals(EntryStatus.loaded.getValue(),
                one("lists", new Document("pubkey", "P").append("type", NanopubLoader.INTRO_TYPE_HASH)).getString("status"));
        Document endorseList = one("lists", new Document("pubkey", "P").append("type", NanopubLoader.ENDORSE_TYPE_HASH));
        assertEquals(EntryStatus.loaded.getValue(), endorseList.getString("status"));
        assertEquals(-1L, endorseList.getLong("maxPosition"));
    }

    private static final IRI ENDORSER = SimpleValueFactory.getInstance().createIRI("http://example.org/endorser");

    private static KeyPair endorserKey, otherKey;

    private static KeyPair endorserKey() throws Exception {
        if (endorserKey == null) {
            endorserKey = newRsaKey();
        }
        return endorserKey;
    }

    private static KeyPair otherKey() throws Exception {
        if (otherKey == null) {
            otherKey = newRsaKey();
        }
        return otherKey;
    }

    private static KeyPair newRsaKey() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return generator.generateKeyPair();
    }

    /**
     * An endorsement by {@link #ENDORSER} of the introduction {@link #INTRO_AC}, signed with the
     * given key.
     */
    private static Nanopub endorsementSignedWith(KeyPair key) throws Exception {
        SimpleValueFactory vf = SimpleValueFactory.getInstance();
        NanopubCreator creator = new NanopubCreator("http://example.org/endorsement" + System.nanoTime() + "/");
        creator.addAssertionStatement(ENDORSER, Utils.APPROVES_OF, vf.createIRI("https://w3id.org/np/" + INTRO_AC));
        creator.addProvenanceStatement(vf.createIRI("http://www.w3.org/ns/prov#wasAttributedTo"), ENDORSER);
        creator.addPubinfoStatement(vf.createIRI("http://purl.org/dc/terms/creator"), ENDORSER);
        creator.addTimestamp(new Date());
        return SignNanopub.signAndTransform(creator.finalizeNanopub(),
                new TransformContext(SignatureAlgorithm.RSA, key, ENDORSER, false, false, false));
    }

    /**
     * Stages the account of {@link #ENDORSER} with the pubkey of the given key at depth 1, with a
     * trust path, so that LOAD_CORE loads its core next. Returns the pubkey hash.
     */
    private String seedEndorserForLoadCore(KeyPair key) throws Exception {
        prepareLoadingCollections();
        String pubkeyHash = Utils.getHash(RegistryDB.getPubkey(endorsementSignedWith(key)));
        seed("accounts_loading", new Document("agent", ENDORSER.stringValue()).append("pubkey", pubkeyHash)
                .append("status", EntryStatus.seen.getValue()).append("depth", 1));
        seed("trustPaths_loading", new Document("_id", "$ " + ENDORSER + "|" + pubkeyHash).append("sorthash", "x")
                .append("agent", ENDORSER.stringValue()).append("pubkey", pubkeyHash).append("depth", 1)
                .append("ratio", 0.5).append("type", "extended"));
        return pubkeyHash;
    }

    private void runLoadCoreAtDepth1() throws Exception {
        Task.runTask(Task.LOAD_CORE, Task.LOAD_CORE.asDocument().append("depth", 1).append("load-count", 0));
    }

    /**
     * The endorsements LOAD_CORE staged, each as agent, pubkey, endorsed nanopub and source.
     */
    private List<List<String>> stagedEndorsements() {
        return all("endorsements_loading").stream()
                .map(d -> List.of(d.getString("agent"), d.getString("pubkey"),
                        d.getString("endorsedNanopub"), d.getString("source")))
                .toList();
    }

    private static List<String> endorsementOfTheIntro(String pubkeyHash, Nanopub endorsement) {
        return List.of(ENDORSER.stringValue(), pubkeyHash, INTRO_AC,
                TrustyUriUtils.getArtifactCode(endorsement.getUri().stringValue()));
    }

    /**
     * The endorsements of an account are read from this registry's own list of them, so a peer
     * that lacks one, being behind or stale, does not take it out of the cycle. The peer is asked
     * only for what comes after the end of that list (issue #265).
     */
    @Test
    void loadCoreKeepsTheEndorsementsAPeerLacks() throws Exception {
        String pubkeyHash = seedEndorserForLoadCore(endorserKey());
        Nanopub endorsement = endorsementSignedWith(endorserKey());
        assertTrue(RegistryDB.loadNanopub(session, endorsement, pubkeyHash, NanopubLoader.ENDORSE_TYPE));
        String checksums = RegistryDB.buildChecksumFallbacks(session, pubkeyHash, NanopubLoader.ENDORSE_TYPE_HASH);
        assertNotNull(checksums, "the endorsement is on this registry's list");

        try (MockedStatic<NanopubLoader> loader = mockStatic(NanopubLoader.class, Mockito.CALLS_REAL_METHODS)) {
            loader.when(() -> NanopubLoader.retrieveNanopubsFromPeers(Mockito.eq(NanopubLoader.ENDORSE_TYPE_HASH), Mockito.eq(pubkeyHash), any()))
                    .thenAnswer(i -> Stream.empty());

            runLoadCoreAtDepth1();

            assertEquals(List.of(endorsementOfTheIntro(pubkeyHash, endorsement)), stagedEndorsements());
            loader.verify(() -> NanopubLoader.retrieveNanopubsFromPeers(NanopubLoader.ENDORSE_TYPE_HASH, pubkeyHash, checksums));
        }
    }

    /**
     * Should the store have lost a nanopub that is on the endorsement list, it is fetched from
     * the peers by its id: the list fetch only asks for what comes after the end of the list,
     * and would not bring it again. If no peer has it either, the entry is passed over and the
     * cycle goes on.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void loadCoreFetchesAListedEndorsementTheStoreHasLost(boolean aPeerHasIt) throws Exception {
        String pubkeyHash = seedEndorserForLoadCore(endorserKey());
        Nanopub endorsement = endorsementSignedWith(endorserKey());
        assertTrue(RegistryDB.loadNanopub(session, endorsement, pubkeyHash, NanopubLoader.ENDORSE_TYPE));
        String ac = TrustyUriUtils.getArtifactCode(endorsement.getUri().stringValue());
        collection(Collection.NANOPUBS.toString()).deleteOne(session, new Document("_id", ac));

        try (MockedStatic<NanopubLoader> loader = mockStatic(NanopubLoader.class, Mockito.CALLS_REAL_METHODS)) {
            if (aPeerHasIt) {
                loader.when(() -> NanopubLoader.retrieveNanopub(any(), Mockito.eq(ac))).thenReturn(endorsement);
            } else {
                loader.when(() -> NanopubLoader.retrieveNanopub(any(), Mockito.eq(ac))).thenThrow(new RuntimeException("Could not load nanopub"));
            }

            runLoadCoreAtDepth1();
        }

        assertEquals(aPeerHasIt ? List.of(endorsementOfTheIntro(pubkeyHash, endorsement)) : List.of(), stagedEndorsements());
        assertEquals(EntryStatus.visited.getValue(),
                one("accounts_loading", new Document("agent", ENDORSER.stringValue())).getString("status"));
    }

    /**
     * A listed endorsement that the store has lost is looked up by its id. Should the lookup
     * give another nanopub, its endorsements are not taken for those of the listed one.
     */
    @Test
    void loadCoreSkipsAListedEndorsementResolvedToAnotherNanopub() throws Exception {
        String pubkeyHash = seedEndorserForLoadCore(endorserKey());
        Nanopub endorsement = endorsementSignedWith(endorserKey());
        assertTrue(RegistryDB.loadNanopub(session, endorsement, pubkeyHash, NanopubLoader.ENDORSE_TYPE));
        String ac = TrustyUriUtils.getArtifactCode(endorsement.getUri().stringValue());
        collection(Collection.NANOPUBS.toString()).deleteOne(session, new Document("_id", ac));
        Nanopub another = endorsementSignedWith(endorserKey());

        try (MockedStatic<NanopubLoader> loader = mockStatic(NanopubLoader.class, Mockito.CALLS_REAL_METHODS)) {
            loader.when(() -> NanopubLoader.retrieveNanopub(any(), Mockito.eq(ac))).thenReturn(another);

            runLoadCoreAtDepth1();
        }

        assertEquals(List.of(), stagedEndorsements());
        assertEquals(EntryStatus.visited.getValue(),
                one("accounts_loading", new Document("agent", ENDORSER.stringValue())).getString("status"));
    }

    /**
     * What a peer adds to an endorsement list is loaded into this registry's own list, and its
     * endorsements count in the same cycle.
     */
    @Test
    void loadCoreStagesTheEndorsementsAPeerAdds() throws Exception {
        String pubkeyHash = seedEndorserForLoadCore(endorserKey());
        Nanopub endorsement = endorsementSignedWith(endorserKey());

        try (MockedStatic<NanopubLoader> loader = mockStatic(NanopubLoader.class, Mockito.CALLS_REAL_METHODS)) {
            loader.when(() -> NanopubLoader.retrieveNanopubsFromPeers(Mockito.eq(NanopubLoader.ENDORSE_TYPE_HASH), Mockito.eq(pubkeyHash), any()))
                    .thenAnswer(i -> Stream.of(new MaybeNanopub(endorsement)));

            runLoadCoreAtDepth1();
        }

        assertEquals(List.of(endorsementOfTheIntro(pubkeyHash, endorsement)), stagedEndorsements());
        assertNotNull(one("listEntries", new Document("pubkey", pubkeyHash).append("type", NanopubLoader.ENDORSE_TYPE_HASH)
                .append("np", TrustyUriUtils.getArtifactCode(endorsement.getUri().stringValue()))));
    }

    /**
     * Only the endorsements of nanopubs this registry accepts count. A nanopub signed with
     * another key, served on the list of the account's pubkey, is refused by the store; its
     * endorsements used to be counted all the same (issue #265).
     */
    @Test
    void loadCoreIgnoresEndorsementsTheStoreRefuses() throws Exception {
        String pubkeyHash = seedEndorserForLoadCore(endorserKey());
        Nanopub foreign = endorsementSignedWith(otherKey());

        try (MockedStatic<NanopubLoader> loader = mockStatic(NanopubLoader.class, Mockito.CALLS_REAL_METHODS)) {
            loader.when(() -> NanopubLoader.retrieveNanopubsFromPeers(Mockito.eq(NanopubLoader.ENDORSE_TYPE_HASH), Mockito.eq(pubkeyHash), any()))
                    .thenAnswer(i -> Stream.of(new MaybeNanopub(foreign)));

            runLoadCoreAtDepth1();
        }

        assertEquals(List.of(), stagedEndorsements());
        assertEquals(EntryStatus.visited.getValue(),
                one("accounts_loading", new Document("agent", ENDORSER.stringValue())).getString("status"));
    }

    /**
     * An account reached over several paths of its depth is tested against the minimum ratio on
     * the best of them, the one EXPAND_TRUST_PATHS expands at the next depth, as in IDEBT's
     * frontier selection. It used to be tested on whichever path MongoDB returned first (issue
     * #124). The weak path has the smaller sorthash, so that neither the order of insertion nor
     * that of the index on the trust paths puts the strong one first.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void loadCoreTestsTheBestPathOfAnAccountAgainstTheMinimumRatio(boolean weakPathStoredFirst) throws Exception {
        prepareLoadingCollections();
        seed("accounts_loading", new Document("agent", "A").append("pubkey", "P")
                .append("status", EntryStatus.seen.getValue()).append("depth", 2));
        Document weakPath = new Document("_id", "$ X|1 A|P").append("sorthash", "a")
                .append("agent", "A").append("pubkey", "P").append("depth", 2)
                .append("ratio", 1e-12).append("type", "extended");
        Document strongPath = new Document("_id", "$ Y|1 A|P").append("sorthash", "b")
                .append("agent", "A").append("pubkey", "P").append("depth", 2)
                .append("ratio", 0.2).append("type", "extended");
        for (Document path : weakPathStoredFirst ? List.of(weakPath, strongPath) : List.of(strongPath, weakPath)) {
            seed("trustPaths_loading", path);
        }

        Task.runTask(Task.LOAD_CORE, Task.LOAD_CORE.asDocument().append("depth", 2).append("load-count", 0));

        assertEquals(EntryStatus.visited.getValue(),
                one("accounts_loading", new Document("agent", "A")).getString("status"));
    }

    /**
     * An account that LOAD_CORE skipped at one depth, for a path below the minimum ratio or for
     * having no path there, is considered again at a later depth that gives it a path. IDEBT's
     * frontier at a depth takes every account its paths of that depth reach that has not been
     * expanded. A skipped account used to stay skipped for good, even when it was reached later
     * over a path with more ratio, or over its first valid trust edge (issue #124).
     */
    @Test
    void aSkippedAccountIsConsideredAgainAtALaterDepthThatGivesItAPath() throws Exception {
        prepareLoadingCollections();
        // A, loaded at depth 1, endorses B, C and D. At depth 1, B was skipped for a weak path, C
        // for having no path (it was reached over an invalidated edge only), and D was expanded.
        seed("accounts_loading", new Document("agent", "A").append("pubkey", "P")
                .append("status", EntryStatus.visited.getValue()).append("depth", 1));
        seedTrustPath("$ A|P", 1, 0.5, "extended");
        seed("accounts_loading", new Document("agent", "B").append("pubkey", "Q")
                .append("status", EntryStatus.skipped.getValue()).append("depth", 1));
        seed("trustPaths_loading", new Document("_id", "$ X|1 B|Q").append("sorthash", "$ X|1 B|Q")
                .append("agent", "B").append("pubkey", "Q").append("depth", 1)
                .append("ratio", 1e-12).append("type", "extended"));
        seed("accounts_loading", new Document("agent", "C").append("pubkey", "R")
                .append("status", EntryStatus.skipped.getValue()).append("depth", 1));
        seed("accounts_loading", new Document("agent", "D").append("pubkey", "S")
                .append("status", EntryStatus.expanded.getValue()).append("depth", 1));
        for (String to : List.of("B|Q", "C|R", "D|S")) {
            seed("trustEdges", new Document("fromAgent", "A").append("fromPubkey", "P")
                    .append("toAgent", to.split("\\|")[0]).append("toPubkey", to.split("\\|")[1])
                    .append("source", "RAsourceNanopub").append("invalidated", false));
        }

        Task.runTask(Task.EXPAND_TRUST_PATHS, Task.EXPAND_TRUST_PATHS.asDocument().append("depth", 2));

        for (String agent : List.of("B", "C")) {
            Document account = one("accounts_loading", new Document("agent", agent));
            assertEquals(EntryStatus.seen.getValue(), account.getString("status"), agent);
            assertEquals(2, account.getInteger("depth"), agent);
        }
        Document expandedAccount = one("accounts_loading", new Document("agent", "D"));
        assertEquals(EntryStatus.expanded.getValue(), expandedAccount.getString("status"),
                "an account expanded already is not considered again");
        assertEquals(1, expandedAccount.getInteger("depth"));

        // LOAD_CORE at depth 2 then tests them on their new paths, which pass, and loads them.
        for (int i = 0; queuedTask(Task.LOAD_CORE) != null; i++) {
            assertTrue(i < 10, "LOAD_CORE comes to an end");
            runQueuedSuccessor(Task.EXPAND_TRUST_PATHS, Task.LOAD_CORE);
        }
        assertEquals(EntryStatus.visited.getValue(), one("accounts_loading", new Document("agent", "B")).getString("status"));
        assertEquals(EntryStatus.visited.getValue(), one("accounts_loading", new Document("agent", "C")).getString("status"));
        assertEquals(2, queuedTask(Task.FINISH_ITERATION).getInteger("load-count"));
    }

    // -------------------------------------------------------- FINISH_ITERATION

    @Test
    void finishIterationStopsWhenNothingWasLoaded() throws Exception {
        prepareLoadingCollections();

        Task.runTask(Task.FINISH_ITERATION, Task.FINISH_ITERATION.asDocument().append("depth", 3).append("load-count", 0));

        assertEquals(List.of(Task.CALCULATE_TRUST_SCORES.name()), queuedActions());
    }

    @Test
    void finishIterationStopsAtTheMaximumDepth() throws Exception {
        prepareLoadingCollections();

        // MAX_TRUST_PATH_DEPTH is 10; going deeper would keep the trust network expanding
        // indefinitely.
        Task.runTask(Task.FINISH_ITERATION, Task.FINISH_ITERATION.asDocument().append("depth", 10).append("load-count", 5));

        assertEquals(List.of(Task.CALCULATE_TRUST_SCORES.name()), queuedActions());
    }

    @Test
    void finishIterationProgressesToTheNextDepth() throws Exception {
        prepareLoadingCollections();

        Task.runTask(Task.FINISH_ITERATION, Task.FINISH_ITERATION.asDocument().append("depth", 2).append("load-count", 5));

        Document next = queuedTask(Task.LOAD_DECLARATIONS);
        assertNotNull(next);
        assertEquals(3, next.getInteger("depth"));
    }

    // ------------------------------------------------- CALCULATE_TRUST_SCORES

    private void seedExpandedAccount() {
        seed("accounts_loading", new Document("agent", "A").append("pubkey", "P")
                .append("status", EntryStatus.expanded.getValue()).append("depth", 1));
    }

    private void seedTrustPath(String id, int depth, double ratio) {
        seedTrustPath(id, depth, ratio, "primary");
    }

    private void seedTrustPath(String id, int depth, double ratio, String type) {
        seed("trustPaths_loading", new Document("_id", id).append("sorthash", id)
                .append("agent", "A").append("pubkey", "P").append("depth", depth)
                .append("ratio", ratio).append("type", type));
    }

    @Test
    void calculateTrustScoresSumsRatiosAndCountsIndependentPaths() throws Exception {
        prepareLoadingCollections();
        seedExpandedAccount();
        seedTrustPath("$ X|1 A|P", 2, 0.25);
        seedTrustPath("$ Y|1 A|P", 2, 0.5);

        Task.runTask(Task.CALCULATE_TRUST_SCORES, Task.CALCULATE_TRUST_SCORES.asDocument());

        Document account = one("accounts_loading", new Document("agent", "A"));
        assertEquals(EntryStatus.processed.getValue(), account.getString("status"));
        assertEquals(0.75, account.getDouble("ratio"), 1e-12);
        assertEquals(2, account.getInteger("pathCount"), "paths through different agents count separately");
        assertEquals(List.of(Task.AGGREGATE_AGENTS.name()), queuedActions());
    }

    @Test
    void calculateTrustScoresCountsOverlappingPathsOnce() throws Exception {
        prepareLoadingCollections();
        seedExpandedAccount();
        // Both paths run through X, so they are not independent endorsements.
        seedTrustPath("$ X|1 A|P", 2, 0.25);
        seedTrustPath("$ X|1 Y|2 A|P", 3, 0.25);

        Task.runTask(Task.CALCULATE_TRUST_SCORES, Task.CALCULATE_TRUST_SCORES.asDocument());

        Document account = one("accounts_loading", new Document("agent", "A"));
        assertEquals(0.5, account.getDouble("ratio"), 1e-12, "the ratio still accumulates over both paths");
        assertEquals(1, account.getInteger("pathCount"));
    }

    /**
     * A primary path has already been reduced to the self share when it was expanded; an
     * extended path never is, so the self share has to be applied when it is scored (issue #196).
     */
    @Test
    void calculateTrustScoresAppliesTheSelfShareToExtendedPaths() throws Exception {
        prepareLoadingCollections();
        seedExpandedAccount();
        seedTrustPath("$ X|1 A|P", 2, 0.05, "primary");
        seedTrustPath("$ Y|1 A|P", 2, 0.5, "extended");

        Task.runTask(Task.CALCULATE_TRUST_SCORES, Task.CALCULATE_TRUST_SCORES.asDocument());

        Document account = one("accounts_loading", new Document("agent", "A"));
        assertEquals(0.05 + 0.5 * Task.SELF_SHARE, account.getDouble("ratio"), 1e-12,
                "the extended path counts only its self share, the primary one its stored ratio");
        assertEquals(2, account.getInteger("pathCount"));
    }

    @Test
    void calculateTrustScoresCountsIndependentPathsInOrderOfEffectiveRatio() throws Exception {
        prepareLoadingCollections();
        seedExpandedAccount();
        // Effective ratios: primary 0.01, then 0.005 and 0.004 for the extended paths. Taken in
        // that order the primary path claims X and Y, and both extended paths overlap with it.
        // Ordered by stored ratio instead, the extended paths would come first and two of the
        // three would count as independent.
        seedTrustPath("$ X|1 Y|2 A|P", 3, 0.01, "primary");
        seedTrustPath("$ Z|1 Y|2 A|P", 3, 0.05, "extended");
        seedTrustPath("$ X|1 W|2 A|P", 3, 0.04, "extended");

        Task.runTask(Task.CALCULATE_TRUST_SCORES, Task.CALCULATE_TRUST_SCORES.asDocument());

        Document account = one("accounts_loading", new Document("agent", "A"));
        assertEquals(0.019, account.getDouble("ratio"), 1e-12);
        assertEquals(1, account.getInteger("pathCount"), "the primary path leads its depth group");
    }

    @Test
    void calculateTrustScoresDerivesQuotaFromTheRatio() throws Exception {
        prepareLoadingCollections();
        seedExpandedAccount();
        // 2^-15 of the global quota of 1_000_000_000 lands between the per-user bounds.
        seedTrustPath("$ X|1 A|P", 2, 0.000030517578125);

        Task.runTask(Task.CALCULATE_TRUST_SCORES, Task.CALCULATE_TRUST_SCORES.asDocument());

        assertEquals(30517, one("accounts_loading", new Document("agent", "A")).getInteger("quota"));
    }

    @Test
    void calculateTrustScoresClampsQuotaToTheMinimum() throws Exception {
        prepareLoadingCollections();
        seedExpandedAccount();
        seedTrustPath("$ X|1 A|P", 2, 1e-9);

        Task.runTask(Task.CALCULATE_TRUST_SCORES, Task.CALCULATE_TRUST_SCORES.asDocument());

        // Even a barely-trusted account is allowed a usable allowance.
        assertEquals(1000, one("accounts_loading", new Document("agent", "A")).getInteger("quota"));
    }

    @Test
    void calculateTrustScoresClampsQuotaToTheMaximum() throws Exception {
        prepareLoadingCollections();
        seedExpandedAccount();
        seedTrustPath("$ X|1 A|P", 2, 0.5);

        Task.runTask(Task.CALCULATE_TRUST_SCORES, Task.CALCULATE_TRUST_SCORES.asDocument());

        // No single account may claim an unbounded share of the registry.
        assertEquals(100000, one("accounts_loading", new Document("agent", "A")).getInteger("quota"));
    }

    /**
     * An explicit quota from REGISTRY_COVERAGE_AGENTS overrides the computed one in
     * AgentFilter, so it has to override it here too — otherwise the registry would publish
     * and display a quota other than the one it enforces.
     */
    @Test
    void calculateTrustScoresPrefersAnExplicitlyConfiguredQuota() throws Exception {
        prepareLoadingCollections();
        fakeEnv.addVariable("REGISTRY_COVERAGE_AGENTS", "viaSetting P:250000").build();
        AgentFilter.init();
        seedExpandedAccount();
        seedTrustPath("$ X|1 A|P", 2, 1e-9);

        Task.runTask(Task.CALCULATE_TRUST_SCORES, Task.CALCULATE_TRUST_SCORES.asDocument());

        assertEquals(250000, one("accounts_loading", new Document("agent", "A")).getInteger("quota"),
                "the configured quota wins over the ratio-derived one, bounds and all");
    }

    @Test
    void calculateTrustScoresCompletesARunThatFailedPartway() throws Exception {
        prepareLoadingCollections();
        seedExpandedAccount();
        seedTrustPath("$ X|1 A|P", 2, 0.25);
        seed("accounts_loading", new Document("agent", "B").append("pubkey", "Q")
                .append("status", EntryStatus.expanded.getValue()).append("depth", 1));
        seed("trustPaths_loading", new Document("_id", "$ Y|1 B|Q").append("sorthash", "$ Y|1 B|Q")
                .append("agent", "B").append("pubkey", "Q").append("depth", 2)
                .append("ratio", 0.5).append("type", "primary"));

        // The failed run got as far as account A.
        assertRunningAgainCompletesAPartialRun(Task.CALCULATE_TRUST_SCORES, () ->
                collection("accounts_loading").updateOne(session, new Document("agent", "B"), new Document()
                        .append("$set", new Document("status", EntryStatus.expanded.getValue()))
                        .append("$unset", new Document("ratio", "").append("pathCount", "").append("quota", ""))));
    }

    // ----------------------------------------------------- quota grants (#220)

    private static final IRI SOMEONE = SimpleValueFactory.getInstance().createIRI("http://example.org/someone");

    private static KeyPair authorityKey;

    /**
     * Publishes a grant of the given quota for the given account, signed with a key that is
     * then configured as this registry's one quota authority, and stores it the way the
     * loaders do: on the "$" list and the type lists of its pubkey.
     *
     * @return the pubkey hash of the authority
     */
    private String storeGrant(String agent, String pubkeyHash, int quota) throws Exception {
        if (authorityKey == null) {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            authorityKey = generator.generateKeyPair();
        }
        SimpleValueFactory vf = SimpleValueFactory.getInstance();
        NanopubCreator creator = new NanopubCreator("http://example.org/grant" + System.nanoTime() + "/");
        IRI subject = vf.createIRI(creator.getNanopubUri() + "grant");
        creator.addAssertionStatement(subject, QuotaGrant.FOR_AGENT, vf.createIRI(agent));
        creator.addAssertionStatement(subject, QuotaGrant.HAS_PUBLIC_KEY_HASH, vf.createLiteral(pubkeyHash));
        creator.addAssertionStatement(subject, QuotaGrant.HAS_QUOTA, vf.createLiteral(quota));
        creator.addProvenanceStatement(vf.createIRI("http://www.w3.org/ns/prov#wasAttributedTo"), SOMEONE);
        creator.addPubinfoStatement(vf.createIRI("http://purl.org/dc/terms/creator"), SOMEONE);
        creator.addPubinfoStatement(NPX.HAS_NANOPUB_TYPE, QuotaGrant.QUOTA_GRANT);
        creator.addTimestampNow();
        Nanopub grant = SignNanopub.signAndTransform(creator.finalizeNanopub(),
                new TransformContext(SignatureAlgorithm.RSA, authorityKey, SOMEONE, false, false, false));
        String authority = Utils.getHash(RegistryDB.getPubkey(grant));
        assertTrue(RegistryDB.loadNanopub(session, grant, authority, "$"));
        fakeEnv.addVariable("REGISTRY_QUOTA_AUTHORITIES", authority).build();
        AgentFilter.init();
        return authority;
    }

    /** The account the grant tests are about: a grant names an agent IRI and a pubkey hash. */
    private static final String GRANTEE_AGENT = "http://example.org/grantee";
    private static final String GRANTEE = "403d674304853131343af2fd56c48a808c8754d0a7aa32ffb35aa0960cdbd97b";

    /** An expanded account of the grantee with a negligible trust path. */
    private void seedExpandedGrantee() {
        seed("accounts_loading", new Document("agent", GRANTEE_AGENT).append("pubkey", GRANTEE)
                .append("status", EntryStatus.expanded.getValue()).append("depth", 1));
        seed("trustPaths_loading", new Document("_id", "$ X|1 " + GRANTEE_AGENT + "|" + GRANTEE).append("sorthash", "x")
                .append("agent", GRANTEE_AGENT).append("pubkey", GRANTEE).append("depth", 2)
                .append("ratio", 1e-9).append("type", "primary"));
    }

    @Test
    void calculateTrustScoresAppliesAGrantedQuota() throws Exception {
        prepareLoadingCollections();
        storeGrant(GRANTEE_AGENT, GRANTEE, 20000);
        seedExpandedGrantee();

        Task.runTask(Task.CALCULATE_TRUST_SCORES, Task.CALCULATE_TRUST_SCORES.asDocument());

        Document account = one("accounts_loading", new Document("agent", GRANTEE_AGENT));
        assertEquals(20000, account.getInteger("quota"), "the granted quota replaces the ratio-derived one");
    }

    @Test
    void calculateTrustScoresPrefersAnExplicitEntryOverAGrant() throws Exception {
        prepareLoadingCollections();
        fakeEnv.addVariable("REGISTRY_COVERAGE_AGENTS", "viaSetting " + GRANTEE + ":250000").build();
        storeGrant(GRANTEE_AGENT, GRANTEE, 20000);
        seedExpandedGrantee();

        Task.runTask(Task.CALCULATE_TRUST_SCORES, Task.CALCULATE_TRUST_SCORES.asDocument());

        Document account = one("accounts_loading", new Document("agent", GRANTEE_AGENT));
        assertEquals(250000, account.getInteger("quota"),
                "the operator's own configuration has the final say on their instance");
    }

    /**
     * A grant is for one account. Another agent declaring the same key does not come by the
     * quota that way.
     */
    @Test
    void calculateTrustScoresLeavesAGrantForAnotherAgentOfTheSameKeyAside() throws Exception {
        prepareLoadingCollections();
        storeGrant("http://example.org/someone-else", GRANTEE, 20000);
        seedExpandedGrantee();

        Task.runTask(Task.CALCULATE_TRUST_SCORES, Task.CALCULATE_TRUST_SCORES.asDocument());

        Document account = one("accounts_loading", new Document("agent", GRANTEE_AGENT));
        assertEquals(1000, account.getInteger("quota"), "the ratio-derived quota, here the minimum, stays");
    }

    /**
     * A grant sets a quota and approves nothing: an account the trust network does not reach
     * is not created by it, and neither is one for the authority that signed it.
     */
    @Test
    void aGrantCreatesNoAccount() throws Exception {
        prepareLoadingCollections();
        String authority = storeGrant(GRANTEE_AGENT, GRANTEE, 20000);

        Task.runTask(Task.CALCULATE_TRUST_SCORES, Task.CALCULATE_TRUST_SCORES.asDocument());
        clearQueue();
        Task.runTask(Task.DETERMINE_UPDATES, Task.DETERMINE_UPDATES.asDocument());

        assertNull(one("accounts_loading", new Document("pubkey", GRANTEE)));
        assertNull(one("accounts_loading", new Document("pubkey", authority)));
    }

    /**
     * Nor does a grant lift an account the trust network leaves contested or skipped: those
     * carry no quota, and a grant does not decide whose key it is.
     */
    @Test
    void aGrantLeavesAContestedOrSkippedAccountAsItIs() throws Exception {
        prepareLoadingCollections();
        seed("accounts_loading", new Document("agent", GRANTEE_AGENT).append("pubkey", GRANTEE)
                .append("status", EntryStatus.contested.getValue()));
        seed("accounts_loading", new Document("agent", "B").append("pubkey", GRANTEE)
                .append("status", EntryStatus.skipped.getValue()));
        storeGrant(GRANTEE_AGENT, GRANTEE, 20000);

        Task.runTask(Task.DETERMINE_UPDATES, Task.DETERMINE_UPDATES.asDocument());

        List<Document> accounts = collection("accounts_loading").find(session, new Document("pubkey", GRANTEE)).into(new ArrayList<>());
        assertEquals(2, accounts.size(), "no account is added next to them");
        assertEquals(EntryStatus.contested.getValue(), one("accounts_loading", new Document("agent", GRANTEE_AGENT)).getString("status"));
        assertEquals(EntryStatus.skipped.getValue(), one("accounts_loading", new Document("agent", "B")).getString("status"));
    }

    /**
     * An explicit entry is no different with the trust network on: it sets the quota of an
     * account the network reaches, and is honoured for publishing by {@link AgentFilter},
     * but it is not turned into an account without an agent.
     */
    @Test
    void determineUpdatesCreatesNoAccountForAnExplicitPubkey() throws Exception {
        prepareLoadingCollections();
        fakeEnv.addVariable("REGISTRY_COVERAGE_AGENTS", "viaSetting PK1:500").build();
        AgentFilter.init();

        Task.runTask(Task.DETERMINE_UPDATES, Task.DETERMINE_UPDATES.asDocument());

        assertNull(one("accounts_loading", new Document("pubkey", "PK1")));
    }

    @Test
    void seedTrustStateSeedsNoGrantedAccountWhenTrustCalculationIsDisabled() throws Exception {
        bootstrap();
        String authority = storeGrant(GRANTEE_AGENT, GRANTEE, 20000);
        fakeEnv.addVariable("REGISTRY_ENABLE_TRUST_CALCULATION", "false").build();
        setStatus(ServerStatus.coreLoading);
        clearQueue();

        Task.runTask(Task.INIT_COLLECTIONS, Task.INIT_COLLECTIONS.asDocument());
        runQueuedSuccessor(Task.INIT_COLLECTIONS, Task.SEED_TRUST_STATE);

        // Without a trust network there is no approved account for a grant to apply to.
        assertNull(one("accounts_loading", new Document("pubkey", GRANTEE)));
        assertNull(one("accounts_loading", new Document("pubkey", authority)));
        assertEquals(List.of(Task.FINALIZE_TRUST_STATE.name()), queuedActions());
    }

    // ------------------------------------------------------- AGGREGATE_AGENTS

    private void seedProcessedAccount(String agent, String pubkey, int pathCount, double ratio, String name) {
        seed("accounts_loading", new Document("agent", agent).append("pubkey", pubkey)
                .append("status", EntryStatus.processed.getValue())
                .append("pathCount", pathCount).append("ratio", ratio).append("name", name));
    }

    @Test
    void aggregateAgentsFoldsAllKeysOfAnAgentIntoOneRow() throws Exception {
        prepareLoadingCollections();
        seedProcessedAccount("A", "P1", 2, 0.25, "Alice");
        seedProcessedAccount("A", "P2", 4, 0.5, "Alice");

        Task.runTask(Task.AGGREGATE_AGENTS, Task.AGGREGATE_AGENTS.asDocument());

        Document agent = one("agents_loading", new Document("agent", "A"));
        assertNotNull(agent);
        assertEquals(2, agent.getInteger("accountCount"));
        assertEquals(3.0, agent.getDouble("avgPathCount"), 1e-12);
        assertEquals(0.75, agent.getDouble("totalRatio"), 1e-12);
        assertEquals(2, all("accounts_loading").stream()
                .filter(d -> EntryStatus.aggregated.getValue().equals(d.getString("status"))).count());
        assertEquals(List.of(Task.ASSIGN_PUBKEYS.name()), queuedActions());
    }

    @Test
    void aggregateAgentsTakesTheNameFromTheMostTrustedKey() throws Exception {
        prepareLoadingCollections();
        seedProcessedAccount("A", "P1", 1, 0.25, "Old Name");
        seedProcessedAccount("A", "P2", 1, 0.5, "Current Name");

        Task.runTask(Task.AGGREGATE_AGENTS, Task.AGGREGATE_AGENTS.asDocument());

        assertEquals("Current Name", one("agents_loading", new Document("agent", "A")).getString("name"));
    }

    @Test
    void aggregateAgentsBreaksNameTiesDeterministically() throws Exception {
        prepareLoadingCollections();
        // Equal trust: the lexicographic minimum keeps the choice stable across rebuilds.
        seedProcessedAccount("A", "P1", 1, 0.25, "Bob");
        seedProcessedAccount("A", "P2", 1, 0.25, "Alice");

        Task.runTask(Task.AGGREGATE_AGENTS, Task.AGGREGATE_AGENTS.asDocument());

        assertEquals("Alice", one("agents_loading", new Document("agent", "A")).getString("name"));
    }

    @Test
    void aggregateAgentsCompletesARunThatFailedPartway() throws Exception {
        prepareLoadingCollections();
        seedProcessedAccount("A", "P1", 2, 0.25, "Alice");
        seedProcessedAccount("A", "P2", 4, 0.5, "Alice");
        seedProcessedAccount("B", "Q", 1, 0.125, "Bob");

        assertRunningAgainCompletesAPartialRun(Task.AGGREGATE_AGENTS, () -> {
            // The failed run wrote both agents, marked one key of A, and stopped before it
            // marked the key of B.
            setStatusOf("accounts_loading", new Document("pubkey", "P2"), EntryStatus.processed);
            setStatusOf("accounts_loading", new Document("agent", "B"), EntryStatus.processed);
        });

        Document agent = one("agents_loading", new Document("agent", "A"));
        assertEquals(2, agent.getInteger("accountCount"), "the key the failed run marked counts as well");
        assertEquals(0.75, agent.getDouble("totalRatio"), 1e-12);
    }

    // --------------------------------------------------------- ASSIGN_PUBKEYS

    /**
     * Seeds an account as CALCULATE_TRUST_SCORES and AGGREGATE_AGENTS leave it, with the trust
     * path every account they score has: it was expanded along it.
     */
    private void seedAggregatedAccount(String agent, String pubkey) {
        seed("accounts_loading", new Document("agent", agent).append("pubkey", pubkey)
                .append("status", EntryStatus.aggregated.getValue()));
        seedTrustPathTo(agent, pubkey, 0.05, "primary");
    }

    private void seedTrustPathTo(String agent, String pubkey, double ratio, String type) {
        String id = "$ X|1 " + agent + "|" + pubkey;
        seed("trustPaths_loading", new Document("_id", id).append("sorthash", id)
                .append("agent", agent).append("pubkey", pubkey).append("depth", 2)
                .append("ratio", ratio).append("type", type));
    }

    @Test
    void assignPubkeysApprovesUniquelyClaimedKeys() throws Exception {
        prepareLoadingCollections();
        seedAggregatedAccount("A", "P");

        Task.runTask(Task.ASSIGN_PUBKEYS, Task.ASSIGN_PUBKEYS.asDocument());

        assertEquals(EntryStatus.approved.getValue(),
                one("accounts_loading", new Document("agent", "A")).getString("status"));
        assertEquals(List.of(Task.DETERMINE_UPDATES.name()), queuedActions());
    }

    @Test
    void assignPubkeysContestsKeysClaimedByMoreThanOneAgent() throws Exception {
        prepareLoadingCollections();
        // The same key declared by two agents cannot be attributed to either of them.
        seedAggregatedAccount("A", "P");
        seedAggregatedAccount("B", "P");

        Task.runTask(Task.ASSIGN_PUBKEYS, Task.ASSIGN_PUBKEYS.asDocument());

        for (Document d : all("accounts_loading")) {
            assertEquals(EntryStatus.contested.getValue(), d.getString("status"));
        }
    }

    @Test
    void assignPubkeysApprovesAKeyWhoseOtherClaimantNoTrustPathReaches() throws Exception {
        prepareLoadingCollections();
        // B declares A's key too, but no trust path reaches B, e.g. because B was reached over
        // an invalidated edge only: LOAD_CORE skipped it for having no path. As in IDEBT, where
        // only the agents a trust path reaches count (A_k), it does not contest the key (#256).
        seedAggregatedAccount("A", "P");
        seed("accounts_loading", new Document("agent", "B").append("pubkey", "P")
                .append("status", EntryStatus.skipped.getValue()).append("depth", 2));

        Task.runTask(Task.ASSIGN_PUBKEYS, Task.ASSIGN_PUBKEYS.asDocument());

        assertEquals(EntryStatus.approved.getValue(),
                one("accounts_loading", new Document("agent", "A")).getString("status"));
        assertEquals(EntryStatus.skipped.getValue(),
                one("accounts_loading", new Document("agent", "B")).getString("status"),
                "an account no trust path reaches keeps its status");
    }

    @Test
    void assignPubkeysContestsAKeyAlsoClaimedByAnAccountReachedBelowTheMinimumRatio() throws Exception {
        prepareLoadingCollections();
        // B's path is too weak for its core to be loaded, but it is a trust path, and IDEBT
        // counts every agent a trust path reaches with the key.
        seedAggregatedAccount("A", "P");
        seed("accounts_loading", new Document("agent", "B").append("pubkey", "P")
                .append("status", EntryStatus.skipped.getValue()).append("depth", 2));
        seedTrustPathTo("B", "P", 1e-12, "extended");

        Task.runTask(Task.ASSIGN_PUBKEYS, Task.ASSIGN_PUBKEYS.asDocument());

        for (Document d : all("accounts_loading")) {
            assertEquals(EntryStatus.contested.getValue(), d.getString("status"), d.getString("agent"));
        }
    }

    @Test
    void assignPubkeysContestsAKeyClaimedByTwoReachedAccountsAndLeavesAThirdWithoutAPath() throws Exception {
        prepareLoadingCollections();
        seedAggregatedAccount("A", "P");
        seedAggregatedAccount("B", "P");
        seed("accounts_loading", new Document("agent", "C").append("pubkey", "P")
                .append("status", EntryStatus.skipped.getValue()).append("depth", 2));

        Task.runTask(Task.ASSIGN_PUBKEYS, Task.ASSIGN_PUBKEYS.asDocument());

        assertEquals(EntryStatus.contested.getValue(), one("accounts_loading", new Document("agent", "A")).getString("status"));
        assertEquals(EntryStatus.contested.getValue(), one("accounts_loading", new Document("agent", "B")).getString("status"));
        assertEquals(EntryStatus.skipped.getValue(), one("accounts_loading", new Document("agent", "C")).getString("status"));
    }

    @Test
    void assignPubkeysCompletesARunThatFailedPartway() throws Exception {
        prepareLoadingCollections();
        for (String[] account : new String[][]{{"A", "P"}, {"B", "P"}, {"C", "R"}}) {
            seedAggregatedAccount(account[0], account[1]);
        }
        // D claims R without a path: the second run must not count it either.
        seed("accounts_loading", new Document("agent", "D").append("pubkey", "R")
                .append("status", EntryStatus.skipped.getValue()).append("depth", 2));

        assertRunningAgainCompletesAPartialRun(Task.ASSIGN_PUBKEYS, () -> {
            // The failed run marked one of the two accounts that claim P, and did not get to R.
            setStatusOf("accounts_loading", new Document("agent", "B"), EntryStatus.aggregated);
            setStatusOf("accounts_loading", new Document("agent", "C"), EntryStatus.aggregated);
        });

        assertEquals(EntryStatus.contested.getValue(), one("accounts_loading", new Document("agent", "B")).getString("status"));
        assertEquals(EntryStatus.approved.getValue(), one("accounts_loading", new Document("agent", "C")).getString("status"));
        assertEquals(EntryStatus.skipped.getValue(), one("accounts_loading", new Document("agent", "D")).getString("status"));
    }

    /**
     * Seeds an account as {@link #seedAggregatedAccount} does, with the mark LOAD_DECLARATIONS
     * leaves on an account whose introduction is signed with the key.
     */
    private void seedAggregatedKeyHolder(String agent, String pubkey) {
        seedAggregatedAccount(agent, pubkey);
        markAsKeyHolder(agent, pubkey);
    }

    private void markAsKeyHolder(String agent, String pubkey) {
        collection("accounts_loading").updateOne(session, new Document("agent", agent).append("pubkey", pubkey),
                new Document("$set", new Document(Task.INTRO_SIGNED_WITH_KEY, true)));
    }

    private String statusOf(String agent) {
        return one("accounts_loading", new Document("agent", agent)).getString("status");
    }

    /**
     * Declaring somebody else's key takes an introduction signed with any key; an
     * introduction signed with the key itself takes the key. So of several claimants, the
     * one that has such an introduction is the holder, and the others do not take the key
     * out of approval.
     */
    @Test
    void assignPubkeysApprovesTheOneClaimantWhoseIntroductionIsSignedWithTheKey() throws Exception {
        prepareLoadingCollections();
        for (List<String> seedingOrder : List.of(List.of("A", "B", "C"), List.of("C", "B", "A"))) {
            collection("accounts_loading").deleteMany(session, new Document());
            collection("trustPaths_loading").deleteMany(session, new Document());
            clearQueue();
            // Whichever of them the task picks first, the result is the same.
            for (String agent : seedingOrder) {
                if (agent.equals("A")) {
                    seedAggregatedKeyHolder("A", "P");
                } else {
                    seedAggregatedAccount(agent, "P");
                }
            }

            Task.runTask(Task.ASSIGN_PUBKEYS, Task.ASSIGN_PUBKEYS.asDocument());

            assertEquals(EntryStatus.approved.getValue(), statusOf("A"), "seeded as " + seedingOrder);
            assertEquals(EntryStatus.contested.getValue(), statusOf("B"), "seeded as " + seedingOrder);
            assertEquals(EntryStatus.contested.getValue(), statusOf("C"), "seeded as " + seedingOrder);
            assertEquals(List.of(Task.DETERMINE_UPDATES.name()), queuedActions());
        }
    }

    @Test
    void assignPubkeysContestsAKeyThatTwoClaimantsHaveAnIntroductionSignedWith() throws Exception {
        prepareLoadingCollections();
        // Both hold the key, so it is not one agent's, and the third does not change that.
        seedAggregatedKeyHolder("A", "P");
        seedAggregatedKeyHolder("B", "P");
        seedAggregatedAccount("C", "P");

        Task.runTask(Task.ASSIGN_PUBKEYS, Task.ASSIGN_PUBKEYS.asDocument());

        for (Document d : all("accounts_loading")) {
            assertEquals(EntryStatus.contested.getValue(), d.getString("status"), d.getString("agent"));
        }
    }

    @Test
    void assignPubkeysApprovesASingleClaimantWhateverItsIntroductionIsSignedWith() throws Exception {
        prepareLoadingCollections();
        // A key nobody else claims needs no introduction signed with it: one that can no
        // longer sign, or that never signed an introduction, stays approved.
        seedAggregatedAccount("A", "P");
        seedAggregatedKeyHolder("B", "R");

        Task.runTask(Task.ASSIGN_PUBKEYS, Task.ASSIGN_PUBKEYS.asDocument());

        assertEquals(EntryStatus.approved.getValue(), statusOf("A"));
        assertEquals(EntryStatus.approved.getValue(), statusOf("B"));
    }

    @Test
    void assignPubkeysDoesNotCountTheIntroductionOfAClaimantNoTrustPathReaches() throws Exception {
        prepareLoadingCollections();
        // C's introduction is signed with the key, but no trust path reaches C, so it takes no
        // part (issue #256): the key stays contested between the two that are reached.
        seedAggregatedAccount("A", "P");
        seedAggregatedAccount("B", "P");
        seed("accounts_loading", new Document("agent", "C").append("pubkey", "P")
                .append("status", EntryStatus.skipped.getValue()).append("depth", 2)
                .append(Task.INTRO_SIGNED_WITH_KEY, true));

        Task.runTask(Task.ASSIGN_PUBKEYS, Task.ASSIGN_PUBKEYS.asDocument());

        assertEquals(EntryStatus.contested.getValue(), statusOf("A"));
        assertEquals(EntryStatus.contested.getValue(), statusOf("B"));
        assertEquals(EntryStatus.skipped.getValue(), statusOf("C"));
    }

    /**
     * The key's holder is approved as it would be alone. One that LOAD_CORE skipped for a
     * path below the minimum ratio is not approved alone, and is not here: the key is its
     * own, so the other claim fails, and that is all.
     */
    @Test
    void assignPubkeysDoesNotApproveAHolderReachedBelowTheMinimumRatio() throws Exception {
        prepareLoadingCollections();
        seedAggregatedAccount("A", "P");
        seed("accounts_loading", new Document("agent", "B").append("pubkey", "P")
                .append("status", EntryStatus.skipped.getValue()).append("depth", 2)
                .append(Task.INTRO_SIGNED_WITH_KEY, true));
        seedTrustPathTo("B", "P", 1e-12, "extended");

        Task.runTask(Task.ASSIGN_PUBKEYS, Task.ASSIGN_PUBKEYS.asDocument());

        assertEquals(EntryStatus.contested.getValue(), statusOf("A"));
        assertEquals(EntryStatus.skipped.getValue(), statusOf("B"));
    }

    /**
     * The mark is for this task only. No account that goes live carries it, so what a
     * registry lists and publishes about an account is what it was before.
     */
    @Test
    void assignPubkeysTakesTheMarkOffEveryAccount() throws Exception {
        prepareLoadingCollections();
        seedAggregatedKeyHolder("A", "P");
        seedAggregatedAccount("B", "P");
        seedAggregatedKeyHolder("C", "R");
        seed("accounts_loading", new Document("agent", "D").append("pubkey", "S")
                .append("status", EntryStatus.skipped.getValue()).append("depth", 2)
                .append(Task.INTRO_SIGNED_WITH_KEY, true));

        Task.runTask(Task.ASSIGN_PUBKEYS, Task.ASSIGN_PUBKEYS.asDocument());

        for (Document d : all("accounts_loading")) {
            assertFalse(d.containsKey(Task.INTRO_SIGNED_WITH_KEY), d.getString("agent"));
        }
    }

    @Test
    void assignPubkeysCompletesARunThatFailedWhileDecidingBetweenClaimants() throws Exception {
        prepareLoadingCollections();
        seedAggregatedKeyHolder("A", "P");
        seedAggregatedAccount("B", "P");
        seedAggregatedAccount("C", "R");

        assertRunningAgainCompletesAPartialRun(Task.ASSIGN_PUBKEYS, () -> {
            // The failed run contested B and did not get to approving A, nor to R. A run that
            // fails has not taken the marks off yet.
            markAsKeyHolder("A", "P");
            setStatusOf("accounts_loading", new Document("agent", "A"), EntryStatus.aggregated);
            setStatusOf("accounts_loading", new Document("agent", "C"), EntryStatus.aggregated);
        });

        assertEquals(EntryStatus.approved.getValue(), statusOf("A"));
        assertEquals(EntryStatus.contested.getValue(), statusOf("B"));
        assertEquals(EntryStatus.approved.getValue(), statusOf("C"));
    }

    @Test
    void assignPubkeysLeavesADecidedKeyAsItIsInARunThatFollowsAFailedOne() throws Exception {
        prepareLoadingCollections();
        seedAggregatedKeyHolder("A", "P");
        seedAggregatedAccount("B", "P");
        seedAggregatedAccount("C", "R");

        assertRunningAgainCompletesAPartialRun(Task.ASSIGN_PUBKEYS, () -> {
            // The failed run decided P and did not get to R.
            markAsKeyHolder("A", "P");
            setStatusOf("accounts_loading", new Document("agent", "C"), EntryStatus.aggregated);
        });

        assertEquals(EntryStatus.approved.getValue(), statusOf("A"));
        assertEquals(EntryStatus.contested.getValue(), statusOf("B"));
    }

    // ------------------------------------------------------- DETERMINE_UPDATES

    @Test
    void determineUpdatesQueuesUnknownAccountsForLoading() throws Exception {
        prepareLoadingCollections();
        seed("accounts_loading", new Document("agent", "A").append("pubkey", "P")
                .append("status", EntryStatus.approved.getValue()));

        Task.runTask(Task.DETERMINE_UPDATES, Task.DETERMINE_UPDATES.asDocument());

        assertEquals(EntryStatus.toLoad.getValue(),
                one("accounts_loading", new Document("agent", "A")).getString("status"));
        assertEquals(1, newlyToLoad(), "the account is handed to the loader in this cycle");
        assertEquals(List.of(Task.FINALIZE_TRUST_STATE.name()), queuedActions());
    }

    private Object newlyToLoad() {
        return getValue(session, Collection.SERVER_INFO.toString(), "accountsNewlyToLoad");
    }

    /**
     * An account holds publication back only in the cycle that hands it to the loader. One
     * that was waiting before has had its cycle, whether it takes long or cannot be loaded.
     */
    @Test
    void determineUpdatesDoesNotCountAnAccountThatWasWaitingAlready() throws Exception {
        prepareLoadingCollections();
        seed("accounts_loading", new Document("agent", "A").append("pubkey", "P")
                .append("status", EntryStatus.approved.getValue()));
        seed(Collection.ACCOUNTS.toString(), new Document("agent", "A").append("pubkey", "P")
                .append("status", EntryStatus.toLoad.getValue()));

        Task.runTask(Task.DETERMINE_UPDATES, Task.DETERMINE_UPDATES.asDocument());

        assertEquals(EntryStatus.toLoad.getValue(),
                one("accounts_loading", new Document("agent", "A")).getString("status"));
        assertEquals(0, newlyToLoad());
    }

    /**
     * Under quota enforcement the loader passes over an approved account that the agent filter
     * does not cover. Staged as 'toLoad', the status of an account that is not servable yet,
     * it would be that again in every cycle, and a fresh registry would never publish its first
     * trust state (issue #242). Nor is it a reason to hold any other state back.
     */
    @Test
    void determineUpdatesStagesAnAccountTheLoaderPassesOverAsSkipped() throws Exception {
        prepareLoadingCollections();
        TestUtils.clearStaticFields(AgentFilter.class, Map.of("enforceQuota", true, "viaSetting", false));
        seed("accounts_loading", new Document("agent", "A").append("pubkey", "P")
                .append("status", EntryStatus.approved.getValue()).append("quota", 1000));

        Task.runTask(Task.DETERMINE_UPDATES, Task.DETERMINE_UPDATES.asDocument());

        assertEquals(EntryStatus.skipped.getValue(),
                one("accounts_loading", new Document("agent", "A")).getString("status"));
        assertEquals(0, newlyToLoad());
    }

    /**
     * LOAD_FULL attends to the synthetic root whatever the agent filter says, so it is staged
     * for loading as before.
     */
    @Test
    void determineUpdatesStagesTheRootForLoadingOnARegistryThatCoversOnlySomeAgents() throws Exception {
        prepareLoadingCollections();
        TestUtils.clearStaticFields(AgentFilter.class, Map.of("enforceQuota", true, "viaSetting", false));
        seed("accounts_loading", new Document("agent", "$").append("pubkey", "$")
                .append("status", EntryStatus.approved.getValue()));

        Task.runTask(Task.DETERMINE_UPDATES, Task.DETERMINE_UPDATES.asDocument());

        assertEquals(EntryStatus.toLoad.getValue(),
                one("accounts_loading", new Document("agent", "$")).getString("status"));
    }

    @Test
    void determineUpdatesLeavesAlreadyLoadedAccountsAlone() throws Exception {
        prepareLoadingCollections();
        seed("accounts_loading", new Document("agent", "A").append("pubkey", "P")
                .append("status", EntryStatus.approved.getValue()));
        seed(Collection.ACCOUNTS.toString(), new Document("agent", "A").append("pubkey", "P")
                .append("status", EntryStatus.loaded.getValue()));

        Task.runTask(Task.DETERMINE_UPDATES, Task.DETERMINE_UPDATES.asDocument());

        // Its nanopubs are already in the registry, so there is nothing to fetch.
        assertEquals(EntryStatus.loaded.getValue(),
                one("accounts_loading", new Document("agent", "A")).getString("status"));
        assertEquals(0, newlyToLoad());
    }

    /**
     * A capped account is loaded as far as its quota allows, which makes it servable. Staging
     * it as 'toLoad' would drop it out of the published trust state, since that status marks
     * an account that cannot be served yet.
     */
    @Test
    void determineUpdatesKeepsAStillFullAccountCapped() throws Exception {
        prepareLoadingCollections();
        seed("accounts_loading", new Document("agent", "A").append("pubkey", "P")
                .append("status", EntryStatus.approved.getValue()).append("quota", 10));
        seed(Collection.ACCOUNTS.toString(), new Document("agent", "A").append("pubkey", "P")
                .append("status", EntryStatus.capped.getValue()).append("quota", 10));
        // Ten nanopubs held against a quota of ten: no room.
        seed("lists", new Document("pubkey", "P").append("type", "$").append("maxPosition", 9L));

        Task.runTask(Task.DETERMINE_UPDATES, Task.DETERMINE_UPDATES.asDocument());

        Document staged = one("accounts_loading", new Document("agent", "A"));
        assertEquals(EntryStatus.capped.getValue(), staged.getString("status"));
        assertFalse(staged.containsKey(Task.RESUME_LOAD), "there is nothing more to load");
        assertEquals(0, newlyToLoad());
    }

    /**
     * A capped account whose quota has grown stays capped, and so in the published trust
     * state, while LOAD_FULL loads the rest. Staged as 'toLoad' it dropped out of that state
     * until it was loaded (issue #242).
     */
    @Test
    void determineUpdatesLetsACappedAccountResumeOnceItsQuotaGrows() throws Exception {
        prepareLoadingCollections();
        // This cycle computed a larger quota than the one the cap was applied under.
        seed("accounts_loading", new Document("agent", "A").append("pubkey", "P")
                .append("status", EntryStatus.approved.getValue()).append("quota", 50));
        seed(Collection.ACCOUNTS.toString(), new Document("agent", "A").append("pubkey", "P")
                .append("status", EntryStatus.capped.getValue()).append("quota", 10));
        seed("lists", new Document("pubkey", "P").append("type", "$").append("maxPosition", 9L));

        Task.runTask(Task.DETERMINE_UPDATES, Task.DETERMINE_UPDATES.asDocument());

        Document staged = one("accounts_loading", new Document("agent", "A"));
        assertEquals(EntryStatus.capped.getValue(), staged.getString("status"));
        assertEquals(true, staged.get(Task.RESUME_LOAD),
                "there is room again, so LOAD_FULL has to pick it up and load the rest");
        assertEquals(1, newlyToLoad(), "which makes it an account handed to the loader in this cycle");
    }

    @Test
    void determineUpdatesDoesNotCountAResumedAccountTwice() throws Exception {
        prepareLoadingCollections();
        seed("accounts_loading", new Document("agent", "A").append("pubkey", "P")
                .append("status", EntryStatus.approved.getValue()).append("quota", 50));
        // The previous cycle marked it, and LOAD_FULL has not got to it yet.
        seed(Collection.ACCOUNTS.toString(), new Document("agent", "A").append("pubkey", "P")
                .append("status", EntryStatus.capped.getValue()).append("quota", 50).append(Task.RESUME_LOAD, true));
        seed("lists", new Document("pubkey", "P").append("type", "$").append("maxPosition", 9L));

        Task.runTask(Task.DETERMINE_UPDATES, Task.DETERMINE_UPDATES.asDocument());

        assertEquals(true, one("accounts_loading", new Document("agent", "A")).get(Task.RESUME_LOAD));
        assertEquals(0, newlyToLoad());
    }

    @Test
    void determineUpdatesCompletesARunThatFailedPartway() throws Exception {
        prepareLoadingCollections();
        seed("accounts_loading", new Document("agent", "A").append("pubkey", "P")
                .append("status", EntryStatus.approved.getValue()));
        seed("accounts_loading", new Document("agent", "B").append("pubkey", "Q")
                .append("status", EntryStatus.approved.getValue()));

        assertRunningAgainCompletesAPartialRun(Task.DETERMINE_UPDATES, () -> {
            // The failed run staged A and stopped before B and before recording the count.
            setStatusOf("accounts_loading", new Document("agent", "B"), EntryStatus.approved);
            collection(Collection.SERVER_INFO.toString()).deleteOne(session, new Document("_id", "accountsNewlyToLoad"));
        });

        assertEquals(2, newlyToLoad(), "the account the failed run staged counts as well");
    }

    // --------------------------------------------------- FINALIZE_TRUST_STATE

    @Test
    void finalizeTrustStateRecordsTheTimeAndHandsOverToReleaseData() throws Exception {
        prepareLoadingCollections();
        seed("accounts_loading", new Document("agent", "A").append("pubkey", "P")
                .append("status", EntryStatus.approved.getValue()));
        seedTrustPath("$ A|P", 1, 0.5);

        Task.runTask(Task.FINALIZE_TRUST_STATE, Task.FINALIZE_TRUST_STATE.asDocument());

        assertNotNull(getValue(session, Collection.SERVER_INFO.toString(), "lastTrustStateUpdate"));
        Document next = queuedTask(Task.RELEASE_DATA);
        assertNotNull(next);
        // The hash is taken where the snapshot is written, from the data that is stored (#223).
        assertFalse(next.containsKey("newTrustStateHash"), "no hash is computed ahead of the release");
    }

    // ------------------------------------- RELEASE_DATA / PUBLISH_TRUST_STATE

    private static Document accountA() {
        return new Document("agent", "A").append("pubkey", "P")
                .append("status", EntryStatus.loaded.getValue()).append("depth", 1)
                .append("name", "Alice").append("pathCount", 2).append("ratio", 0.5).append("quota", 1000);
    }

    private static Document accountB(EntryStatus status) {
        return new Document("agent", "B").append("pubkey", "Q")
                .append("status", status.getValue()).append("depth", 1);
    }

    /**
     * Seeds a complete loading state ready to be published.
     */
    private void seedReleasableState() {
        seedReleasableState(accountA(), accountB(EntryStatus.toLoad));
    }

    /**
     * Seeds a complete loading state with the given accounts, as a trust cycle leaves it
     * behind. Can be called again after a release, for the cycle that follows.
     */
    private void seedReleasableState(Document... accounts) {
        IndexInitializer.initLoadingCollections(session);
        for (Document account : accounts) {
            seed("accounts_loading", account);
        }
        // The synthetic root is internal and must stay out of snapshots.
        seed("accounts_loading", new Document("agent", "$").append("pubkey", "$")
                .append("status", EntryStatus.approved.getValue()).append("depth", 0));
        seedTrustPath("$ A|P", 1, 0.5);
        seed("agents_loading", new Document("agent", "A").append("accountCount", 1)
                .append("avgPathCount", 2.0).append("totalRatio", 0.5));
        seed("endorsements_loading", new Document("agent", "A").append("pubkey", "P")
                .append("endorsedNanopub", "RAxyz").append("status", EntryStatus.retrieved.getValue()));
    }

    /**
     * Runs the end of a trust cycle on what is in the loading collections.
     */
    private void releaseAndPublish() throws Exception {
        Task.runTask(Task.RELEASE_DATA, Task.RELEASE_DATA.asDocument());
        runQueuedSuccessor(Task.RELEASE_DATA, Task.PUBLISH_TRUST_STATE);
    }

    private String publishedHash() {
        return (String) getValue(session, Collection.SERVER_INFO.toString(), "trustStateHash");
    }

    private Object publishedCounter() {
        return getValue(session, Collection.SERVER_INFO.toString(), "trustStateCounter");
    }

    @SuppressWarnings("unchecked")
    private List<Document> snapshotAccounts(String hash) {
        Document snapshot = one(Collection.TRUST_STATE_SNAPSHOTS.toString(), new Document("_id", hash));
        assertNotNull(snapshot, "there is a snapshot for the published hash");
        return (List<Document>) snapshot.get("accounts");
    }

    @Test
    void releaseDataPublishesTheLoadingCollectionsAndSnapshotsTheState() throws Exception {
        prepareLoadingCollections();
        // Without a full load there is no backlog to wait for, so the first cycle publishes
        // straight away rather than being held back as a bootstrap state (see the test below).
        fakeEnv.addVariable("REGISTRY_PERFORM_FULL_LOAD", "false").build();
        setStatus(ServerStatus.coreLoading);
        seedReleasableState();

        releaseAndPublish();

        // The *_loading collections become the live ones.
        assertEquals(3, all(Collection.ACCOUNTS.toString()).size());
        assertEquals(1, all(Collection.AGENTS.toString()).size());
        assertEquals(1, all("trustPaths").size());
        assertEquals(1, all("endorsements").size());
        assertFalse(RegistryDB.hasCollection("accounts_loading"));

        String hash = publishedHash();
        assertNotNull(hash);
        assertEquals(1L, publishedCounter());
        assertEquals(1, all("debug_trustPaths").size());

        Document snapshot = one(Collection.TRUST_STATE_SNAPSHOTS.toString(), new Document("_id", hash));
        assertNotNull(snapshot);
        @SuppressWarnings("unchecked")
        List<Document> snapshotAccounts = (List<Document>) snapshot.get("accounts");
        @SuppressWarnings("unchecked")
        List<Document> snapshotEdges = (List<Document>) snapshot.get("edges");
        assertEquals(1, snapshotAccounts.size(), "only servable accounts are published");
        assertEquals("P", snapshotAccounts.getFirst().getString("pubkey"));
        assertEquals("Alice", snapshotAccounts.getFirst().getString("name"));
        // The hash is that of the content stored under it, which is what makes it cover
        // everything that is published (#223).
        assertEquals(hash, RegistryDB.calculateTrustStateHash(snapshotAccounts, snapshotEdges));

        // The network hash is the trust paths alone, and travels with the snapshot.
        String networkHash = Utils.getHash("$ A|P (primary)\n");
        assertEquals(networkHash, getValue(session, Collection.SERVER_INFO.toString(), "trustNetworkHash"));
        assertEquals(networkHash, snapshot.getString("trustNetworkHash"));
        // So does the debug row, whose text lists those paths (#245).
        Document debugRow = all("debug_trustPaths").getFirst();
        assertEquals(hash, debugRow.getString("trustStateHash"), "the debug row names the trust state it belongs to");
        assertEquals(networkHash, debugRow.getString("trustNetworkHash"), "and the network its trust paths make up");

        // Core loading is finished, but the full backlog has not been fetched yet.
        assertEquals(ServerStatus.coreReady.toString(), getValue(session, Collection.SERVER_INFO.toString(), "status"));
        assertNotNull(queuedTask(Task.UPDATE));
    }

    @Test
    void releaseDataSkipsTheSnapshotWhenTheTrustStateIsUnchanged() throws Exception {
        prepareLoadingCollections();
        fakeEnv.addVariable("REGISTRY_PERFORM_FULL_LOAD", "false").build();
        setStatus(ServerStatus.updating);
        seedReleasableState();
        releaseAndPublish();
        String hash = publishedHash();

        // The next cycle computes the very same state.
        setStatus(ServerStatus.updating);
        seedReleasableState();
        releaseAndPublish();

        // Consumers poll the hash; re-emitting an identical state would churn their caches.
        assertEquals(hash, publishedHash());
        assertEquals(1L, publishedCounter());
        assertEquals(1, all(Collection.TRUST_STATE_SNAPSHOTS.toString()).size());
        // The collections are still published, and an updating registry returns to ready.
        assertEquals(3, all(Collection.ACCOUNTS.toString()).size());
        assertEquals(ServerStatus.ready.toString(), getValue(session, Collection.SERVER_INFO.toString(), "status"));
    }

    @Test
    void releaseDataHoldsBackTheBootstrapTrustState() throws Exception {
        prepareLoadingCollections();
        setStatus(ServerStatus.coreLoading);
        seedReleasableState();

        releaseAndPublish();

        // Nothing has ever been published and an account is still waiting for the initial full
        // load, so the computed state is the near-empty bootstrap one: publishing it would hand
        // consumers a trust state containing essentially nobody (issue #119). The collections are
        // still promoted; only the hash, counter and snapshot are held back until a later cycle
        // finds the load complete.
        assertEquals(3, all(Collection.ACCOUNTS.toString()).size());
        assertNull(publishedHash());
        assertEquals(0L, publishedCounter());
        assertTrue(all(Collection.TRUST_STATE_SNAPSHOTS.toString()).isEmpty());
        // The network is known all the same, and comparable with other registries.
        assertEquals(Utils.getHash("$ A|P (primary)\n"), getValue(session, Collection.SERVER_INFO.toString(), "trustNetworkHash"));
    }

    /**
     * A change to what is published without any change to the trust paths: a quota set by a
     * grant or by the operator, or ratios moved by a change to the scoring. The latter left a
     * registry serving a snapshot that disagreed with its own accounts in 80 ratios and 53
     * quotas, because the hash was computed from the paths and had not moved (issue #223).
     */
    @Test
    void aChangedQuotaOrRatioIsPublishedThoughNoTrustPathChanged() throws Exception {
        prepareLoadingCollections();
        fakeEnv.addVariable("REGISTRY_PERFORM_FULL_LOAD", "false").build();
        seedReleasableState();
        releaseAndPublish();
        String before = publishedHash();
        Object networkBefore = getValue(session, Collection.SERVER_INFO.toString(), "trustNetworkHash");

        seedReleasableState(accountA().append("quota", 20000), accountB(EntryStatus.toLoad));
        releaseAndPublish();
        String withQuota = publishedHash();
        assertFalse(before.equals(withQuota), "a changed quota is a new trust state");
        assertEquals(2L, publishedCounter());
        assertEquals(20000, snapshotAccounts(withQuota).getFirst().getInteger("quota"));

        seedReleasableState(accountA().append("quota", 20000).append("ratio", 0.4), accountB(EntryStatus.toLoad));
        releaseAndPublish();
        assertFalse(withQuota.equals(publishedHash()), "a changed ratio is a new trust state");
        assertEquals(3L, publishedCounter());

        assertEquals(networkBefore, getValue(session, Collection.SERVER_INFO.toString(), "trustNetworkHash"),
                "the network is the same network throughout");
    }

    /**
     * An account enters the published state when it becomes loaded, and that has to be a
     * change of the state, or it would be left out of it indefinitely (issue #119).
     */
    @Test
    void anAccountBecomingLoadedIsPublished() throws Exception {
        prepareLoadingCollections();
        fakeEnv.addVariable("REGISTRY_PERFORM_FULL_LOAD", "false").build();
        seedReleasableState(accountA(), accountB(EntryStatus.toLoad));
        releaseAndPublish();
        String before = publishedHash();
        assertEquals(1, snapshotAccounts(before).size());

        seedReleasableState(accountA(), accountB(EntryStatus.loaded));
        releaseAndPublish();

        assertFalse(before.equals(publishedHash()));
        assertEquals(2, snapshotAccounts(publishedHash()).size());
    }

    /**
     * Reaching a quota changes an account's published status without touching a trust path.
     */
    @Test
    void anAccountReachingItsQuotaIsPublished() throws Exception {
        prepareLoadingCollections();
        fakeEnv.addVariable("REGISTRY_PERFORM_FULL_LOAD", "false").build();
        seedReleasableState();
        releaseAndPublish();
        String before = publishedHash();

        seedReleasableState(accountA().append("status", EntryStatus.capped.getValue()), accountB(EntryStatus.toLoad));
        releaseAndPublish();

        assertFalse(before.equals(publishedHash()));
        assertEquals(EntryStatus.capped.getValue(), snapshotAccounts(publishedHash()).getFirst().getString("status"));
    }

    /**
     * RELEASE_DATA is not transactional, and an interrupted run of it queues its successor a
     * second time. The second run finds the state it computes already recorded.
     */
    @Test
    void publishingTheSameStateTwiceCountsItOnce() throws Exception {
        prepareLoadingCollections();
        fakeEnv.addVariable("REGISTRY_PERFORM_FULL_LOAD", "false").build();
        seedReleasableState();
        releaseAndPublish();
        String hash = publishedHash();

        Task.runTask(Task.PUBLISH_TRUST_STATE, Task.PUBLISH_TRUST_STATE.asDocument());

        assertEquals(hash, publishedHash());
        assertEquals(1L, publishedCounter());
        assertEquals(1, all(Collection.TRUST_STATE_SNAPSHOTS.toString()).size());
        assertEquals(1, all("debug_trustPaths").size());
    }

    /**
     * The hash is recorded before its snapshot is written. If the task stops in between,
     * consumers are pointed at a snapshot that does not exist, so the next run has to write
     * it although the state itself is not new.
     */
    @Test
    void aRecordedStateWithoutASnapshotGetsItsSnapshot() throws Exception {
        prepareLoadingCollections();
        fakeEnv.addVariable("REGISTRY_PERFORM_FULL_LOAD", "false").build();
        seedReleasableState();
        releaseAndPublish();
        String hash = publishedHash();
        collection(Collection.TRUST_STATE_SNAPSHOTS.toString()).deleteMany(session, new Document());

        Task.runTask(Task.PUBLISH_TRUST_STATE, Task.PUBLISH_TRUST_STATE.asDocument());

        assertEquals(1, snapshotAccounts(hash).size());
        assertEquals(hash, publishedHash());
        assertEquals(1L, publishedCounter(), "the state is not a new one");
    }

    private static Document accountA(double ratio) {
        return accountA().append("ratio", ratio);
    }

    /**
     * Seeds what the earlier tasks of a cycle leave behind for its end: the loading
     * collections, what identifies the cycle, and how many accounts it hands to the loader.
     */
    private void seedCycle(String cycle, int newlyToLoad, Document... accounts) {
        seedReleasableState(accounts);
        RegistryDB.setValue(session, Collection.SERVER_INFO.toString(), "lastTrustStateUpdate", cycle);
        RegistryDB.setValue(session, Collection.SERVER_INFO.toString(), "accountsNewlyToLoad", newlyToLoad);
    }

    /**
     * Publishes a first trust state with account A alone, on a registry that loads accounts.
     */
    private String publishFirstState() throws Exception {
        prepareLoadingCollections();
        seedCycle("cycle 1", 0, accountA(0.5));
        releaseAndPublish();
        assertEquals(1L, publishedCounter());
        return publishedHash();
    }

    /**
     * A newly approved account stays out of what is published until it is loaded, but it
     * moves the scores of the accounts next to it in the very cycle that approves it.
     * Published as they come, that makes two trust states of one event, and every consumer
     * rebuilds twice. Seen on the live registries: one new account, three changed ratios.
     */
    @Test
    void aNewAccountAndTheScoresItMovesArePublishedAsOneState() throws Exception {
        String first = publishFirstState();

        // The cycle that approves B: A's ratio has moved, B is waiting to be loaded.
        seedCycle("cycle 2", 1, accountA(0.25), accountB(EntryStatus.toLoad));
        releaseAndPublish();

        assertEquals(first, publishedHash(), "nothing is published in this cycle");
        assertEquals(1L, publishedCounter());
        assertEquals(1, all(Collection.TRUST_STATE_SNAPSHOTS.toString()).size());
        assertEquals(ServerStatus.ready.toString(), getValue(session, Collection.SERVER_INFO.toString(), "status"),
                "the cycle ends as usual");
        assertNotNull(queuedTask(Task.UPDATE));

        // The next one finds B loaded.
        clearQueue();
        seedCycle("cycle 3", 0, accountA(0.25), accountB(EntryStatus.loaded));
        releaseAndPublish();

        assertFalse(first.equals(publishedHash()));
        assertEquals(2L, publishedCounter(), "one new state for the one event");
        List<Document> accounts = snapshotAccounts(publishedHash());
        assertEquals(2, accounts.size());
        assertEquals(0.25, accounts.getFirst().getDouble("ratio"), 1e-12);
        assertEquals(2L, one(Collection.TRUST_STATE_SNAPSHOTS.toString(), new Document("_id", publishedHash())).getLong("trustStateCounter"),
                "the snapshot carries the counter it is recorded under");
        assertNull(getValue(session, Collection.SERVER_INFO.toString(), "trustStateHeldBackAt"));
    }

    private static Document account(String agent, String pubkey, EntryStatus status) {
        return new Document("agent", agent).append("pubkey", pubkey)
                .append("status", status.getValue()).append("depth", 1);
    }

    /**
     * During a run of approvals, each cycle hands a new account to the loader. An account
     * that has been loaded by then must not be kept waiting for that: people watch for their
     * approval, and it is to come in the cycle after their own, as it does without holding
     * anything back.
     */
    @Test
    void anAccountThatHasBeenLoadedIsNotKeptWaitingByTheNextOne() throws Exception {
        publishFirstState();
        // B has been waiting for a while, so this state is published without it.
        seedCycle("cycle 2", 0, accountA(0.25), accountB(EntryStatus.toLoad));
        releaseAndPublish();
        assertEquals(2L, publishedCounter());

        // B is loaded, and C has just been approved.
        seedCycle("cycle 3", 1, accountA(0.2), accountB(EntryStatus.loaded), account("C", "R", EntryStatus.toLoad));
        releaseAndPublish();

        assertEquals(3L, publishedCounter(), "published at once, as B comes with it");
        assertEquals(2, snapshotAccounts(publishedHash()).size());
    }

    /**
     * Accounts can keep arriving while none of them gets loaded. Holding back every time
     * would then publish nothing for as long as that goes on.
     */
    @Test
    void aTrustStateIsNotHeldBackForTwoCyclesInARow() throws Exception {
        String first = publishFirstState();
        seedCycle("cycle 2", 1, accountA(0.25), accountB(EntryStatus.toLoad));
        releaseAndPublish();
        assertEquals(first, publishedHash());

        // B is still not loaded, and the next account has arrived.
        seedCycle("cycle 3", 1, accountA(0.2), accountB(EntryStatus.toLoad), account("C", "R", EntryStatus.toLoad));
        releaseAndPublish();

        assertEquals(2L, publishedCounter(), "published, with what there is by now");
        assertEquals(1, snapshotAccounts(publishedHash()).size());

        // Whereas the cycle after that may hold back again.
        String second = publishedHash();
        seedCycle("cycle 4", 1, accountA(0.1), accountB(EntryStatus.toLoad), account("C", "R", EntryStatus.toLoad),
                account("D", "S", EntryStatus.toLoad));
        releaseAndPublish();

        assertEquals(second, publishedHash());
        assertEquals(2L, publishedCounter());
    }

    /**
     * Whether publishing would add an account is read off the recorded snapshot. Without it
     * that cannot be told, and the state is published.
     */
    @Test
    void nothingIsHeldBackWhenTheRecordedSnapshotIsGone() throws Exception {
        String first = publishFirstState();
        collection(Collection.TRUST_STATE_SNAPSHOTS.toString()).deleteMany(session, new Document());

        seedCycle("cycle 2", 1, accountA(0.25), accountB(EntryStatus.toLoad));
        releaseAndPublish();

        assertFalse(first.equals(publishedHash()));
        assertEquals(2L, publishedCounter());
    }

    /**
     * An interrupted RELEASE_DATA queues the publishing task a second time in the same cycle.
     * The second run has to decide as the first did, not take the first for the cycle before.
     */
    @Test
    void aSecondRunInTheSameCycleHoldsBackAsTheFirstDid() throws Exception {
        String first = publishFirstState();
        seedCycle("cycle 2", 1, accountA(0.25), accountB(EntryStatus.toLoad));
        releaseAndPublish();

        Task.runTask(Task.PUBLISH_TRUST_STATE, Task.PUBLISH_TRUST_STATE.asDocument());

        assertEquals(first, publishedHash());
        assertEquals(1L, publishedCounter());
    }

    /**
     * An account that was waiting already, because it takes long to load or cannot be loaded,
     * holds nothing back: other changes are published without it, as they always were.
     */
    @Test
    void anAccountThatWasWaitingAlreadyHoldsNothingBack() throws Exception {
        String first = publishFirstState();

        seedCycle("cycle 2", 0, accountA(0.25), accountB(EntryStatus.toLoad));
        releaseAndPublish();

        assertFalse(first.equals(publishedHash()));
        assertEquals(2L, publishedCounter());
        assertEquals(1, snapshotAccounts(publishedHash()).size());
    }

    @Test
    void nothingIsHeldBackOnARegistryThatDoesNotLoadAccounts() throws Exception {
        String first = publishFirstState();
        fakeEnv.addVariable("REGISTRY_PERFORM_FULL_LOAD", "false").build();

        seedCycle("cycle 2", 1, accountA(0.25), accountB(EntryStatus.toLoad));
        releaseAndPublish();

        assertFalse(first.equals(publishedHash()), "waiting would not get the account loaded");
        assertEquals(2L, publishedCounter());
    }

    /**
     * The count comes from DETERMINE_UPDATES, which a registry without trust calculation does
     * not run, so an old one can be left behind. It must not hold back a state when no
     * account is waiting.
     */
    @Test
    void aLeftoverCountHoldsNothingBackWhenNoAccountIsWaiting() throws Exception {
        String first = publishFirstState();

        seedCycle("cycle 2", 1, accountA(0.25));
        releaseAndPublish();

        assertFalse(first.equals(publishedHash()));
        assertEquals(2L, publishedCounter());
    }

    /**
     * Runs the end of a trust cycle from DETERMINE_UPDATES on, for the given accounts as the
     * trust calculation has approved them.
     */
    private void runCycleEnd(String cycle, Document... approvedAccounts) throws Exception {
        seedCycle(cycle, 0, approvedAccounts);
        Task.runTask(Task.DETERMINE_UPDATES, Task.DETERMINE_UPDATES.asDocument());
        clearQueue();
        releaseAndPublish();
        clearQueue();
    }

    /**
     * Runs LOAD_FULL until it has attended to every account waiting for it.
     */
    private void runFullLoadPass() throws Exception {
        for (int i = 0; i < 10; i++) {
            clearQueue();
            Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());
            if (queuedActions().contains(Task.RUN_OPTIONAL_LOAD.name())) {
                clearQueue();
                return;
            }
        }
        fail("the full load pass does not complete");
    }

    private static Document approved(Document account) {
        return account.append("status", EntryStatus.approved.getValue());
    }

    /**
     * Under quota enforcement, a registry that covers only some agents does not load the
     * others. Staged as 'toLoad' in every cycle, they kept a fresh registry from ever
     * publishing its first trust state (issue #242).
     */
    @Test
    void aFreshRegistryThatCoversOnlySomeAgentsPublishesItsFirstTrustState() throws Exception {
        prepareLoadingCollections();
        setStatus(ServerStatus.coreLoading);
        fakeEnv.addVariable("REGISTRY_COVERAGE_AGENTS", "Q:500").build();
        AgentFilter.init();
        TestUtils.clearStaticFields(AgentFilter.class, Map.of("enforceQuota", true));

        // A is approved but not covered; B's pubkey Q is.
        runCycleEnd("cycle 1", approved(accountA()), accountB(EntryStatus.approved).append("quota", 500));
        assertNull(publishedHash(), "the initial full load has yet to be done");

        runFullLoadPass();
        runCycleEnd("cycle 2", approved(accountA()), accountB(EntryStatus.approved).append("quota", 500));

        assertNotNull(publishedHash(), "the first trust state is published once B is loaded");
        assertEquals(List.of(EntryStatus.skipped.getValue(), EntryStatus.loaded.getValue()),
                snapshotAccounts(publishedHash()).stream().map(d -> d.getString("status")).toList());
    }

    /**
     * A capped account whose quota grows is servable all along, so it has to stay in the
     * published trust state while the rest of it is loaded. Staged as 'toLoad', it dropped out
     * of that state whenever the one-cycle hold-back did not cover the load (issue #242).
     */
    @Test
    void aCappedAccountStaysInTheTrustStateWhileTheRestOfItIsLoaded() throws Exception {
        prepareLoadingCollections();
        TestUtils.clearStaticFields(AgentFilter.class, Map.of("enforceQuota", true));
        seed("lists", new Document("pubkey", "P").append("type", "$").append("maxPosition", 9L));
        // A holds ten nanopubs, which is its quota.
        seedCycle("cycle 1", 0, accountA().append("status", EntryStatus.capped.getValue()).append("quota", 10));
        releaseAndPublish();
        clearQueue();
        assertEquals(1L, publishedCounter());

        // The quota grows to fifty, which hands A to the loader and holds this state back.
        runCycleEnd("cycle 2", approved(accountA()).append("quota", 50));
        assertEquals(1L, publishedCounter());

        // The load takes longer than a cycle.
        runCycleEnd("cycle 3", approved(accountA()).append("quota", 50));
        assertEquals(2L, publishedCounter());
        Document published = snapshotAccounts(publishedHash()).getFirst();
        assertEquals(EntryStatus.capped.getValue(), published.getString("status"), "A is still served");
        assertEquals(50, published.getInteger("quota"));

        runFullLoadPass();
        runCycleEnd("cycle 4", approved(accountA()).append("quota", 50));
        assertEquals(3L, publishedCounter());
        assertEquals(EntryStatus.loaded.getValue(), snapshotAccounts(publishedHash()).getFirst().getString("status"),
                "the peers had no more, which leaves A below its new quota");
    }

    /**
     * Runs a whole trust cycle on a registry without trust calculation.
     */
    private void runCycleWithoutTrustCalculation() throws Exception {
        clearQueue();
        Task.runTask(Task.INIT_COLLECTIONS, Task.INIT_COLLECTIONS.asDocument());
        runQueuedSuccessor(Task.INIT_COLLECTIONS, Task.SEED_TRUST_STATE);
        runQueuedSuccessor(Task.SEED_TRUST_STATE, Task.FINALIZE_TRUST_STATE);
        runQueuedSuccessor(Task.FINALIZE_TRUST_STATE, Task.RELEASE_DATA);
        runQueuedSuccessor(Task.RELEASE_DATA, Task.PUBLISH_TRUST_STATE);
        clearQueue();
    }

    /**
     * Without trust calculation, the explicit pubkeys were seeded as 'toLoad' on every cycle,
     * so whenever a trust state was published, all of them were left out of it, and a fresh
     * registry published none at all (issue #241).
     */
    @Test
    void aRegistryWithoutTrustCalculationPublishesItsExplicitPubkeysOnceLoaded() throws Exception {
        bootstrap();
        fakeEnv.addVariable("REGISTRY_ENABLE_TRUST_CALCULATION", "false")
                .addVariable("REGISTRY_COVERAGE_AGENTS", "PK1:500 PK2:900").build();
        AgentFilter.init();
        setStatus(ServerStatus.coreLoading);

        runCycleWithoutTrustCalculation();
        assertNull(publishedHash(), "the initial full load has yet to be done");

        runFullLoadPass();
        setStatus(ServerStatus.updating);
        runCycleWithoutTrustCalculation();

        assertNotNull(publishedHash(), "the first trust state is published once the pubkeys are loaded");
        List<Document> published = snapshotAccounts(publishedHash());
        assertEquals(List.of("PK1", "PK2"), published.stream().map(d -> d.getString("pubkey")).toList());
        assertEquals(List.of(EntryStatus.loaded.getValue(), EntryStatus.loaded.getValue()),
                published.stream().map(d -> d.getString("status")).toList());
        assertEquals(List.of(500, 900), published.stream().map(d -> d.getInteger("quota")).toList());
        Object counter = publishedCounter();

        setStatus(ServerStatus.updating);
        runCycleWithoutTrustCalculation();

        assertEquals(counter, publishedCounter(), "an unchanged cycle publishes nothing new");
        assertEquals(EntryStatus.loaded.getValue(),
                one(Collection.ACCOUNTS.toString(), new Document("pubkey", "PK1")).getString("status"));
    }

    /**
     * The runner picks the queued task with the smallest 'not-before'. A LOAD_FULL that got in
     * between would move accounts on before they are published, and what is published would
     * depend on that timing.
     */
    @Test
    void releaseDataQueuesPublishingAheadOfEverythingElse() throws Exception {
        prepareLoadingCollections();
        seedReleasableState();
        long now = System.currentTimeMillis();
        Document releaseData = Task.RELEASE_DATA.asDocument().append("not-before", now - 5000);
        // Became due after RELEASE_DATA, and well before it finished.
        seed(Collection.TASKS.toString(), Task.LOAD_FULL.asDocument().append("not-before", now - 4999));

        Task.runTask(Task.RELEASE_DATA, releaseData);

        Document next = collection(Collection.TASKS.toString()).find(session).sort(Sorts.ascending("not-before")).first();
        assertEquals(Task.PUBLISH_TRUST_STATE.name(), next.getString("action"));
    }

    /**
     * A registry that computes no trust network has no network hash, and must not go on
     * showing the one from a time when it did.
     */
    @Test
    void theTrustNetworkHashIsRemovedWhenThereAreNoTrustPaths() throws Exception {
        prepareLoadingCollections();
        RegistryDB.setValue(session, Collection.SERVER_INFO.toString(), "trustNetworkHash", "from-an-earlier-configuration");
        IndexInitializer.initLoadingCollections(session);
        // An explicit pubkey of a registry without trust calculation, as it is staged once loaded.
        seed("accounts_loading", new Document("agent", "").append("pubkey", "PK1")
                .append("status", EntryStatus.loaded.getValue()).append("depth", 0).append("quota", 500));

        releaseAndPublish();

        assertNull(getValue(session, Collection.SERVER_INFO.toString(), "trustNetworkHash"));
        assertNotNull(publishedHash(), "the accounts are published all the same");
    }

    // ------------------------------------------------- choice of introduction

    private static Document accountWithIntro(String name, java.util.Date createdAt, String nanopub) {
        return new Document("agent", "A").append("pubkey", "P")
                .append("name", name).append("nameCreatedAt", createdAt).append("introNanopub", nanopub);
    }

    /**
     * Folds introductions onto an account the way LOAD_DECLARATIONS does, in the given order.
     */
    private static Document applyIntros(Document... intros) {
        Document account = intros[0];
        for (int i = 1; i < intros.length; i++) {
            Document intro = intros[i];
            if (Task.introTakesPrecedence(intro.getString("name"), intro.getDate("nameCreatedAt"),
                    intro.getString("introNanopub"), account)) {
                account = intro;
            }
        }
        return account;
    }

    /**
     * Name and introduction are published in the trust state. Introductions are met in an
     * order that depends on how peers list them, so a choice that depended on it could flip
     * from one cycle to the next and publish a new state each time.
     */
    @Test
    void theChoiceOfIntroductionDoesNotDependOnTheOrderTheyAreMetIn() {
        java.util.Date earlier = new java.util.Date(1700000000000L);
        java.util.Date later = new java.util.Date(1700000001000L);
        List<Document> intros = List.of(
                accountWithIntro("Named, later", later, "https://w3id.org/np/RAb"),
                accountWithIntro("Named, later too", later, "https://w3id.org/np/RAa"),
                accountWithIntro("Named, earlier", earlier, "https://w3id.org/np/RAc"),
                accountWithIntro("Named, undated", null, "https://w3id.org/np/RAd"),
                accountWithIntro(null, new java.util.Date(1800000000000L), "https://w3id.org/np/RAe"),
                accountWithIntro(null, null, "https://w3id.org/np/RAf"));

        // A named introduction before an unnamed one, then the later one, then the smaller URI.
        String expected = "https://w3id.org/np/RAa";
        for (int rotation = 0; rotation < intros.size(); rotation++) {
            List<Document> order = new ArrayList<>(intros);
            java.util.Collections.rotate(order, rotation);
            assertEquals(expected, applyIntros(order.toArray(new Document[0])).getString("introNanopub"));
            java.util.Collections.reverse(order);
            assertEquals(expected, applyIntros(order.toArray(new Document[0])).getString("introNanopub"));
        }

        // Without any named introduction: the latest, and an undated one last.
        assertEquals("https://w3id.org/np/RAe", applyIntros(intros.get(5), intros.get(4)).getString("introNanopub"));
        assertEquals("https://w3id.org/np/RAe", applyIntros(intros.get(4), intros.get(5)).getString("introNanopub"));
        // An introduction does not replace itself.
        assertFalse(Task.introTakesPrecedence("Named, later", later, "https://w3id.org/np/RAb", intros.get(0)));
    }

    // --------------------------------------------- task runner and transactions

    @Test
    void theTestDatabaseRunsTransactions() {
        // The container is a single-node replica set, so the tests below run real transactions.
        assertTrue(RegistryDB.transactionsSupported());
    }

    @Test
    void transactionSupportIsReadFromTheHelloResponse() {
        assertTrue(RegistryDB.supportsTransactions(new Document("isWritablePrimary", true).append("setName", "rs0")));
        assertTrue(RegistryDB.supportsTransactions(new Document("isWritablePrimary", true).append("msg", "isdbgrid")));
        assertFalse(RegistryDB.supportsTransactions(new Document("isWritablePrimary", true)), "a standalone server");
    }

    /**
     * Queues the INIT_DB task on a database that is set up already. It sets the server status
     * and increases the trust state counter before it finds that out and fails.
     */
    private Document queueFailingInitDb() throws Exception {
        bootstrap();
        setStatus(ServerStatus.ready);
        clearQueue();
        Document taskDoc = Task.INIT_DB.asDocument();
        collection(Collection.TASKS.toString()).insertOne(session, taskDoc);
        return taskDoc;
    }

    @Test
    void aTransactionalTaskThatFailsLeavesNothingBehindAndStaysQueued() throws Exception {
        Document taskDoc = queueFailingInitDb();
        Object counter = getValue(session, Collection.SERVER_INFO.toString(), "trustStateCounter");

        try (ClientSession runnerSession = RegistryDB.getClient().startSession()) {
            assertEquals(1000, Task.runQueuedTask(runnerSession, Task.INIT_DB, taskDoc), "a failed transaction is retried after a pause");
            assertFalse(runnerSession.hasActiveTransaction());
        }

        assertEquals(ServerStatus.ready.toString(), getValue(session, Collection.SERVER_INFO.toString(), "status"));
        assertEquals(counter, getValue(session, Collection.SERVER_INFO.toString(), "trustStateCounter"));
        assertEquals(List.of(Task.INIT_DB.name()), queuedActions());
    }

    @Test
    void aTransactionalTaskCommitsItsWritesWithItsRemovalFromTheQueue() throws Exception {
        bootstrap();
        clearQueue();
        Document taskDoc = Task.FINALIZE_TRUST_STATE.asDocument();
        collection(Collection.TASKS.toString()).insertOne(session, taskDoc);

        try (ClientSession runnerSession = RegistryDB.getClient().startSession()) {
            assertEquals(10, Task.runQueuedTask(runnerSession, Task.FINALIZE_TRUST_STATE, taskDoc));
        }

        assertNotNull(getValue(session, Collection.SERVER_INFO.toString(), "lastTrustStateUpdate"));
        assertEquals(List.of(Task.RELEASE_DATA.name()), queuedActions());
    }

    @Test
    void withoutTransactionsATransactionalTaskRunsWithoutOne() throws Exception {
        Document taskDoc = queueFailingInitDb();
        TestUtils.clearStaticFields(RegistryDB.class, Map.of("transactionsSupported", false));

        try (ClientSession runnerSession = RegistryDB.getClient().startSession()) {
            assertEquals(10, Task.runQueuedTask(runnerSession, Task.INIT_DB, taskDoc));
        }

        // Nothing rolls back what it wrote before it failed.
        assertEquals(ServerStatus.launching.toString(), getValue(session, Collection.SERVER_INFO.toString(), "status"));
        assertEquals(List.of(Task.INIT_DB.name()), queuedActions());
    }

    // ------------------------------------------- the task runner and a database that is away

    /**
     * A queue that cannot be read, as while the database is away.
     */
    @SuppressWarnings("unchecked")
    private static MongoCollection<Document> unreachableQueue() {
        MongoCollection<Document> queue = Mockito.mock(MongoCollection.class);
        Mockito.when(queue.find(any(ClientSession.class)))
                .thenThrow(new MongoTimeoutException("Timed out while waiting for a server"));
        return queue;
    }

    @Test
    void aStepOfTheRunnerSurvivesAQueueThatCannotBeReadAndWaitsLongerEachTime() throws Exception {
        bootstrap();
        clearQueue();
        MongoCollection<Document> queue = collection(Collection.TASKS.toString());
        TestUtils.clearStaticFields(Task.class, Map.of("runnerFailures", 0));

        try (ClientSession runnerSession = RegistryDB.getClient().startSession()) {
            TestUtils.clearStaticFields(Task.class, Map.of("tasksCollection", unreachableQueue()));
            assertEquals(1000, Task.runnerStep(runnerSession));
            assertEquals(2000, Task.runnerStep(runnerSession));
            assertEquals(4000, Task.runnerStep(runnerSession));

            // The database is back: the runner goes on as before, and counts from the start
            // when it is away the next time.
            TestUtils.clearStaticFields(Task.class, Map.of("tasksCollection", queue));
            assertEquals(10, Task.runnerStep(runnerSession));
            TestUtils.clearStaticFields(Task.class, Map.of("tasksCollection", unreachableQueue()));
            assertEquals(1000, Task.runnerStep(runnerSession));
        } finally {
            TestUtils.clearStaticFields(Task.class, Map.of("tasksCollection", queue, "runnerFailures", 0));
        }
    }

    @Test
    void aStepOfTheRunnerRunsTheTaskThatIsDueOnceTheDatabaseIsBack() throws Exception {
        bootstrap();
        clearQueue();
        MongoCollection<Document> queue = collection(Collection.TASKS.toString());
        queue.insertOne(session, Task.FINALIZE_TRUST_STATE.asDocument());
        TestUtils.clearStaticFields(Task.class, Map.of("runnerFailures", 0));

        try (ClientSession runnerSession = RegistryDB.getClient().startSession()) {
            TestUtils.clearStaticFields(Task.class, Map.of("tasksCollection", unreachableQueue()));
            assertEquals(1000, Task.runnerStep(runnerSession));
            assertEquals(List.of(Task.FINALIZE_TRUST_STATE.name()), queuedActions(), "the task stays queued");

            TestUtils.clearStaticFields(Task.class, Map.of("tasksCollection", queue));
            assertEquals(10, Task.runnerStep(runnerSession));
        } finally {
            TestUtils.clearStaticFields(Task.class, Map.of("tasksCollection", queue, "runnerFailures", 0));
        }

        assertEquals(List.of(Task.RELEASE_DATA.name()), queuedActions(), "the task has run and queued its successor");
    }

    @Test
    void gettingTheRunnerReadyTwiceSchedulesTheInitializationOnce() {
        clearQueue();

        Task.prepareTaskRunner(session);
        Task.prepareTaskRunner(session);

        assertEquals(List.of(Task.INIT_DB.name()), queuedActions());
    }

    // ----------------------------------------------------- restart (issue #250)

    private Document queue(Task task, long notBefore) {
        Document taskDoc = new Document("not-before", notBefore).append("action", task.name());
        collection(Collection.TASKS.toString()).insertOne(session, taskDoc);
        return taskDoc;
    }

    private List<String> queuedActionsByDueTime() {
        return collection(Collection.TASKS.toString()).find(session).sort(Sorts.ascending("not-before"))
                .map(d -> d.getString("action")).into(new ArrayList<>());
    }

    @Test
    void aRestartKeepsOneCopyOfTheLoadingLoop() {
        clearQueue();
        long now = System.currentTimeMillis();
        Document dueFirst = queue(Task.CHECK_NEW, now);
        queue(Task.UPDATE, now + 50);
        queue(Task.LOAD_FULL, now + 100);
        queue(Task.LOAD_CORE, now + 150);
        queue(Task.CHECK_NEW, now + 200);
        queue(Task.RUN_OPTIONAL_LOAD, now + 300);

        Task.dropDuplicateLoadingLoops(session);

        // The tasks of the trust cycle are not part of the loop and stay.
        assertEquals(List.of(Task.CHECK_NEW.name(), Task.UPDATE.name(), Task.LOAD_CORE.name()), queuedActionsByDueTime());
        assertEquals(dueFirst.get("_id"), queuedTask(Task.CHECK_NEW).get("_id"), "the copy due first is kept");
    }

    @Test
    void aRestartLeavesASingleLoadingLoopAlone() {
        clearQueue();
        long now = System.currentTimeMillis();
        queue(Task.LOAD_FULL, now);
        queue(Task.UPDATE, now + 50);

        Task.dropDuplicateLoadingLoops(session);

        assertEquals(List.of(Task.LOAD_FULL.name(), Task.UPDATE.name()), queuedActionsByDueTime());
    }

    @Test
    void aLoopTaskStoppedAfterQueuingItsSuccessorRunsAgainAsTheOnlyCopy() throws Exception {
        prepareLoadingCollections();
        Document checkNew = queue(Task.CHECK_NEW, System.currentTimeMillis());
        // Run, but not removed from the queue: the process stopped in between.
        try (MockedStatic<LegacyConnector> legacy = mockStatic(LegacyConnector.class)) {
            Task.CHECK_NEW.run(session, checkNew);
        }
        assertEquals(List.of(Task.CHECK_NEW.name(), Task.LOAD_FULL.name()), queuedActionsByDueTime(),
                "two copies of the loop");

        Task.dropDuplicateLoadingLoops(session);

        assertEquals(List.of(Task.CHECK_NEW.name()), queuedActionsByDueTime());
        assertEquals(checkNew.get("_id"), queuedTask(Task.CHECK_NEW).get("_id"));
    }

    // ------------------------------------------------------------------ UPDATE

    @Test
    void updateStartsANewCycleWhenTheRegistryIsReady() throws Exception {
        prepareLoadingCollections();
        setStatus(ServerStatus.ready);

        Task.runTask(Task.UPDATE, Task.UPDATE.asDocument());

        assertEquals(ServerStatus.updating.toString(), getValue(session, Collection.SERVER_INFO.toString(), "status"));
        assertEquals(List.of(Task.INIT_COLLECTIONS.name()), queuedActions());
    }

    @Test
    void updatePostponesItselfWhileTheRegistryIsStillLoading() throws Exception {
        prepareLoadingCollections();
        setStatus(ServerStatus.coreLoading);
        long before = System.currentTimeMillis();

        Task.runTask(Task.UPDATE, Task.UPDATE.asDocument());

        assertEquals(ServerStatus.coreLoading.toString(), getValue(session, Collection.SERVER_INFO.toString(), "status"));
        Document next = queuedTask(Task.UPDATE);
        assertNotNull(next);
        assertTrue(next.getLong("not-before") >= before + 10 * 60 * 1000,
                "the retry is deferred by the update interval");
    }

    // -------------------------------------------------------- RUN_OPTIONAL_LOAD

    /**
     * The hash of a pubkey that optional loading encounters.
     */
    private static final String OPTIONAL_PUBKEY = "e".repeat(64);

    @Test
    void runOptionalLoadYieldsToCheckNewWhenThereIsNothingEncountered() throws Exception {
        prepareLoadingCollections();

        Task.runTask(Task.RUN_OPTIONAL_LOAD, Task.RUN_OPTIONAL_LOAD.asDocument());

        assertEquals(List.of(Task.CHECK_NEW.name()), queuedActions());
    }

    @Test
    void runOptionalLoadPromotesAnEncounteredPubkeyToLoaded() throws Exception {
        prepareLoadingCollections();
        seed("lists", new Document("pubkey", OPTIONAL_PUBKEY).append("type", NanopubLoader.INTRO_TYPE_HASH)
                .append("status", EntryStatus.encountered.getValue()));

        Task.runTask(Task.RUN_OPTIONAL_LOAD, Task.RUN_OPTIONAL_LOAD.asDocument());

        assertEquals(EntryStatus.loaded.getValue(),
                one("lists", new Document("pubkey", OPTIONAL_PUBKEY).append("type", NanopubLoader.INTRO_TYPE_HASH)).getString("status"));
        // Loading a core also creates the endorsement list and flags the full list for later.
        assertEquals(EntryStatus.loaded.getValue(),
                one("lists", new Document("pubkey", OPTIONAL_PUBKEY).append("type", NanopubLoader.ENDORSE_TYPE_HASH)).getString("status"));
        assertEquals(EntryStatus.loaded.getValue(),
                one("lists", new Document("pubkey", OPTIONAL_PUBKEY).append("type", "$")).getString("status"));
        assertEquals(List.of(Task.CHECK_NEW.name()), queuedActions());
    }

    @Test
    void runOptionalLoadLoadsNothingWhenItIsDisabled() throws Exception {
        prepareLoadingCollections();
        fakeEnv.addVariable("REGISTRY_ENABLE_OPTIONAL_LOAD", "false").build();
        seed("lists", new Document("pubkey", "P").append("type", NanopubLoader.INTRO_TYPE_HASH)
                .append("status", EntryStatus.encountered.getValue()));

        Task.runTask(Task.RUN_OPTIONAL_LOAD, Task.RUN_OPTIONAL_LOAD.asDocument());

        // Encountered pubkeys stay untouched: only explicitly approved ones get loaded.
        assertEquals(EntryStatus.encountered.getValue(),
                one("lists", new Document("pubkey", "P").append("type", NanopubLoader.INTRO_TYPE_HASH)).getString("status"));
        assertNull(one("lists", new Document("pubkey", "P").append("type", "$")),
                "no follow-up lists are created");
        assertEquals(List.of(Task.CHECK_NEW.name()), queuedActions());
    }

    /**
     * Optional loading takes whole lists of pubkeys that are not approved, which quota
     * enforcement keeps peer sync from doing (issue #221).
     */
    @Test
    void runOptionalLoadLoadsNothingUnderQuotaEnforcement() throws Exception {
        prepareLoadingCollections();
        TestUtils.clearStaticFields(AgentFilter.class, Map.of("enforceQuota", true));
        seed("lists", new Document("pubkey", "P").append("type", NanopubLoader.INTRO_TYPE_HASH)
                .append("status", EntryStatus.encountered.getValue()));

        Task.runTask(Task.RUN_OPTIONAL_LOAD, Task.RUN_OPTIONAL_LOAD.asDocument());

        assertEquals(EntryStatus.encountered.getValue(),
                one("lists", new Document("pubkey", "P").append("type", NanopubLoader.INTRO_TYPE_HASH)).getString("status"));
        assertNull(one("lists", new Document("pubkey", "P").append("type", "$")));
        assertEquals(List.of(Task.CHECK_NEW.name()), queuedActions());
    }

    @Test
    void runOptionalLoadChecksForRemainingWorkWhenPrioritisingAllPubkeys() throws Exception {
        prepareLoadingCollections();
        fakeEnv.addVariable("REGISTRY_PRIORITIZE_ALL_PUBKEYS", "true").build();
        seed("lists", new Document("pubkey", OPTIONAL_PUBKEY).append("type", NanopubLoader.INTRO_TYPE_HASH)
                .append("status", EntryStatus.encountered.getValue()));

        Task.runTask(Task.RUN_OPTIONAL_LOAD, Task.RUN_OPTIONAL_LOAD.asDocument());

        // Prioritising re-queues itself only while encountered lists remain. With no peers
        // nothing is downloaded, so the batch limit is never hit, both phases drain
        // everything they were given, and this run hands over to CHECK_NEW like the
        // throttled path does. The immediate re-queue needs a batch cut-off to be observed.
        assertEquals(EntryStatus.loaded.getValue(),
                one("lists", new Document("pubkey", OPTIONAL_PUBKEY).append("type", NanopubLoader.INTRO_TYPE_HASH)).getString("status"));
        assertEquals(List.of(Task.CHECK_NEW.name()), queuedActions());
    }

    /**
     * What a peer gave as its pubkeys used to be taken as it was. A string with a space in it
     * made the URL of the request for its list invalid, which failed this task, every time it
     * ran, with the tasks that sync with the peers waiting behind it. Such an entry is removed
     * now, without a request, and the pubkeys after it are loaded.
     */
    @Test
    void runOptionalLoadRemovesAListWhoseKeyIsNoPubkeyHash() throws Exception {
        prepareLoadingCollections();
        for (String noPubkey : new String[]{"not a pubkey", "<script>alert(1)</script>", "ABCDEF", null}) {
            seed("lists", new Document("pubkey", noPubkey).append("type", NanopubLoader.INTRO_TYPE_HASH)
                    .append("status", EntryStatus.encountered.getValue()));
        }
        seed("lists", new Document("pubkey", "also not one").append("type", "$")
                .append("status", EntryStatus.encountered.getValue()));
        seed("lists", new Document("pubkey", OPTIONAL_PUBKEY).append("type", NanopubLoader.INTRO_TYPE_HASH)
                .append("status", EntryStatus.encountered.getValue()));

        try (MockedStatic<NanopubLoader> loader = mockStatic(NanopubLoader.class, Mockito.CALLS_REAL_METHODS)) {
            Task.runTask(Task.RUN_OPTIONAL_LOAD, Task.RUN_OPTIONAL_LOAD.asDocument());

            loader.verify(() -> NanopubLoader.retrieveNanopubsFromPeers(any(), Mockito.argThat(p -> !OPTIONAL_PUBKEY.equals(p)), any()), Mockito.never());
        }

        assertEquals(List.of(OPTIONAL_PUBKEY, OPTIONAL_PUBKEY, OPTIONAL_PUBKEY),
                all("lists").stream().map(d -> d.getString("pubkey")).toList(), "only the lists of the pubkey are left");
        assertEquals(EntryStatus.loaded.getValue(),
                one("lists", new Document("pubkey", OPTIONAL_PUBKEY).append("type", "$")).getString("status"));
        assertEquals(List.of(Task.CHECK_NEW.name()), queuedActions());
    }

    /**
     * A pubkey whose loading fails is passed over until the next run, and does not fail the
     * task: the other pubkeys are loaded, and the loading loop goes on.
     */
    @Test
    void runOptionalLoadPassesOverAPubkeyWhoseLoadingFails() throws Exception {
        prepareLoadingCollections();
        String failing = "f".repeat(64);
        seed("lists", new Document("pubkey", failing).append("type", NanopubLoader.INTRO_TYPE_HASH)
                .append("status", EntryStatus.encountered.getValue()));
        seed("lists", new Document("pubkey", OPTIONAL_PUBKEY).append("type", NanopubLoader.INTRO_TYPE_HASH)
                .append("status", EntryStatus.encountered.getValue()));

        try (MockedStatic<NanopubLoader> loader = mockStatic(NanopubLoader.class, Mockito.CALLS_REAL_METHODS)) {
            loader.when(() -> NanopubLoader.retrieveNanopubsFromPeers(any(), Mockito.eq(failing), any()))
                    .thenThrow(new IllegalStateException("this one cannot be loaded"));

            Task.runTask(Task.RUN_OPTIONAL_LOAD, Task.RUN_OPTIONAL_LOAD.asDocument());

            // Asked for once, and not again and again within the run.
            loader.verify(() -> NanopubLoader.retrieveNanopubsFromPeers(any(), Mockito.eq(failing), any()), Mockito.times(1));
        }

        assertEquals(EntryStatus.encountered.getValue(),
                one("lists", new Document("pubkey", failing).append("type", NanopubLoader.INTRO_TYPE_HASH)).getString("status"),
                "to be tried again in the next run");
        assertEquals(EntryStatus.loaded.getValue(),
                one("lists", new Document("pubkey", OPTIONAL_PUBKEY).append("type", "$")).getString("status"));
        assertEquals(List.of(Task.CHECK_NEW.name()), queuedActions());
    }

    // --------------------------------------------------------------- CHECK_NEW

    @Test
    void checkNewHandsBackToLoadFull() throws Exception {
        prepareLoadingCollections();

        // No peers are configured, and the legacy source is stubbed out so the task stays local.
        try (MockedStatic<LegacyConnector> legacy = mockStatic(LegacyConnector.class)) {
            Task.runTask(Task.CHECK_NEW, Task.CHECK_NEW.asDocument());
            legacy.verify(() -> LegacyConnector.checkForNewNanopubs(org.mockito.ArgumentMatchers.any()));
        }

        assertEquals(List.of(Task.LOAD_FULL.name()), queuedActions());
    }

    // --------------------------------------------------------------- LOAD_FULL

    @Test
    void loadFull() throws Exception {
        bootstrap();
        useSettingFile();

        Task.runTask(Task.LOAD_SETTING, Task.LOAD_SETTING.asDocument());
        Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());

        List<Document> retrievedTasks = RegistryDB.collection(Collection.TASKS.toString())
                .find(session)
                .sort(Sorts.descending("not-before"))
                .into(new ArrayList<>());

        // LOAD_FULL ran while status was still launching/coreLoading, so it self-rescheduled
        // with a 1s retry delay; that's the only task with a non-zero not-before, so it
        // sorts first. The queue also still contains the LOAD_FULL scheduled earlier by
        // LOAD_SETTING and INIT_COLLECTIONS (both at near-zero delay).
        assertEquals(Task.LOAD_FULL.name(), retrievedTasks.getFirst().getString("action"));
        List<String> actions = retrievedTasks.stream().map(d -> d.getString("action")).toList();
        assertTrue(actions.contains(Task.INIT_COLLECTIONS.name()));
        long loadFullCount = actions.stream().filter(a -> a.equals(Task.LOAD_FULL.name())).count();
        assertTrue(loadFullCount >= 2);
    }

    @Test
    void loadFullDoesNothingWhenFullLoadIsDisabled() throws Exception {
        prepareLoadingCollections();
        fakeEnv.addVariable("REGISTRY_PERFORM_FULL_LOAD", "false").build();
        setStatus(ServerStatus.ready);
        seed(Collection.ACCOUNTS.toString(), new Document("agent", "A").append("pubkey", "P")
                .append("status", EntryStatus.toLoad.getValue()));

        Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());

        // The guard returns before the status check, so the account is left alone and the
        // chain stops here rather than rescheduling itself.
        assertEquals(EntryStatus.toLoad.getValue(),
                one(Collection.ACCOUNTS.toString(), new Document("agent", "A")).getString("status"));
        assertTrue(queuedActions().isEmpty());
    }

    @Test
    void loadFullCompletesTheCoreLoadingPhase() throws Exception {
        prepareLoadingCollections();
        setStatus(ServerStatus.coreReady);

        // Nothing left with status toLoad: the backlog is done.
        Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());

        assertEquals(ServerStatus.ready.toString(), getValue(session, Collection.SERVER_INFO.toString(), "status"));
        assertEquals(List.of(Task.RUN_OPTIONAL_LOAD.name()), queuedActions());
    }

    @Test
    void loadFullMarksAnAccountLoadedOncePeersAreExhausted() throws Exception {
        prepareLoadingCollections();
        setStatus(ServerStatus.ready);
        seed(Collection.ACCOUNTS.toString(), new Document("agent", "A").append("pubkey", "P")
                .append("status", EntryStatus.toLoad.getValue()));
        seed("lists", new Document("pubkey", "P").append("type", "$")
                .append("status", EntryStatus.encountered.getValue()));

        Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());

        assertEquals(EntryStatus.loaded.getValue(),
                one(Collection.ACCOUNTS.toString(), new Document("agent", "A")).getString("status"));
        assertEquals(EntryStatus.loaded.getValue(),
                one("lists", new Document("pubkey", "P").append("type", "$")).getString("status"));
        assertEquals(List.of(Task.LOAD_FULL.name()), queuedActions());
    }

    @Test
    void loadFullSkipsPubkeysTheAgentFilterRejects() throws Exception {
        prepareLoadingCollections();
        setStatus(ServerStatus.ready);
        // Quota enforcement is read straight from System.getenv, so it is set directly here.
        TestUtils.clearStaticFields(AgentFilter.class, Map.of("enforceQuota", true));
        // The account carries no quota, so the filter grants it none.
        seed(Collection.ACCOUNTS.toString(), new Document("agent", "A").append("pubkey", "P")
                .append("status", EntryStatus.toLoad.getValue()));

        Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());

        assertEquals(EntryStatus.skipped.getValue(),
                one(Collection.ACCOUNTS.toString(), new Document("agent", "A")).getString("status"));
        assertEquals(List.of(Task.LOAD_FULL.name()), queuedActions());
    }

    @Test
    void loadFullCapsAnAccountThatHasReachedItsQuota() throws Exception {
        prepareLoadingCollections();
        setStatus(ServerStatus.ready);
        fakeEnv.addVariable("REGISTRY_COVERAGE_AGENTS", "viaSetting P:0").build();
        AgentFilter.init();
        TestUtils.clearStaticFields(AgentFilter.class, Map.of("enforceQuota", true));
        seed(Collection.ACCOUNTS.toString(), new Document("agent", "A").append("pubkey", "P")
                .append("status", EntryStatus.toLoad.getValue()));

        Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());

        Document account = one(Collection.ACCOUNTS.toString(), new Document("agent", "A"));
        // 'capped' distinguishes "allowed but full" from "not allowed at all".
        assertEquals(EntryStatus.capped.getValue(), account.getString("status"));
        assertEquals(0, account.getInteger("quota"), "the effective quota is recorded on the account");
    }

    /**
     * A capped account under a quota that has since grown, as DETERMINE_UPDATES marks it.
     */
    private static Document resumedAccount() {
        return new Document("agent", "A").append("pubkey", "P")
                .append("status", EntryStatus.capped.getValue()).append("quota", 50).append(Task.RESUME_LOAD, true);
    }

    @Test
    void loadFullResumesACappedAccountWhoseQuotaHasGrown() throws Exception {
        prepareLoadingCollections();
        setStatus(ServerStatus.ready);
        TestUtils.clearStaticFields(AgentFilter.class, Map.of("enforceQuota", true));
        seed(Collection.ACCOUNTS.toString(), resumedAccount());
        // Ten nanopubs held, under the earlier quota of ten.
        seed("lists", new Document("pubkey", "P").append("type", "$").append("maxPosition", 9L));

        Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());

        Document account = one(Collection.ACCOUNTS.toString(), new Document("agent", "A"));
        // The peers have no more, which leaves it below its new quota.
        assertEquals(EntryStatus.loaded.getValue(), account.getString("status"));
        assertFalse(account.containsKey(Task.RESUME_LOAD), "the load it was marked for is done");
        assertEquals(List.of(Task.LOAD_FULL.name()), queuedActions());
    }

    @Test
    void loadFullLoadsAccountsThatAreNotServedYetFirst() throws Exception {
        prepareLoadingCollections();
        setStatus(ServerStatus.ready);
        seed(Collection.ACCOUNTS.toString(), resumedAccount());
        seed(Collection.ACCOUNTS.toString(), new Document("agent", "B").append("pubkey", "Q")
                .append("status", EntryStatus.toLoad.getValue()));

        Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());

        assertEquals(EntryStatus.loaded.getValue(),
                one(Collection.ACCOUNTS.toString(), new Document("agent", "B")).getString("status"));
        assertEquals(true, one(Collection.ACCOUNTS.toString(), new Document("agent", "A")).get(Task.RESUME_LOAD),
                "the account that is served already comes next");
    }

    /**
     * Two test suite nanopubs signed with the same key.
     */
    private static final List<String> SAME_KEY_ACS = List.of(
            "RArZHDDWzq3MYkBQ5FyWrhJJnfVYuE6Y9BmipJQVLLjNY", "RAjPRftIBK8ZbR2LausQpdsMbI39_eRe07AZwfHTsm2dY");

    private long listedOnTheFullList(String pubkeyHash) {
        return collection("listEntries").countDocuments(session, new Document("pubkey", pubkeyHash).append("type", "$"));
    }

    /**
     * Nanopubs of a pubkey that was not approved yet are stored without being listed. Once it
     * is approved, the peers may not list them either, as they stored them the same way.
     */
    @Test
    void loadFullListsTheNanopubsItHoldsForTheAccount() throws Exception {
        prepareLoadingCollections();
        setStatus(ServerStatus.ready);
        String pubkeyHash = null;
        for (String ac : SAME_KEY_ACS) {
            pubkeyHash = Utils.getHash(RegistryDB.getPubkey(seedTestSuiteNanopub(ac)));
        }
        seed(Collection.ACCOUNTS.toString(), new Document("agent", "A").append("pubkey", pubkeyHash)
                .append("status", EntryStatus.toLoad.getValue()));
        seed("lists", new Document("pubkey", pubkeyHash).append("type", "$")
                .append("status", EntryStatus.encountered.getValue()));
        assertEquals(0, listedOnTheFullList(pubkeyHash));

        Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());

        assertEquals(2, listedOnTheFullList(pubkeyHash));
        assertEquals(EntryStatus.loaded.getValue(),
                one(Collection.ACCOUNTS.toString(), new Document("agent", "A")).getString("status"));
    }

    /**
     * A nanopub with one statement and so the type of its predicate, signed with the given key.
     */
    private static Nanopub signedStatement(KeyPair key, IRI subject, IRI predicate, IRI object) throws Exception {
        SimpleValueFactory vf = SimpleValueFactory.getInstance();
        NanopubCreator creator = new NanopubCreator("http://example.org/statement" + System.nanoTime() + "/");
        creator.addAssertionStatement(subject, predicate, object);
        creator.addProvenanceStatement(vf.createIRI("http://www.w3.org/ns/prov#wasAttributedTo"), ENDORSER);
        creator.addPubinfoStatement(vf.createIRI("http://purl.org/dc/terms/creator"), ENDORSER);
        creator.addTimestamp(new Date());
        return SignNanopub.signAndTransform(creator.finalizeNanopub(),
                new TransformContext(SignatureAlgorithm.RSA, key, ENDORSER, false, false, false));
    }

    /**
     * A retraction that the registry holds gets onto the list of all nanopubs as soon as the
     * nanopub it retracts is listed, as its invalidator. It has a type of its own, and has to
     * be on that list as well: it is not looked at again once it is on the list of all nanopubs.
     */
    @Test
    void loadFullListsARetractionItHoldsUnderItsOwnTypeToo() throws Exception {
        prepareLoadingCollections();
        setStatus(ServerStatus.ready);
        SimpleValueFactory vf = SimpleValueFactory.getInstance();
        IRI someRelation = vf.createIRI("http://example.org/relatedTo");
        Nanopub retracted = signedStatement(otherKey(), vf.createIRI("http://example.org/a"), someRelation, vf.createIRI("http://example.org/b"));
        Nanopub retraction = signedStatement(otherKey(), ENDORSER, NPX.RETRACTS, retracted.getUri());
        String pubkeyHash = Utils.getHash(RegistryDB.getPubkey(retracted));
        // Stored in the order they were made, without being listed
        assertTrue(RegistryDB.loadNanopub(session, retracted));
        assertTrue(RegistryDB.loadNanopub(session, retraction));
        seed(Collection.ACCOUNTS.toString(), new Document("agent", "A").append("pubkey", pubkeyHash)
                .append("status", EntryStatus.toLoad.getValue()));
        seed("lists", new Document("pubkey", pubkeyHash).append("type", "$")
                .append("status", EntryStatus.encountered.getValue()));

        Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());

        String retractionAc = TrustyUriUtils.getArtifactCode(retraction.getUri().stringValue());
        Set<String> listedUnder = new HashSet<>();
        for (Document entry : collection("listEntries").find(session, new Document("pubkey", pubkeyHash).append("np", retractionAc))) {
            listedUnder.add(entry.getString("type"));
        }
        assertEquals(Set.of("$", Utils.getHash(someRelation.stringValue()), Utils.getHash(NPX.RETRACTS.stringValue())), listedUnder,
                "the retraction is on the list of all nanopubs, on the list of what it retracts, and on the list of retractions");
    }

    @Test
    void loadFullListsTheNanopubsItHoldsAsFarAsTheQuotaAllows() throws Exception {
        prepareLoadingCollections();
        setStatus(ServerStatus.ready);
        String pubkeyHash = null;
        for (String ac : SAME_KEY_ACS) {
            pubkeyHash = Utils.getHash(RegistryDB.getPubkey(seedTestSuiteNanopub(ac)));
        }
        fakeEnv.addVariable("REGISTRY_COVERAGE_AGENTS", "viaSetting " + pubkeyHash + ":1").build();
        AgentFilter.init();
        TestUtils.clearStaticFields(AgentFilter.class, Map.of("enforceQuota", true));
        seed(Collection.ACCOUNTS.toString(), new Document("agent", "A").append("pubkey", pubkeyHash)
                .append("status", EntryStatus.toLoad.getValue()));
        seed("lists", new Document("pubkey", pubkeyHash).append("type", "$")
                .append("status", EntryStatus.encountered.getValue()));

        Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());

        assertEquals(1, listedOnTheFullList(pubkeyHash));
        assertEquals(EntryStatus.capped.getValue(),
                one(Collection.ACCOUNTS.toString(), new Document("agent", "A")).getString("status"));
    }

    // ---------------------------------------------- order of loading (issue #260)

    @Test
    void anAccountThatFitsIntoItsQuotaIsLoadedFromTheListOfAllItsNanopubs() {
        assertEquals(List.of("$"), Task.orderLists(List.of("$"), Map.of("$", 5L, "a", 3L, "b", 2L), 5, t -> false),
                "which keeps the peer's order, and with it the checksums for skipping ahead");
    }

    @Test
    void anAccountThatDoesNotFitIsLoadedFromItsShortestListsOn() {
        Map<String, Long> sizes = Map.of("$", 10L, "big", 8L, "small", 1L, "mid", 4L,
                NanopubLoader.INTRO_TYPE_HASH, 3L, "alsoSmall", 1L);

        assertEquals(List.of(NanopubLoader.INTRO_TYPE_HASH, "alsoSmall", "small", "mid", "big", "$"),
                Task.orderLists(List.of("$"), sizes, 5, t -> t.equals(NanopubLoader.INTRO_TYPE_HASH)),
                "maintenance lists first, then the shortest on, equal ones by type hash, and the"
                        + " list of all nanopubs last, for the ones without a type");
    }

    @Test
    void theCoveredTypesOfARestrictedRegistryAreLoadedFromTheShortestOn() {
        assertEquals(List.of("y", "x", "z"),
                Task.orderLists(List.of("x", "y", "z"), Map.of("y", 1L, "x", 5L, "other", 0L), 100, t -> false),
                "a type the peer has no list of counts as the longest, and uncovered types are not loaded");
    }

    /**
     * Three nanopubs of one pubkey, whose quota takes two: the peer lists them as two short
     * lists of one each and a long one, and in its list of all nanopubs the one of the long
     * list comes first. Another peer is behind and only has two of them, on its list of all
     * nanopubs: a list counts with its largest size among the peers, so the lists do not look
     * as if they fit.
     */
    @Test
    void loadFullFillsAnAccountThatDoesNotFitFromItsShortestListsOn() throws Exception {
        prepareLoadingCollections();
        setStatus(ServerStatus.ready);
        List<Nanopub> nps = new ArrayList<>();
        for (String ac : List.of("RArZHDDWzq3MYkBQ5FyWrhJJnfVYuE6Y9BmipJQVLLjNY",
                "RAjPRftIBK8ZbR2LausQpdsMbI39_eRe07AZwfHTsm2dY", "RAl53C75tDbAoDF0RZzKu1DUVtJbWnV2w9UdHXw-oBmOw")) {
            nps.add(new NanopubImpl(NanopubTestSuite.getLatest().getByArtifactCode(ac).getFirst().toFile()));
        }
        String pubkeyHash = Utils.getHash(RegistryDB.getPubkey(nps.getFirst()));
        fakeEnv.addVariable("REGISTRY_COVERAGE_AGENTS", "viaSetting " + pubkeyHash + ":2").build();
        AgentFilter.init();
        TestUtils.clearStaticFields(AgentFilter.class, Map.of("enforceQuota", true));
        seed(Collection.ACCOUNTS.toString(), new Document("agent", "A").append("pubkey", pubkeyHash)
                .append("status", EntryStatus.toLoad.getValue()));
        seed("lists", new Document("pubkey", pubkeyHash).append("type", "$")
                .append("status", EntryStatus.encountered.getValue()));

        Map<String, Map<String, NanopubLoader.PeerList>> peerLists = new LinkedHashMap<>();
        peerLists.put(PEER_B, Map.of("$", new NanopubLoader.PeerList(2, "behind")));
        peerLists.put(PEER_A, Map.of("$", new NanopubLoader.PeerList(3, "all"), "typeA", new NanopubLoader.PeerList(1, "a"),
                "typeB", new NanopubLoader.PeerList(1, "b"), "typeC", new NanopubLoader.PeerList(5, "c")));

        try (MockedStatic<NanopubLoader> loader = mockStatic(NanopubLoader.class, Mockito.CALLS_REAL_METHODS)) {
            loader.when(() -> NanopubLoader.retrieveListsFromPeers(pubkeyHash)).thenReturn(peerLists);
            loader.when(() -> NanopubLoader.retrieveNanopubsFromPeer(Mockito.eq(PEER_A), Mockito.eq("typeA"), Mockito.eq(pubkeyHash), any()))
                    .thenAnswer(i -> Stream.of(new MaybeNanopub(nps.get(0))));
            loader.when(() -> NanopubLoader.retrieveNanopubsFromPeer(Mockito.eq(PEER_A), Mockito.eq("typeB"), Mockito.eq(pubkeyHash), any()))
                    .thenAnswer(i -> Stream.of(new MaybeNanopub(nps.get(1))));
            loader.when(() -> NanopubLoader.retrieveNanopubsFromPeer(any(), Mockito.eq("typeC"), Mockito.eq(pubkeyHash), any()))
                    .thenAnswer(i -> Stream.of(new MaybeNanopub(nps.get(2))));
            loader.when(() -> NanopubLoader.retrieveNanopubsFromPeer(any(), Mockito.eq("$"), Mockito.eq(pubkeyHash), any()))
                    .thenAnswer(i -> Stream.of(new MaybeNanopub(nps.get(2)), new MaybeNanopub(nps.get(1)), new MaybeNanopub(nps.get(0))));

            Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());

            loader.verify(() -> NanopubLoader.retrieveNanopubsFromPeer(any(), Mockito.eq("typeC"), any(), any()), Mockito.never());
            loader.verify(() -> NanopubLoader.retrieveNanopubsFromPeer(any(), Mockito.eq("$"), any(), any()), Mockito.never());
        }

        List<String> listed = new ArrayList<>();
        for (Document e : collection("listEntries").find(session, new Document("pubkey", pubkeyHash).append("type", "$"))) {
            listed.add(e.getString("np"));
        }
        assertEquals(List.of(TrustyUriUtils.getArtifactCode(nps.get(0).getUri().stringValue()),
                TrustyUriUtils.getArtifactCode(nps.get(1).getUri().stringValue())).stream().sorted().toList(),
                listed.stream().sorted().toList(), "the nanopubs of the two short lists");
        assertEquals(EntryStatus.capped.getValue(),
                one(Collection.ACCOUNTS.toString(), new Document("agent", "A")).getString("status"));
    }

    /**
     * A list that does not fit into the room the quota has left is left out as a whole, and the
     * quota is not filled up with a part of it (issue #287). Three nanopubs of one pubkey, whose
     * quota takes two: the peer has a list of one of them and a list of the two others. The
     * first is loaded; the second, and the list of all three, are not asked for. The account
     * ends under its quota and so is loaded, not capped: capped with room left, it would be
     * handed back to LOAD_FULL in every trust cycle.
     */
    @Test
    void loadFullLeavesOutAListThatDoesNotFitAsAWhole() throws Exception {
        prepareLoadingCollections();
        setStatus(ServerStatus.ready);
        List<Nanopub> nps = new ArrayList<>();
        for (String ac : List.of("RArZHDDWzq3MYkBQ5FyWrhJJnfVYuE6Y9BmipJQVLLjNY",
                "RAjPRftIBK8ZbR2LausQpdsMbI39_eRe07AZwfHTsm2dY", "RAl53C75tDbAoDF0RZzKu1DUVtJbWnV2w9UdHXw-oBmOw")) {
            nps.add(new NanopubImpl(NanopubTestSuite.getLatest().getByArtifactCode(ac).getFirst().toFile()));
        }
        String pubkeyHash = Utils.getHash(RegistryDB.getPubkey(nps.getFirst()));
        fakeEnv.addVariable("REGISTRY_COVERAGE_AGENTS", "viaSetting " + pubkeyHash + ":2").build();
        AgentFilter.init();
        TestUtils.clearStaticFields(AgentFilter.class, Map.of("enforceQuota", true));
        seed(Collection.ACCOUNTS.toString(), new Document("agent", "A").append("pubkey", pubkeyHash)
                .append("status", EntryStatus.toLoad.getValue()));
        seed("lists", new Document("pubkey", pubkeyHash).append("type", "$")
                .append("status", EntryStatus.encountered.getValue()));

        Map<String, Map<String, NanopubLoader.PeerList>> peerLists = Map.of(PEER_A, Map.of("$", new NanopubLoader.PeerList(3, "all"),
                "typeA", new NanopubLoader.PeerList(1, "a"), "typeC", new NanopubLoader.PeerList(2, "c")));

        try (MockedStatic<NanopubLoader> loader = mockStatic(NanopubLoader.class, Mockito.CALLS_REAL_METHODS)) {
            loader.when(() -> NanopubLoader.retrieveListsFromPeers(pubkeyHash)).thenReturn(peerLists);
            loader.when(() -> NanopubLoader.retrieveNanopubsFromPeer(Mockito.eq(PEER_A), Mockito.eq("typeA"), Mockito.eq(pubkeyHash), any()))
                    .thenAnswer(i -> Stream.of(new MaybeNanopub(nps.get(0))));
            loader.when(() -> NanopubLoader.retrieveNanopubsFromPeer(any(), Mockito.eq("typeC"), Mockito.eq(pubkeyHash), any()))
                    .thenAnswer(i -> Stream.of(new MaybeNanopub(nps.get(1)), new MaybeNanopub(nps.get(2))));
            loader.when(() -> NanopubLoader.retrieveNanopubsFromPeer(any(), Mockito.eq("$"), Mockito.eq(pubkeyHash), any()))
                    .thenAnswer(i -> Stream.of(new MaybeNanopub(nps.get(1)), new MaybeNanopub(nps.get(2)), new MaybeNanopub(nps.get(0))));

            Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());

            loader.verify(() -> NanopubLoader.retrieveNanopubsFromPeer(any(), Mockito.eq("typeA"), any(), any()), Mockito.times(1));
            loader.verify(() -> NanopubLoader.retrieveNanopubsFromPeer(any(), Mockito.eq("typeC"), any(), any()), Mockito.never());
            loader.verify(() -> NanopubLoader.retrieveNanopubsFromPeer(any(), Mockito.eq("$"), any(), any()), Mockito.never());
        }

        List<String> listed = new ArrayList<>();
        for (Document e : collection("listEntries").find(session, new Document("pubkey", pubkeyHash).append("type", "$"))) {
            listed.add(e.getString("np"));
        }
        assertEquals(List.of(TrustyUriUtils.getArtifactCode(nps.get(0).getUri().stringValue())), listed, "the nanopub of the short list only");
        assertEquals(1, AgentFilter.getRoom(session, pubkeyHash), "the room that is left stays free");
        assertEquals(EntryStatus.loaded.getValue(),
                one(Collection.ACCOUNTS.toString(), new Document("agent", "A")).getString("status"));
    }

    /**
     * A list is loaded from every peer whose copy holds other nanopubs than this registry's, so
     * that a peer that lacks some, being behind or stale, leaves no gap that nothing fills later
     * (issue #266). Each peer is asked for what comes after the list as it stands by then, and a
     * peer whose list ends in the same checksum is not asked at all. A peer that does not report
     * checksums, as before this change, is asked as well.
     */
    @Test
    void loadFullTakesAListFromEveryPeerWhoseCopyDiffers() throws Exception {
        List<Nanopub> nps = seedAccountOfTwoNanopubsToLoad();
        String pubkeyHash = Utils.getHash(RegistryDB.getPubkey(nps.getFirst()));

        String afterFirst = NanopubUtils.updateXorChecksum(nps.get(0).getUri(), NanopubUtils.INIT_CHECKSUM);
        String afterBoth = NanopubUtils.updateXorChecksum(nps.get(1).getUri(), afterFirst);
        Map<String, Map<String, NanopubLoader.PeerList>> peerLists = new LinkedHashMap<>();
        peerLists.put(PEER_A, Map.of("$", new NanopubLoader.PeerList(1, afterFirst)));
        peerLists.put(PEER_B, Map.of("$", new NanopubLoader.PeerList(2, null)));
        peerLists.put(PEER_C, Map.of("$", new NanopubLoader.PeerList(2, afterBoth)));

        try (MockedStatic<NanopubLoader> loader = mockStatic(NanopubLoader.class, Mockito.CALLS_REAL_METHODS)) {
            loader.when(() -> NanopubLoader.retrieveListsFromPeers(pubkeyHash)).thenReturn(peerLists);
            loader.when(() -> NanopubLoader.retrieveNanopubsFromPeer(Mockito.eq(PEER_A), Mockito.eq("$"), Mockito.eq(pubkeyHash), any()))
                    .thenAnswer(i -> Stream.of(new MaybeNanopub(nps.get(0))));
            loader.when(() -> NanopubLoader.retrieveNanopubsFromPeer(Mockito.eq(PEER_B), Mockito.eq("$"), Mockito.eq(pubkeyHash), any()))
                    .thenAnswer(i -> Stream.of(new MaybeNanopub(nps.get(1))));

            Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());

            loader.verify(() -> NanopubLoader.retrieveNanopubsFromPeer(PEER_A, "$", pubkeyHash, null));
            loader.verify(() -> NanopubLoader.retrieveNanopubsFromPeer(PEER_B, "$", pubkeyHash, afterFirst));
            loader.verify(() -> NanopubLoader.retrieveNanopubsFromPeer(Mockito.eq(PEER_C), any(), any(), any()), Mockito.never());
            loader.verify(() -> NanopubLoader.retrieveNanopubsFromPeers(any(), any(), any()), Mockito.never());
        }

        assertEquals(afterBoth, RegistryDB.getListChecksum(session, pubkeyHash, "$"), "both nanopubs are listed");
        assertEquals(EntryStatus.loaded.getValue(),
                one(Collection.ACCOUNTS.toString(), new Document("agent", "A")).getString("status"));
    }

    private static final String PEER_A = "https://peer-a.example.org/";
    private static final String PEER_B = "https://peer-b.example.org/";
    private static final String PEER_C = "https://peer-c.example.org/";

    /**
     * Seeds an account to load, of the pubkey of two nanopubs of the test suite, and returns
     * the two.
     */
    private List<Nanopub> seedAccountOfTwoNanopubsToLoad() throws Exception {
        prepareLoadingCollections();
        setStatus(ServerStatus.ready);
        List<Nanopub> nps = new ArrayList<>();
        for (String ac : List.of("RArZHDDWzq3MYkBQ5FyWrhJJnfVYuE6Y9BmipJQVLLjNY", "RAjPRftIBK8ZbR2LausQpdsMbI39_eRe07AZwfHTsm2dY")) {
            nps.add(new NanopubImpl(NanopubTestSuite.getLatest().getByArtifactCode(ac).getFirst().toFile()));
        }
        String pubkeyHash = Utils.getHash(RegistryDB.getPubkey(nps.getFirst()));
        fakeEnv.addVariable("REGISTRY_COVERAGE_AGENTS", "viaSetting " + pubkeyHash + ":10").build();
        AgentFilter.init();
        seed(Collection.ACCOUNTS.toString(), new Document("agent", "A").append("pubkey", pubkeyHash)
                .append("status", EntryStatus.toLoad.getValue()));
        seed("lists", new Document("pubkey", pubkeyHash).append("type", "$")
                .append("status", EntryStatus.encountered.getValue()));
        return nps;
    }

    /**
     * A peer whose list cannot be read to the end is passed over when the list of another peer
     * is in. A failing task is run again right away, so a peer that keeps failing would
     * otherwise keep every account from being loaded.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void loadFullPassesOverAPeerWhoseListCannotBeRead(boolean failingPeerFirst) throws Exception {
        List<Nanopub> nps = seedAccountOfTwoNanopubsToLoad();
        String pubkeyHash = Utils.getHash(RegistryDB.getPubkey(nps.getFirst()));
        Map<String, Map<String, NanopubLoader.PeerList>> peerLists = new LinkedHashMap<>();
        for (String peer : failingPeerFirst ? List.of(PEER_A, PEER_B) : List.of(PEER_B, PEER_A)) {
            peerLists.put(peer, Map.of("$", new NanopubLoader.PeerList(2, null)));
        }

        try (MockedStatic<NanopubLoader> loader = mockStatic(NanopubLoader.class, Mockito.CALLS_REAL_METHODS)) {
            loader.when(() -> NanopubLoader.retrieveListsFromPeers(pubkeyHash)).thenReturn(peerLists);
            loader.when(() -> NanopubLoader.retrieveNanopubsFromPeer(Mockito.eq(PEER_A), Mockito.eq("$"), Mockito.eq(pubkeyHash), any()))
                    .thenAnswer(i -> Stream.of(new MaybeNanopub(nps.get(0)), new MaybeNanopub(new java.io.IOException("broken stream"))));
            loader.when(() -> NanopubLoader.retrieveNanopubsFromPeer(Mockito.eq(PEER_B), Mockito.eq("$"), Mockito.eq(pubkeyHash), any()))
                    .thenAnswer(i -> Stream.of(new MaybeNanopub(nps.get(0)), new MaybeNanopub(nps.get(1))));

            Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());
        }

        assertEquals(2, collection("listEntries").countDocuments(session, new Document("pubkey", pubkeyHash).append("type", "$")));
        assertEquals(EntryStatus.loaded.getValue(),
                one(Collection.ACCOUNTS.toString(), new Document("agent", "A")).getString("status"));
    }

    /**
     * If no peer's list can be read to the end, the task fails and is run again, and the account
     * stays to be loaded.
     */
    @Test
    void loadFullFailsWhenNoPeersListCanBeRead() throws Exception {
        List<Nanopub> nps = seedAccountOfTwoNanopubsToLoad();
        String pubkeyHash = Utils.getHash(RegistryDB.getPubkey(nps.getFirst()));
        Map<String, Map<String, NanopubLoader.PeerList>> peerLists = new LinkedHashMap<>();
        peerLists.put(PEER_A, Map.of("$", new NanopubLoader.PeerList(2, null)));
        peerLists.put(PEER_B, Map.of("$", new NanopubLoader.PeerList(2, null)));

        try (MockedStatic<NanopubLoader> loader = mockStatic(NanopubLoader.class, Mockito.CALLS_REAL_METHODS)) {
            loader.when(() -> NanopubLoader.retrieveListsFromPeers(pubkeyHash)).thenReturn(peerLists);
            loader.when(() -> NanopubLoader.retrieveNanopubsFromPeer(any(), Mockito.eq("$"), Mockito.eq(pubkeyHash), any()))
                    .thenAnswer(i -> Stream.of(new MaybeNanopub(nps.get(0)), new MaybeNanopub(new java.io.IOException("broken stream"))));

            assertThrows(AbortingTaskException.class, () -> Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument()));
        }

        assertEquals(EntryStatus.toLoad.getValue(),
                one(Collection.ACCOUNTS.toString(), new Document("agent", "A")).getString("status"));
    }

    // ------------------------------- comparing loaded accounts with the peers (issue #271)

    /**
     * Seeds a loaded account of the pubkey of two nanopubs of the test suite, with the first of
     * them on its list, and a peer to compare with. Returns the two nanopubs.
     */
    private List<Nanopub> seedLoadedAccountHoldingOneOfTwoNanopubs() throws Exception {
        prepareLoadingCollections();
        setStatus(ServerStatus.ready);
        List<Nanopub> nps = new ArrayList<>();
        for (String ac : List.of("RArZHDDWzq3MYkBQ5FyWrhJJnfVYuE6Y9BmipJQVLLjNY", "RAjPRftIBK8ZbR2LausQpdsMbI39_eRe07AZwfHTsm2dY")) {
            nps.add(new NanopubImpl(NanopubTestSuite.getLatest().getByArtifactCode(ac).getFirst().toFile()));
        }
        String pubkeyHash = Utils.getHash(RegistryDB.getPubkey(nps.getFirst()));
        fakeEnv.addVariable("REGISTRY_COVERAGE_AGENTS", "viaSetting " + pubkeyHash + ":10").build();
        AgentFilter.init();
        assertTrue(RegistryDB.loadNanopub(session, nps.get(0), pubkeyHash, "$"));
        seed(Collection.ACCOUNTS.toString(), new Document("agent", "A").append("pubkey", pubkeyHash)
                .append("status", EntryStatus.loaded.getValue()));
        TestUtils.clearStaticFields(Utils.class, Map.of("peerUrls", List.of(PEER_A)));
        return nps;
    }

    private void lookForAComparisonAgain() {
        TestUtils.clearStaticFields(Task.class, Map.of("nextListComparisonAt", 0L));
    }

    private static Date daysAgo(int days) {
        return new Date(System.currentTimeMillis() - days * 24L * 3600 * 1000);
    }

    /**
     * With no account to load, LOAD_FULL compares the lists of a loaded account with the peers'
     * and takes what they lack, as it does for an account it loads. The comparison is recorded,
     * and the account is not compared again before the interval is over: not in the rounds that
     * follow, and not after a restart either, when only the recorded time is left to go by.
     */
    @Test
    void loadFullTakesWhatTheListsOfALoadedAccountLack() throws Exception {
        List<Nanopub> nps = seedLoadedAccountHoldingOneOfTwoNanopubs();
        String pubkeyHash = Utils.getHash(RegistryDB.getPubkey(nps.getFirst()));
        String afterFirst = NanopubUtils.updateXorChecksum(nps.get(0).getUri(), NanopubUtils.INIT_CHECKSUM);
        String afterBoth = NanopubUtils.updateXorChecksum(nps.get(1).getUri(), afterFirst);
        assertEquals(afterFirst, RegistryDB.getListChecksum(session, pubkeyHash, "$"));

        try (MockedStatic<NanopubLoader> loader = mockStatic(NanopubLoader.class, Mockito.CALLS_REAL_METHODS)) {
            loader.when(() -> NanopubLoader.retrieveListsFromPeers(pubkeyHash))
                    .thenReturn(Map.of(PEER_A, Map.of("$", new NanopubLoader.PeerList(2, afterBoth))));
            loader.when(() -> NanopubLoader.retrieveNanopubsFromPeer(PEER_A, "$", pubkeyHash, afterFirst))
                    .thenAnswer(i -> Stream.of(new MaybeNanopub(nps.get(1))));

            Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());

            assertEquals(afterBoth, RegistryDB.getListChecksum(session, pubkeyHash, "$"), "the nanopub the peer has is listed");
            Document comparison = one(Task.LIST_COMPARISONS, new Document("_id", pubkeyHash));
            assertNotNull(comparison, "the comparison is recorded");
            assertEquals(1L, comparison.getLong("added"));
            assertNotNull(queuedTask(Task.RUN_OPTIONAL_LOAD), "the loading cycle goes on");

            Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());
            lookForAComparisonAgain();
            Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());

            loader.verify(() -> NanopubLoader.retrieveListsFromPeers(any()), Mockito.times(1));
        }
    }

    /**
     * The comparison leaves out a list that does not fit as a whole too (issue #287): a peer
     * with a larger quota for the pubkey, or none, holds a list of two more nanopubs where
     * the quota has room for one. Neither that list nor the list of all nanopubs is asked for;
     * the lists that fit still are, so that the long one does not keep them from being compared.
     */
    @Test
    void theComparisonLeavesOutAListThatDoesNotFitAsAWhole() throws Exception {
        List<Nanopub> nps = seedLoadedAccountHoldingOneOfTwoNanopubs();
        String pubkeyHash = Utils.getHash(RegistryDB.getPubkey(nps.getFirst()));
        fakeEnv.addVariable("REGISTRY_COVERAGE_AGENTS", "viaSetting " + pubkeyHash + ":2").build();
        AgentFilter.init();
        TestUtils.clearStaticFields(AgentFilter.class, Map.of("enforceQuota", true));
        String afterFirst = NanopubUtils.updateXorChecksum(nps.get(0).getUri(), NanopubUtils.INIT_CHECKSUM);

        try (MockedStatic<NanopubLoader> loader = mockStatic(NanopubLoader.class, Mockito.CALLS_REAL_METHODS)) {
            loader.when(() -> NanopubLoader.retrieveListsFromPeers(pubkeyHash))
                    .thenReturn(Map.of(PEER_A, Map.of("$", new NanopubLoader.PeerList(3, "all"),
                            "typeA", new NanopubLoader.PeerList(1, "a"), "typeC", new NanopubLoader.PeerList(2, "c"))));
            loader.when(() -> NanopubLoader.retrieveNanopubsFromPeer(Mockito.eq(PEER_A), Mockito.eq("typeA"), Mockito.eq(pubkeyHash), any()))
                    .thenAnswer(i -> Stream.of(new MaybeNanopub(nps.get(0))));
            loader.when(() -> NanopubLoader.retrieveNanopubsFromPeer(any(), Mockito.eq("typeC"), Mockito.eq(pubkeyHash), any()))
                    .thenAnswer(i -> Stream.of(new MaybeNanopub(nps.get(1))));
            loader.when(() -> NanopubLoader.retrieveNanopubsFromPeer(any(), Mockito.eq("$"), Mockito.eq(pubkeyHash), any()))
                    .thenAnswer(i -> Stream.of(new MaybeNanopub(nps.get(1))));

            Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());

            loader.verify(() -> NanopubLoader.retrieveNanopubsFromPeer(any(), Mockito.eq("typeA"), any(), any()), Mockito.times(1));
            loader.verify(() -> NanopubLoader.retrieveNanopubsFromPeer(any(), Mockito.eq("typeC"), any(), any()), Mockito.never());
            loader.verify(() -> NanopubLoader.retrieveNanopubsFromPeer(any(), Mockito.eq("$"), any(), any()), Mockito.never());
            assertEquals(afterFirst, RegistryDB.getListChecksum(session, pubkeyHash, "$"), "nothing of the long list is taken");
            Document comparison = one(Task.LIST_COMPARISONS, new Document("_id", pubkeyHash));
            assertNotNull(comparison, "the comparison is recorded");
            assertEquals(0L, comparison.getLong("added"));
        }
    }

    /**
     * With no account to load, LOAD_FULL also has the stores of the directories among the
     * peers looked at, for what they hold that this registry has not taken from them yet. Not
     * while there are accounts to load.
     */
    @Test
    void loadFullLooksAtTheStoresWhenItHasNothingToLoad() throws Exception {
        seedLoadedAccountHoldingOneOfTwoNanopubs();
        try (MockedStatic<StoreSync> stores = mockStatic(StoreSync.class)) {
            Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());
            stores.verify(() -> StoreSync.next(any()), Mockito.times(1));
        }

        seed(Collection.ACCOUNTS.toString(), new Document("agent", "B").append("pubkey", "b".repeat(64))
                .append("status", EntryStatus.toLoad.getValue()));
        try (MockedStatic<StoreSync> stores = mockStatic(StoreSync.class)) {
            Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());
            stores.verify(() -> StoreSync.next(any()), Mockito.never());
        }
    }

    /**
     * The accounts are compared in turn, the one compared longest ago or never first, and one
     * per round at most: the next one waits, so that the comparisons are spread over the
     * interval.
     */
    @Test
    void loadFullComparesTheAccountComparedLongestAgoAndOneAtATime() throws Exception {
        List<Nanopub> nps = seedLoadedAccountHoldingOneOfTwoNanopubs();
        String pubkeyHash = Utils.getHash(RegistryDB.getPubkey(nps.getFirst()));
        seed(Collection.ACCOUNTS.toString(), new Document("agent", "B").append("pubkey", "neverCompared")
                .append("status", EntryStatus.loaded.getValue()));
        seed(Collection.ACCOUNTS.toString(), new Document("agent", "C").append("pubkey", "notLoaded")
                .append("status", EntryStatus.contested.getValue()));
        seed(Task.LIST_COMPARISONS, new Document("_id", pubkeyHash).append("comparedAt", daysAgo(2)).append("added", 0L));

        try (MockedStatic<NanopubLoader> loader = mockStatic(NanopubLoader.class, Mockito.CALLS_REAL_METHODS)) {
            loader.when(() -> NanopubLoader.retrieveListsFromPeers(any())).thenReturn(Map.of());

            Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());
            Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());

            loader.verify(() -> NanopubLoader.retrieveListsFromPeers("neverCompared"), Mockito.times(1));
            loader.verify(() -> NanopubLoader.retrieveListsFromPeers(any()), Mockito.times(1));
        }
    }

    /**
     * A peer that does not report the checksums of its lists, a version before they were added,
     * is not compared with: it would be asked for its lists every time. With no peer to compare
     * with, nothing is asked for, and the account is recorded as compared all the same, so
     * that the other accounts get their turn.
     */
    @Test
    void loadFullDoesNotCompareWithAPeerThatReportsNoChecksums() throws Exception {
        List<Nanopub> nps = seedLoadedAccountHoldingOneOfTwoNanopubs();
        String pubkeyHash = Utils.getHash(RegistryDB.getPubkey(nps.getFirst()));

        try (MockedStatic<NanopubLoader> loader = mockStatic(NanopubLoader.class, Mockito.CALLS_REAL_METHODS)) {
            loader.when(() -> NanopubLoader.retrieveListsFromPeers(pubkeyHash))
                    .thenReturn(Map.of(PEER_A, Map.of("$", new NanopubLoader.PeerList(2, null))));

            Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());

            loader.verify(() -> NanopubLoader.retrieveNanopubsFromPeer(any(), any(), any(), any()), Mockito.never());
        }

        assertEquals(0L, one(Task.LIST_COMPARISONS, new Document("_id", pubkeyHash)).getLong("added"));
        assertNotNull(queuedTask(Task.RUN_OPTIONAL_LOAD));
    }

    /**
     * An account without nanopubs has empty lists on every peer, and an empty list has no
     * checksum, so there is never anything to compare for it. It must not keep its place at
     * the front of the line: the account behind it gets the next turn, and what its lists
     * lack is taken.
     */
    @Test
    void anAccountWithNothingToCompareDoesNotHoldUpTheOthers() throws Exception {
        List<Nanopub> nps = seedLoadedAccountHoldingOneOfTwoNanopubs();
        String pubkeyHash = Utils.getHash(RegistryDB.getPubkey(nps.getFirst()));
        String afterFirst = NanopubUtils.updateXorChecksum(nps.get(0).getUri(), NanopubUtils.INIT_CHECKSUM);
        String afterBoth = NanopubUtils.updateXorChecksum(nps.get(1).getUri(), afterFirst);
        // Sorts before every pubkey hash, so its turn comes first among those never compared.
        String emptyAccount = "+noNanopubs";
        seed(Collection.ACCOUNTS.toString(), new Document("agent", "B").append("pubkey", emptyAccount)
                .append("status", EntryStatus.loaded.getValue()));

        try (MockedStatic<NanopubLoader> loader = mockStatic(NanopubLoader.class, Mockito.CALLS_REAL_METHODS)) {
            loader.when(() -> NanopubLoader.retrieveListsFromPeers(emptyAccount))
                    .thenReturn(Map.of(PEER_A, Map.of("$", new NanopubLoader.PeerList(0, null))));
            loader.when(() -> NanopubLoader.retrieveListsFromPeers(pubkeyHash))
                    .thenReturn(Map.of(PEER_A, Map.of("$", new NanopubLoader.PeerList(2, afterBoth))));
            loader.when(() -> NanopubLoader.retrieveNanopubsFromPeer(PEER_A, "$", pubkeyHash, afterFirst))
                    .thenAnswer(i -> Stream.of(new MaybeNanopub(nps.get(1))));

            Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());
            assertNotNull(one(Task.LIST_COMPARISONS, new Document("_id", emptyAccount)), "the empty account has had its turn");
            assertEquals(afterFirst, RegistryDB.getListChecksum(session, pubkeyHash, "$"));

            lookForAComparisonAgain();
            Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());

            loader.verify(() -> NanopubLoader.retrieveListsFromPeers(emptyAccount), Mockito.times(1));
            assertEquals(afterBoth, RegistryDB.getListChecksum(session, pubkeyHash, "$"), "the account behind it is compared next");
            assertEquals(1L, one(Task.LIST_COMPARISONS, new Document("_id", pubkeyHash)).getLong("added"));
        }
    }

    private void comparisonWasMinutesAgo(String pubkeyHash, int minutes) {
        collection(Task.LIST_COMPARISONS).updateOne(session, new Document("_id", pubkeyHash),
                new Document("$set", new Document("comparedAt", new Date(System.currentTimeMillis() - minutes * 60_000L))));
        TestUtils.clearStaticFields(Task.class, Map.of("nextAwaitingComparisonAt", 0L));
    }

    /** What a peer reports for a pubkey it has not loaded the account of: no list of all its nanopubs that is loaded. */
    private static final NanopubLoader.PeerList NOT_LOADED = new NanopubLoader.PeerList(0, null, false);

    /**
     * The peers approve a pubkey at about the same time, and until then hold its nanopubs
     * without listing them. The registry that loads the account first finds a peer that has
     * not loaded it, whose lists do not show what it holds. That is not taken for a peer that
     * holds nothing: the lists are compared with that peer's again every few minutes until it
     * has loaded the account, and what it has listed by then is taken.
     */
    @Test
    void loadFullComparesWithAPeerAgainOnceThatPeerHasLoadedTheAccount() throws Exception {
        List<Nanopub> nps = seedAccountOfTwoNanopubsToLoad();
        String pubkeyHash = Utils.getHash(RegistryDB.getPubkey(nps.getFirst()));
        String afterFirst = NanopubUtils.updateXorChecksum(nps.get(0).getUri(), NanopubUtils.INIT_CHECKSUM);
        String afterBoth = NanopubUtils.updateXorChecksum(nps.get(1).getUri(), afterFirst);
        TestUtils.clearStaticFields(Utils.class, Map.of("peerUrls", List.of(PEER_A, PEER_B)));
        lookForAComparisonAgain();
        NanopubLoader.PeerList loadedWithOne = new NanopubLoader.PeerList(1, afterFirst);

        try (MockedStatic<NanopubLoader> loader = mockStatic(NanopubLoader.class, Mockito.CALLS_REAL_METHODS)) {
            // PEER_A has loaded the account and lists one nanopub. PEER_B holds the other one,
            // but has not approved the pubkey yet, and says nothing of a list of all nanopubs.
            loader.when(() -> NanopubLoader.retrieveListsFromPeers(pubkeyHash)).thenReturn(Map.of(
                    PEER_A, Map.of("$", loadedWithOne), PEER_B, Map.of("someList", NOT_LOADED)));
            loader.when(() -> NanopubLoader.retrieveNanopubsFromPeer(Mockito.eq(PEER_A), Mockito.eq("$"), Mockito.eq(pubkeyHash), any()))
                    .thenAnswer(i -> Stream.of(new MaybeNanopub(nps.get(0))));

            Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());

            assertEquals(EntryStatus.loaded.getValue(), one(Collection.ACCOUNTS.toString(), new Document("agent", "A")).getString("status"));
            assertEquals(afterFirst, RegistryDB.getListChecksum(session, pubkeyHash, "$"));
            Document comparison = one(Task.LIST_COMPARISONS, new Document("_id", pubkeyHash));
            assertNotNull(comparison, "the peer that has not loaded the account is on record");
            assertEquals(List.of(PEER_B), comparison.getList("awaitedPeers", String.class));
            Date awaitingSince = comparison.getDate("awaitingSince");
            assertNotNull(awaitingSince);

            // The rounds that follow have no account to load, and no comparison is due yet.
            Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());
            Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());
            loader.verify(() -> NanopubLoader.retrieveListsFromPeers(any()), Mockito.times(1));

            // Five minutes later the peer is still at it: now it has the list, not loaded.
            loader.when(() -> NanopubLoader.retrieveListsFromPeers(pubkeyHash)).thenReturn(Map.of(
                    PEER_A, Map.of("$", loadedWithOne), PEER_B, Map.of("$", NOT_LOADED)));
            comparisonWasMinutesAgo(pubkeyHash, 6);
            Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());

            loader.verify(() -> NanopubLoader.retrieveListsFromPeers(any()), Mockito.times(2));
            comparison = one(Task.LIST_COMPARISONS, new Document("_id", pubkeyHash));
            assertEquals(List.of(PEER_B), comparison.getList("awaitedPeers", String.class));
            assertEquals(awaitingSince, comparison.getDate("awaitingSince"), "the waiting is counted from the load");
            assertEquals(afterFirst, RegistryDB.getListChecksum(session, pubkeyHash, "$"));

            // Another five minutes later it has loaded the account, and lists what it held.
            loader.when(() -> NanopubLoader.retrieveListsFromPeers(pubkeyHash)).thenReturn(Map.of(
                    PEER_A, Map.of("$", loadedWithOne), PEER_B, Map.of("$", new NanopubLoader.PeerList(2, afterBoth))));
            loader.when(() -> NanopubLoader.retrieveNanopubsFromPeer(Mockito.eq(PEER_B), Mockito.eq("$"), Mockito.eq(pubkeyHash), any()))
                    .thenAnswer(i -> Stream.of(new MaybeNanopub(nps.get(1))));
            comparisonWasMinutesAgo(pubkeyHash, 6);
            Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());

            assertEquals(afterBoth, RegistryDB.getListChecksum(session, pubkeyHash, "$"), "what the peer has listed since is taken");
            comparison = one(Task.LIST_COMPARISONS, new Document("_id", pubkeyHash));
            assertEquals(1L, comparison.getLong("added"));
            assertNull(comparison.get("awaitedPeers"), "the comparison is complete");
            assertNull(comparison.get("awaitingSince"));

            // From here on the account is compared once per interval, like every other.
            comparisonWasMinutesAgo(pubkeyHash, 6);
            lookForAComparisonAgain();
            Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());
            loader.verify(() -> NanopubLoader.retrieveListsFromPeers(any()), Mockito.times(3));
        }
    }

    /**
     * When every peer that answers has loaded the account, the load has compared with all
     * there is, and nothing is waited for.
     */
    @Test
    void loadFullWaitsForNoPeerWhenAllHaveLoadedTheAccount() throws Exception {
        List<Nanopub> nps = seedAccountOfTwoNanopubsToLoad();
        String pubkeyHash = Utils.getHash(RegistryDB.getPubkey(nps.getFirst()));

        try (MockedStatic<NanopubLoader> loader = mockStatic(NanopubLoader.class, Mockito.CALLS_REAL_METHODS)) {
            loader.when(() -> NanopubLoader.retrieveListsFromPeers(pubkeyHash))
                    .thenReturn(Map.of(PEER_A, Map.of("$", new NanopubLoader.PeerList(2, null))));
            loader.when(() -> NanopubLoader.retrieveNanopubsFromPeer(Mockito.eq(PEER_A), Mockito.eq("$"), Mockito.eq(pubkeyHash), any()))
                    .thenAnswer(i -> Stream.of(new MaybeNanopub(nps.get(0)), new MaybeNanopub(nps.get(1))));

            Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());
        }

        assertEquals(EntryStatus.loaded.getValue(), one(Collection.ACCOUNTS.toString(), new Document("agent", "A")).getString("status"));
        assertNull(one(Task.LIST_COMPARISONS, new Document("_id", pubkeyHash)));
    }

    /**
     * An awaited peer that does not answer is still awaited: its silence does not say that it
     * has loaded the account.
     */
    @Test
    void anAwaitedPeerThatDoesNotAnswerIsStillAwaited() throws Exception {
        List<Nanopub> nps = seedLoadedAccountHoldingOneOfTwoNanopubs();
        String pubkeyHash = Utils.getHash(RegistryDB.getPubkey(nps.getFirst()));
        Date since = new Date(System.currentTimeMillis() - 3600_000);
        seed(Task.LIST_COMPARISONS, new Document("_id", pubkeyHash).append("comparedAt", since).append("added", 0L)
                .append("awaitedPeers", List.of(PEER_A)).append("awaitingSince", since));
        comparisonWasMinutesAgo(pubkeyHash, 6);

        try (MockedStatic<NanopubLoader> loader = mockStatic(NanopubLoader.class, Mockito.CALLS_REAL_METHODS)) {
            loader.when(() -> NanopubLoader.retrieveListsFromPeers(pubkeyHash)).thenReturn(Map.of());

            Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());

            loader.verify(() -> NanopubLoader.retrieveListsFromPeers(pubkeyHash), Mockito.times(1));
        }

        Document comparison = one(Task.LIST_COMPARISONS, new Document("_id", pubkeyHash));
        assertEquals(List.of(PEER_A), comparison.getList("awaitedPeers", String.class));
        assertEquals(since, comparison.getDate("awaitingSince"));
    }

    /**
     * A peer may never load the account: it need not approve the pubkey. After a comparison
     * interval the waiting ends without another request, and the account is compared once
     * per interval like every other.
     */
    @Test
    void theWaitingForAPeerEndsAfterAComparisonInterval() throws Exception {
        List<Nanopub> nps = seedLoadedAccountHoldingOneOfTwoNanopubs();
        String pubkeyHash = Utils.getHash(RegistryDB.getPubkey(nps.getFirst()));
        seed(Task.LIST_COMPARISONS, new Document("_id", pubkeyHash).append("comparedAt", new Date()).append("added", 0L)
                .append("awaitedPeers", List.of(PEER_A)).append("awaitingSince", daysAgo(2)));
        comparisonWasMinutesAgo(pubkeyHash, 6);
        lookForAComparisonAgain();

        try (MockedStatic<NanopubLoader> loader = mockStatic(NanopubLoader.class, Mockito.CALLS_REAL_METHODS)) {
            Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());
            Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());

            loader.verify(() -> NanopubLoader.retrieveListsFromPeers(any()), Mockito.never());
        }

        Document comparison = one(Task.LIST_COMPARISONS, new Document("_id", pubkeyHash));
        assertNull(comparison.get("awaitedPeers"));
        assertNull(comparison.get("awaitingSince"));
    }

    /**
     * Only a load starts the waiting. The comparison an account gets once per interval finds
     * peers that have not loaded it too, as one that is set up anew has loaded none: waiting
     * for those would have every account compared every few minutes.
     */
    @Test
    void theComparisonOncePerIntervalDoesNotStartToWaitForPeers() throws Exception {
        List<Nanopub> nps = seedLoadedAccountHoldingOneOfTwoNanopubs();
        String pubkeyHash = Utils.getHash(RegistryDB.getPubkey(nps.getFirst()));
        lookForAComparisonAgain();

        try (MockedStatic<NanopubLoader> loader = mockStatic(NanopubLoader.class, Mockito.CALLS_REAL_METHODS)) {
            loader.when(() -> NanopubLoader.retrieveListsFromPeers(pubkeyHash))
                    .thenReturn(Map.of(PEER_A, Map.of("$", NOT_LOADED)));

            Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());
        }

        Document comparison = one(Task.LIST_COMPARISONS, new Document("_id", pubkeyHash));
        assertNotNull(comparison);
        assertNull(comparison.get("awaitedPeers"));
        assertNull(comparison.get("awaitingSince"));
    }

    /**
     * An account that is not loaded any more, because its pubkey lost its approval or reached
     * its quota, takes nothing from the peers, and is not waited for either.
     */
    @Test
    void anAccountThatIsNotLoadedAnyMoreWaitsForNoPeer() throws Exception {
        List<Nanopub> nps = seedLoadedAccountHoldingOneOfTwoNanopubs();
        String pubkeyHash = Utils.getHash(RegistryDB.getPubkey(nps.getFirst()));
        collection(Collection.ACCOUNTS.toString()).updateOne(session, new Document("pubkey", pubkeyHash),
                new Document("$set", new Document("status", EntryStatus.capped.getValue())));
        seed(Task.LIST_COMPARISONS, new Document("_id", pubkeyHash).append("comparedAt", new Date()).append("added", 0L)
                .append("awaitedPeers", List.of(PEER_A)).append("awaitingSince", new Date()));
        comparisonWasMinutesAgo(pubkeyHash, 6);

        try (MockedStatic<NanopubLoader> loader = mockStatic(NanopubLoader.class, Mockito.CALLS_REAL_METHODS)) {
            Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());

            loader.verify(() -> NanopubLoader.retrieveListsFromPeers(any()), Mockito.never());
        }

        assertNull(one(Task.LIST_COMPARISONS, new Document("_id", pubkeyHash)).get("awaitingSince"));
    }

    /**
     * A comparison that goes wrong does not fail LOAD_FULL, which would be run again right away
     * and keep the loading cycle from going on. It is recorded all the same, so that the other
     * accounts get their turn.
     */
    @Test
    void loadFullGoesOnWhenAComparisonFails() throws Exception {
        List<Nanopub> nps = seedLoadedAccountHoldingOneOfTwoNanopubs();
        String pubkeyHash = Utils.getHash(RegistryDB.getPubkey(nps.getFirst()));

        try (MockedStatic<NanopubLoader> loader = mockStatic(NanopubLoader.class, Mockito.CALLS_REAL_METHODS)) {
            loader.when(() -> NanopubLoader.retrieveListsFromPeers(pubkeyHash))
                    .thenReturn(Map.of(PEER_A, Map.of("$", new NanopubLoader.PeerList(2, "differs"))));
            loader.when(() -> NanopubLoader.retrieveNanopubsFromPeer(Mockito.eq(PEER_A), Mockito.eq("$"), Mockito.eq(pubkeyHash), any()))
                    .thenAnswer(i -> Stream.of(new MaybeNanopub(new java.io.IOException("broken stream"))));

            Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());
        }

        assertEquals(0L, one(Task.LIST_COMPARISONS, new Document("_id", pubkeyHash)).getLong("added"));
        assertNotNull(queuedTask(Task.RUN_OPTIONAL_LOAD));
    }

    /**
     * REGISTRY_LIST_COMPARISON_INTERVAL=0 switches the comparisons off.
     */
    @Test
    void loadFullComparesNothingWhenTheComparisonsAreSwitchedOff() throws Exception {
        seedLoadedAccountHoldingOneOfTwoNanopubs();
        fakeEnv.addVariable("REGISTRY_LIST_COMPARISON_INTERVAL", "0").build();

        try (MockedStatic<NanopubLoader> loader = mockStatic(NanopubLoader.class, Mockito.CALLS_REAL_METHODS)) {
            Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());

            loader.verify(() -> NanopubLoader.retrieveListsFromPeers(any()), Mockito.never());
        }
        assertNotNull(queuedTask(Task.RUN_OPTIONAL_LOAD));
    }

    @Test
    void loadFullLeavesACappedAccountWithoutTheMarkAlone() throws Exception {
        prepareLoadingCollections();
        setStatus(ServerStatus.ready);
        seed(Collection.ACCOUNTS.toString(), new Document("agent", "A").append("pubkey", "P")
                .append("status", EntryStatus.capped.getValue()).append("quota", 10));

        Task.runTask(Task.LOAD_FULL, Task.LOAD_FULL.asDocument());

        assertEquals(EntryStatus.capped.getValue(),
                one(Collection.ACCOUNTS.toString(), new Document("agent", "A")).getString("status"));
        assertEquals(List.of(Task.RUN_OPTIONAL_LOAD.name()), queuedActions(), "the full load pass is complete");
    }

}
