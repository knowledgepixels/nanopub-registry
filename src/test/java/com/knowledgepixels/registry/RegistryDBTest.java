package com.knowledgepixels.registry;

import com.knowledgepixels.registry.utils.FakeEnv;
import com.knowledgepixels.registry.utils.TestUtils;
import com.mongodb.MongoTimeoutException;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;
import org.eclipse.rdf4j.model.vocabulary.RDF;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.nanopub.MalformedNanopubException;
import org.nanopub.Nanopub;
import org.nanopub.NanopubCreator;
import org.nanopub.NanopubImpl;
import org.nanopub.testsuite.NanopubTestSuite;
import org.mockito.AdditionalAnswers;
import org.nanopub.vocabulary.NPX;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;

import net.trustyuri.TrustyUriUtils;

import java.io.File;
import java.io.IOException;
import java.util.Calendar;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Testcontainers
class RegistryDBTest {

    private FakeEnv fakeEnv;

    @Container
    private final MongoDBContainer mongoDBContainer = new MongoDBContainer("mongo:7.0.0");

    @BeforeEach
    void setUp() throws NoSuchFieldException, IllegalAccessException {
        fakeEnv = TestUtils.setupFakeEnv();
        TestUtils.setupDBEnv(mongoDBContainer, "nanopubRegistry");
        TestUtils.clearStaticFields(RegistryDB.class, "mongoClient", "mongoDB");
    }

    @AfterEach
    void tearDown() {
        fakeEnv.reset();
    }

    @Test
    void getDBWhenInitialized() {
        RegistryDB.init();
        MongoDatabase db = RegistryDB.getDB();
        RegistryDB.init();
        assertSame(db, RegistryDB.getDB());
    }

    @Test
    void getDBWhenNotInitialized() {
        assertNull(RegistryDB.getDB());
    }

    @Test
    void getClientWhenNotInitialized() {
        assertNull(RegistryDB.getClient());
    }

    @Test
    void getClientWhenInitialized() {
        RegistryDB.init();
        MongoClient client = RegistryDB.getClient();
        assertNotNull(client);
    }

    @Test
    void init() {
        RegistryDB.init();
        assertNotNull(RegistryDB.getClient());
    }

    @Test
    void initWhenAlreadyInitialized() {
        RegistryDB.init();
        MongoClient firstClient = RegistryDB.getClient();
        RegistryDB.init();
        assertSame(firstClient, RegistryDB.getClient());
    }

    /**
     * Puts a client for the test database in place, as a first attempt of {@link RegistryDB#init()}
     * leaves it, with a database whose first command fails as if the server could not be reached.
     */
    private MongoClient clientWhoseFirstCommandFails() {
        MongoClient client = MongoClients.create("mongodb://" + mongoDBContainer.getHost() + ":" + mongoDBContainer.getFirstMappedPort());
        MongoDatabase realDb = client.getDatabase("nanopubRegistry");
        MongoDatabase db = mock(MongoDatabase.class, AdditionalAnswers.delegatesTo(realDb));
        doThrow(new MongoTimeoutException("Timed out while waiting for a server"))
                .doAnswer(invocation -> realDb.runCommand((Bson) invocation.getArgument(0)))
                .when(db).runCommand(any(Bson.class));
        TestUtils.clearStaticFields(RegistryDB.class, Map.of("mongoClient", client, "mongoDB", db, "setUpDone", false));
        return client;
    }

    /**
     * The counter that the last step of {@link RegistryDB#init()} writes, or null if it has not.
     */
    private static Document nanopubCounter(MongoClient client) {
        return client.getDatabase("nanopubRegistry").getCollection("counters").find(new Document("_id", "nanopubs")).first();
    }

    @Test
    void initThatFailedCanBeCalledAgainAndThenFinishes() {
        MongoClient client = clientWhoseFirstCommandFails();

        assertThrows(MongoTimeoutException.class, RegistryDB::init);
        assertNull(nanopubCounter(client), "nothing is set up yet");

        RegistryDB.init();
        assertSame(client, RegistryDB.getClient(), "the client of the first attempt is kept");
        assertNotNull(nanopubCounter(client), "the rest of the setup has run");
    }

    @Test
    void initUntilDoneTriesAgainAfterAFailure() {
        MongoClient client = clientWhoseFirstCommandFails();

        RegistryDB.initUntilDone();

        assertSame(client, RegistryDB.getClient());
        assertNotNull(nanopubCounter(client));
    }

    @Test
    void theWaitAfterAFailureDoublesUpToALimit() {
        assertEquals(1000, RegistryDB.retryDelayMs(1));
        assertEquals(2000, RegistryDB.retryDelayMs(2));
        assertEquals(16_000, RegistryDB.retryDelayMs(5));
        assertEquals(30_000, RegistryDB.retryDelayMs(6));
        assertEquals(30_000, RegistryDB.retryDelayMs(1000));
        assertEquals(1000, RegistryDB.retryDelayMs(0));
    }

    @Test
    void renameWhenOriginalNotExists() {
        RegistryDB.init();

        String originalCollectionName = "testCollection";
        String newCollectionName = "renamedCollection";

        assertFalse(RegistryDB.hasCollection(originalCollectionName));
        assertFalse(RegistryDB.hasCollection(newCollectionName));

        RegistryDB.rename(originalCollectionName, newCollectionName);
        assertFalse(RegistryDB.hasCollection(originalCollectionName));
        assertFalse(RegistryDB.hasCollection(newCollectionName));
    }

    @Test
    void renameWhenNewNotExists() {
        RegistryDB.init();

        ClientSession session = RegistryDB.getClient().startSession();
        String originalCollectionName = "testCollection";
        String newCollectionName = "renamedCollection";

        RegistryDB.insert(session, originalCollectionName, new Document("_id", "testKey"));
        assertTrue(RegistryDB.hasCollection(originalCollectionName));

        RegistryDB.rename(originalCollectionName, newCollectionName);
        assertFalse(RegistryDB.hasCollection(originalCollectionName));
        assertTrue(RegistryDB.hasCollection(newCollectionName));
    }

    @Test
    void renameWhenNewAlreadyExists() {
        RegistryDB.init();

        ClientSession session = RegistryDB.getClient().startSession();
        String originalCollectionName = "testCollection";
        String newCollectionName = "renamedCollection";

        RegistryDB.insert(session, originalCollectionName, new Document("_id", "testKey"));
        RegistryDB.insert(session, newCollectionName, new Document("_id", "testKey"));
        assertTrue(RegistryDB.hasCollection(originalCollectionName));
        assertTrue(RegistryDB.hasCollection(newCollectionName));

        RegistryDB.rename(originalCollectionName, newCollectionName);
        assertFalse(RegistryDB.hasCollection(originalCollectionName));
        assertTrue(RegistryDB.hasCollection(newCollectionName));
    }

    @Test
    void dropLoadingCollections() {
        RegistryDB.init();

        ClientSession session = RegistryDB.getClient().startSession();
        RegistryDB.insert(session, "trustPaths_loading", new Document("_id", "$"));
        RegistryDB.insert(session, "accounts_loading", new Document("_id", "testKey"));
        RegistryDB.insert(session, "trustPaths", new Document("_id", "$"));

        RegistryDB.dropLoadingCollections();

        assertFalse(RegistryDB.hasCollection("trustPaths_loading"));
        assertFalse(RegistryDB.hasCollection("accounts_loading"));
        // The live collections of the previous cycle stay in place and keep being served:
        assertTrue(RegistryDB.hasCollection("trustPaths"));
    }

    @Test
    void dropLoadingCollectionsWhenNoneExist() {
        RegistryDB.init();

        assertFalse(RegistryDB.hasCollection("trustPaths_loading"));

        RegistryDB.dropLoadingCollections();
        assertFalse(RegistryDB.hasCollection("trustPaths_loading"));
    }

    @Test
    void promoteLoadingCollections() {
        RegistryDB.init();

        ClientSession session = RegistryDB.getClient().startSession();
        RegistryDB.insert(session, "trustPaths", new Document("_id", "outdated"));
        RegistryDB.insert(session, "trustPaths_loading", new Document("_id", "$"));
        RegistryDB.insert(session, "accounts_loading", new Document("_id", "testKey"));
        RegistryDB.insert(session, "agents_loading", new Document("_id", "testKey"));
        RegistryDB.insert(session, "endorsements_loading", new Document("_id", "testKey"));

        RegistryDB.promoteLoadingCollections();

        for (String loadingCollectionName : new String[]{"trustPaths_loading", "accounts_loading", "agents_loading", "endorsements_loading"}) {
            assertFalse(RegistryDB.hasCollection(loadingCollectionName));
        }
        for (String liveCollectionName : new String[]{"trustPaths", "accounts", "agents", "endorsements"}) {
            assertTrue(RegistryDB.hasCollection(liveCollectionName));
        }
        assertNotNull(RegistryDB.collection("trustPaths").find(session, new Document("_id", "$")).first());
        assertNull(RegistryDB.collection("trustPaths").find(session, new Document("_id", "outdated")).first());
    }

    @Test
    void getPubkey() throws MalformedNanopubException, IOException {
        File file = NanopubTestSuite.getLatest().getByArtifactCode("RArZHDDWzq3MYkBQ5FyWrhJJnfVYuE6Y9BmipJQVLLjNY").getFirst().toFile();
        Nanopub nanopub = new NanopubImpl(file);
        String pubkey = RegistryDB.getPubkey(nanopub);
        assertNotNull(pubkey);
        assertEquals("MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAyh/JXpQoR8t9THhrBraTIvPVnlky+1p/Cr1J3VpUtaslV/6j9qgHhGc92g1BZ93DnUmiB+peSAwmva/OWZXsKxuYOTeIGFqwtBv9V91WSoXGRK4SJGVbj6kVK15CPH2qjls29ZWzTwskyIm9u7Gpscm28TR81v+qCzDMTIWB2zQzn6DDcyFJ3zaCrwAc3DhbLtbteZaC56gHfKTPu/ko+gXbzXVvgOkgvUwa3HB7EBdDaxDiM9LpYidV72AUhIgIpFCkrZMWklSTDCKK9Gp6VnDe1Lzr7JZyFR1liA0C6DntX4ZtZOzL7XMTZIM+yseJ6MrdIwiaunBV1Nr3C08SFwIDAQAB", pubkey);
    }

    @Test
    void getPubkeyWithInvalidNanopub() throws MalformedNanopubException, IOException {
        File file = NanopubTestSuite.getLatest().getByArtifactCode("RAeUPiCKlke8Pw9wYbqIESyBqFJM5UDSkx4uF9kkRfCh0").getFirst().toFile();
        Nanopub nanopub = new NanopubImpl(file);
        String pubkey = RegistryDB.getPubkey(nanopub);
        assertNull(pubkey);
    }

    @Test
    void increaseStateCounter() {
        RegistryDB.init();
        MongoClient client = RegistryDB.getClient();
        ClientSession session = client.startSession();
        long counterValue = 0L;

        assertNull(RegistryDB.getValue(session, Collection.SERVER_INFO.toString(), "trustStateCounter"));

        RegistryDB.increaseStateCounter(session);
        Object retrievedCounterValue = RegistryDB.getValue(session, Collection.SERVER_INFO.toString(), "trustStateCounter");
        assertEquals(counterValue, retrievedCounterValue);

        counterValue++;
        RegistryDB.increaseStateCounter(session);

        retrievedCounterValue = RegistryDB.getValue(session, Collection.SERVER_INFO.toString(), "trustStateCounter");
        assertEquals(counterValue, retrievedCounterValue);
    }

    @Test
    void hasWithElementName() {
        RegistryDB.init();
        MongoClient client = RegistryDB.getClient();
        ClientSession session = client.startSession();
        String collectionName = "testCollection";

        assertFalse(RegistryDB.has(session, collectionName, "testKey"));

        RegistryDB.insert(session, collectionName, new Document("_id", "testKey"));
        assertTrue(RegistryDB.has(session, collectionName, "testKey"));
    }

    @Test
    void hasWithDocument() {
        RegistryDB.init();
        MongoClient client = RegistryDB.getClient();
        ClientSession session = client.startSession();
        String collectionName = "testCollection";

        Document doc = new Document("_id", "testKey");
        assertFalse(RegistryDB.has(session, collectionName, doc));

        RegistryDB.insert(session, collectionName, doc);
        assertTrue(RegistryDB.has(session, collectionName, doc));
    }

    @Test
    void hasCollection() {
        RegistryDB.init();
        assertTrue(RegistryDB.hasCollection(Collection.NANOPUBS.toString()));
        assertFalse(RegistryDB.hasCollection("nonExistingCollection"));
    }

    @Test
    void get() {
        RegistryDB.init();
        ClientSession session = RegistryDB.getClient().startSession();
        String collectionName = "testCollection";

        Document doc = new Document("_id", "testKey");
        MongoCursor<Document> cursor = RegistryDB.get(session, collectionName, doc);
        assertFalse(cursor.hasNext());

        RegistryDB.insert(session, collectionName, doc);
        cursor = RegistryDB.get(session, collectionName, doc);
        assertTrue(cursor.hasNext());
        assertEquals(doc, cursor.next());
    }

    @Test
    void getValue() {
        RegistryDB.init();
        ClientSession session = RegistryDB.getClient().startSession();
        String collectionName = "testCollection";

        MongoCollection<Document> collection = RegistryDB.collection(collectionName);
        Object value = RegistryDB.getValue(session, collectionName, "testKey");
        assertNull(value);

        collection.insertOne(new Document("_id", "testKey").append("value", "testValue"));
        value = RegistryDB.getValue(session, collectionName, "testKey");
        assertEquals("testValue", value);
    }

    @Test
    void setValue() {
        RegistryDB.init();
        ClientSession session = RegistryDB.getClient().startSession();
        String collectionName = "testCollection";

        MongoCollection<Document> collection = RegistryDB.collection(collectionName);
        collection.insertOne(new Document("_id", "testKey").append("value", "testValue"));
        Object value = RegistryDB.getValue(session, collectionName, "testKey");
        assertEquals("testValue", value);

        RegistryDB.setValue(session, collectionName, "testKey", "newValue");
        value = RegistryDB.getValue(session, collectionName, "testKey");
        assertEquals("newValue", value);
    }

    @Test
    void insert() {
        RegistryDB.init();
        ClientSession session = RegistryDB.getClient().startSession();
        String collectionName = "testCollection";

        Object value = RegistryDB.getValue(session, collectionName, "testKey");
        assertNull(value);

        Document doc = new Document("_id", "testKey").append("value", "testValue");
        RegistryDB.insert(session, collectionName, doc);
        assertTrue(RegistryDB.hasCollection(collectionName));
        value = RegistryDB.getValue(session, collectionName, "testKey");
        assertEquals("testValue", value);
    }

    @Test
    void set() {
        RegistryDB.init();
        ClientSession session = RegistryDB.getClient().startSession();
        String collectionName = "testCollection";

        Document doc = new Document("_id", "testKey").append("value", "testValue");
        RegistryDB.insert(session, collectionName, doc);
        assertEquals("testValue", RegistryDB.getValue(session, collectionName, "testKey"));

        RegistryDB.set(session, collectionName, new Document("_id", "testKey").append("value", "newValue"));
        assertEquals("newValue", RegistryDB.getValue(session, collectionName, "testKey"));

        RegistryDB.set(session, collectionName, new Document("_id", "anotherKey").append("value", "newValue"));
        // this shouldn't update anything as 'anotherKey' didn't exist before
        assertNull(RegistryDB.getValue(session, collectionName, "anotherKey"));
    }

    @Test
    void isSet() {
        RegistryDB.init();
        ClientSession session = RegistryDB.getClient().startSession();
        String collectionName = "testCollection";

        assertFalse(RegistryDB.isSet(session, collectionName, "testKey"));

        Document doc = new Document("_id", "testKey").append("value", true);
        RegistryDB.insert(session, collectionName, doc);
        assertTrue(RegistryDB.isSet(session, collectionName, "testKey"));
    }

    @Test
    void getOne() {
        RegistryDB.init();
        ClientSession session = RegistryDB.getClient().startSession();
        String collectionName = "testCollection";

        Document doc1 = new Document("value", "testValue").append("otherField", 10);
        Document doc2 = new Document("value", "testValue").append("otherField", 20);
        Document doc3 = new Document("val", "moreDifferentValue");

        RegistryDB.insert(session, collectionName, doc1);
        RegistryDB.insert(session, collectionName, doc2);
        RegistryDB.insert(session, collectionName, doc3);

        Document retrieved = RegistryDB.getOne(session, collectionName, new Document().append("value", "anotherValue"));
        assertNull(retrieved);

        retrieved = RegistryDB.getOne(session, collectionName, new Document().append("value", "testValue"));
        assertTrue(retrieved.equals(doc1) || retrieved.equals(doc2));

        retrieved = RegistryDB.getOne(session, collectionName, new Document().append("val", "moreDifferentValue"));
        assertEquals(doc3, retrieved);
    }

    /**
     * {@code loadNanopub} derives the public key from the signature before running any of
     * the size, timestamp or graph-URI checks, so an unsigned nanopub never reaches them.
     * Those guards are covered against {@code loadNanopubVerified} in
     * {@link RegistryDBLoadNanopubTest}, which is the only way to actually exercise them.
     */
    @Test
    void loadNanopubIgnoresANanopubWithoutAVerifiableSignature() {
        RegistryDB.init();
        ClientSession session = RegistryDB.getClient().startSession();

        Nanopub nanopub = mock(Nanopub.class);
        IRI uri = SimpleValueFactory.getInstance().createIRI("https://w3id.org/np/RA3QeEArKrJhMi5hGQJwjizvDEPKnaM2wME9iuKItk_nE");
        when(nanopub.getUri()).thenReturn(uri);

        assertFalse(RegistryDB.loadNanopub(session, nanopub));
        assertFalse(RegistryDB.has(session, Collection.NANOPUBS.toString(), "RA3QeEArKrJhMi5hGQJwjizvDEPKnaM2wME9iuKItk_nE"),
                "a nanopub without a verifiable pubkey must not be stored");
    }

    @Test
    void loadNanopubAcceptsPastTimestamp() throws MalformedNanopubException, IOException {
        RegistryDB.init();
        ClientSession session = RegistryDB.getClient().startSession();

        // simple1.trig has dc:created "2014-07-24T18:05:11+01:00" — well in the past
        File file = NanopubTestSuite.getLatest().getByArtifactCode("RArZHDDWzq3MYkBQ5FyWrhJJnfVYuE6Y9BmipJQVLLjNY").getFirst().toFile();
        Nanopub nanopub = new NanopubImpl(file);

        assertNotNull(nanopub.getCreationTime());
        assertTrue(RegistryDB.loadNanopub(session, nanopub));
    }

    @Test
    void isInitialized() {
        RegistryDB.init();
        ClientSession session = RegistryDB.getClient().startSession();
        assertFalse(RegistryDB.isInitialized(session));

        // TODO implement the rest of the test when initialization flag is set in the DB - after tasks are executed
    }

    @Test
    void getMaxValue() {
        RegistryDB.init();
        ClientSession session = RegistryDB.getClient().startSession();
        String collectionName = "testCollection";

        Document doc1 = new Document("value", 10);
        Document doc2 = new Document("value", 20);

        RegistryDB.insert(session, collectionName, doc1);
        RegistryDB.insert(session, collectionName, doc2);

        Object retrieved = RegistryDB.getMaxValue(session, collectionName, "value");
        assertEquals(20, retrieved);

        retrieved = RegistryDB.getMaxValue(session, collectionName, "nonExistingField");
        assertNull(retrieved);
    }

    @Test
    void getMaxValueDocument() {
        RegistryDB.init();
        ClientSession session = RegistryDB.getClient().startSession();
        String collectionName = "testCollection";

        Document doc1 = new Document("value", 10).append("position", 1);
        Document doc2 = new Document("value", 10).append("position", 2);
        Document doc3 = new Document("value", 10).append("position", 5);

        RegistryDB.insert(session, collectionName, doc1);
        RegistryDB.insert(session, collectionName, doc2);
        RegistryDB.insert(session, collectionName, doc3);

        Document retrieved = RegistryDB.getMaxValueDocument(session, collectionName, new Document().append("value", 10), "position");
        assertEquals(doc3, retrieved);
    }

    @Test
    void recordHash() {
        RegistryDB.init();
        ClientSession session = RegistryDB.getClient().startSession();

        String valueToBeHashed = "testValue";
        String expectedHash = Utils.getHash(valueToBeHashed);

        RegistryDB.recordHash(session, valueToBeHashed);
        assertEquals(expectedHash, RegistryDB.collection("hashes").find(new Document().append("value", valueToBeHashed)).first().getString("hash"));
    }

    @Test
    void unhash() {
        RegistryDB.init();
        ClientSession session = RegistryDB.getClient().startSession();

        String valueToBeHashed = "testValue";
        String valueHashed = Utils.getHash(valueToBeHashed);

        RegistryDB.insert(session, "hashes", new Document("value", valueToBeHashed).append("hash", valueHashed));
        String retrievedValue = RegistryDB.unhash(valueHashed);
        assertEquals(valueToBeHashed, retrievedValue);

        String nonExistingHash = Utils.getHash("anotherValue");
        retrievedValue = RegistryDB.unhash(nonExistingHash);
        assertNull(retrievedValue);
    }

    @Test
    void recordHashIsIdempotent() {
        RegistryDB.init();
        ClientSession session = RegistryDB.getClient().startSession();

        String value = "testPubkey";
        String expectedHash = Utils.getHash(value);

        // Call twice — should not throw, and result in exactly one document
        RegistryDB.recordHash(session, value);
        RegistryDB.recordHash(session, value);

        long count = RegistryDB.collection("hashes").countDocuments(session, new Document("value", value));
        assertEquals(1, count);
        assertEquals(expectedHash, RegistryDB.collection("hashes").find(new Document("value", value)).first().getString("hash"));
    }

    @Test
    void buildChecksumFallbacksReturnsNullForEmptyList() {
        RegistryDB.init();
        ClientSession session = RegistryDB.getClient().startSession();

        assertNull(RegistryDB.buildChecksumFallbacks(session, "nonexistent", "nonexistent"));
    }

    @Test
    void buildChecksumFallbacksReturnsLatestChecksum() {
        RegistryDB.init();
        ClientSession session = RegistryDB.getClient().startSession();

        String pubkey = "testpubkey";
        String type = "testtype";

        // Insert a single list entry at position 0
        RegistryDB.insert(session, "listEntries", new Document("pubkey", pubkey).append("type", type)
                .append("position", 0L).append("np", "testac").append("checksum", "abc123").append("invalidated", false));

        String result = RegistryDB.buildChecksumFallbacks(session, pubkey, type);
        assertNotNull(result);
        assertEquals("abc123", result);  // Only the latest, no geometric fallbacks (list too small)
    }

    @Test
    void buildChecksumFallbacksReturnsGeometricPositions() {
        RegistryDB.init();
        ClientSession session = RegistryDB.getClient().startSession();

        String pubkey = "testpubkey2";
        String type = "testtype2";

        // Insert 25 list entries at positions 0-24
        for (int i = 0; i < 25; i++) {
            RegistryDB.insert(session, "listEntries", new Document("pubkey", pubkey).append("type", type)
                    .append("position", (long) i).append("np", "np" + i).append("checksum", "chk" + i).append("invalidated", false));
        }

        String result = RegistryDB.buildChecksumFallbacks(session, pubkey, type);
        assertNotNull(result);
        String[] checksums = result.split(",");

        // Should have: latest (pos 24) and fallback at pos 14 (24-10)
        assertEquals(2, checksums.length);
        assertEquals("chk24", checksums[0]);  // latest
        assertEquals("chk14", checksums[1]);  // 24 - 10
    }

    @Test
    void buildChecksumFallbacksReturnsMultipleFallbacks() {
        RegistryDB.init();
        ClientSession session = RegistryDB.getClient().startSession();

        String pubkey = "testpubkey3";
        String type = "testtype3";

        // Insert 150 list entries at positions 0-149
        for (int i = 0; i < 150; i++) {
            RegistryDB.insert(session, "listEntries", new Document("pubkey", pubkey).append("type", type)
                    .append("position", (long) i).append("np", "np" + i).append("checksum", "chk" + i).append("invalidated", false));
        }

        String result = RegistryDB.buildChecksumFallbacks(session, pubkey, type);
        assertNotNull(result);
        String[] checksums = result.split(",");

        // Should have: latest (pos 149), pos 139 (149-10), pos 49 (149-100)
        assertEquals(3, checksums.length);
        assertEquals("chk149", checksums[0]);
        assertEquals("chk139", checksums[1]);
        assertEquals("chk49", checksums[2]);
    }

    @Test
    void loadNanopubCreatesListEntriesWithAtomicPosition() throws MalformedNanopubException, IOException {
        RegistryDB.init();
        ClientSession session = RegistryDB.getClient().startSession();

        File file = NanopubTestSuite.getLatest().getByArtifactCode("RArZHDDWzq3MYkBQ5FyWrhJJnfVYuE6Y9BmipJQVLLjNY").getFirst().toFile();
        Nanopub nanopub = new NanopubImpl(file);
        String pubkey = RegistryDB.getPubkey(nanopub);
        assertNotNull(pubkey);
        String pubkeyHash = Utils.getHash(pubkey);

        // Load with pubkeyHash and type "$" to trigger addToList
        assertTrue(RegistryDB.loadNanopub(session, nanopub, pubkeyHash, "$"));

        // Verify list entry was created at position 0 (type "$" uses literal "$" as typeHash)
        Document entry = RegistryDB.collection("listEntries").find(session,
                new Document("pubkey", pubkeyHash).append("type", "$").append("position", 0L)).first();
        assertNotNull(entry);
        assertNotNull(entry.getString("checksum"));
        assertFalse(entry.getBoolean("invalidated"));

        // Verify the lists document has maxPosition updated
        Document listDoc = RegistryDB.collection("lists").find(session,
                new Document("pubkey", pubkeyHash).append("type", "$")).first();
        assertNotNull(listDoc);
        assertEquals(0L, listDoc.getLong("maxPosition"));
    }

    @Test
    void loadNanopubVerifiedStoresNanopub() throws MalformedNanopubException, IOException {
        RegistryDB.init();
        ClientSession session = RegistryDB.getClient().startSession();

        File file = NanopubTestSuite.getLatest().getByArtifactCode("RArZHDDWzq3MYkBQ5FyWrhJJnfVYuE6Y9BmipJQVLLjNY").getFirst().toFile();
        Nanopub nanopub = new NanopubImpl(file);
        String pubkey = RegistryDB.getPubkey(nanopub);
        assertNotNull(pubkey);

        // Load via the verified path (skips signature re-verification)
        assertTrue(RegistryDB.loadNanopubVerified(session, nanopub, pubkey, null));

        // Verify nanopub is stored in the database
        String ac = TrustyUriUtils.getArtifactCode(nanopub.getUri().stringValue());
        assertTrue(RegistryDB.has(session, Collection.NANOPUBS.toString(), ac));

        // Verify counter was assigned
        Document doc = RegistryDB.collection(Collection.NANOPUBS.toString()).find(session, new Document("_id", ac)).first();
        assertNotNull(doc);
        assertTrue(doc.getLong("counter") > 0);
        assertEquals(Utils.getHash(pubkey), doc.getString("pubkey"));
    }

    @Test
    void loadNanopubVerifiedMatchesLoadNanopub() throws MalformedNanopubException, IOException {
        RegistryDB.init();
        ClientSession session = RegistryDB.getClient().startSession();

        File file = NanopubTestSuite.getLatest().getByArtifactCode("RArZHDDWzq3MYkBQ5FyWrhJJnfVYuE6Y9BmipJQVLLjNY").getFirst().toFile();
        Nanopub nanopub = new NanopubImpl(file);
        String pubkey = RegistryDB.getPubkey(nanopub);

        // Load via verified path
        assertTrue(RegistryDB.loadNanopubVerified(session, nanopub, pubkey, null));

        String ac = TrustyUriUtils.getArtifactCode(nanopub.getUri().stringValue());
        Document doc = RegistryDB.collection(Collection.NANOPUBS.toString()).find(session, new Document("_id", ac)).first();
        assertNotNull(doc);

        // Verify the stored fields match what loadNanopub would produce
        assertEquals(nanopub.getUri().stringValue(), doc.getString("fullId"));
        assertEquals(Utils.getHash(pubkey), doc.getString("pubkey"));
        assertNotNull(doc.getString("content"));
        assertNotNull(doc.get("jelly"));
    }

    @Test
    void loadNanopubVerifiedSkipsDuplicates() throws MalformedNanopubException, IOException {
        RegistryDB.init();
        ClientSession session = RegistryDB.getClient().startSession();

        File file = NanopubTestSuite.getLatest().getByArtifactCode("RArZHDDWzq3MYkBQ5FyWrhJJnfVYuE6Y9BmipJQVLLjNY").getFirst().toFile();
        Nanopub nanopub = new NanopubImpl(file);
        String pubkey = RegistryDB.getPubkey(nanopub);

        // Load twice — second call should succeed without error
        assertTrue(RegistryDB.loadNanopubVerified(session, nanopub, pubkey, null));
        assertTrue(RegistryDB.loadNanopubVerified(session, nanopub, pubkey, null));

        // Only one document in the collection
        String ac = TrustyUriUtils.getArtifactCode(nanopub.getUri().stringValue());
        assertEquals(1, RegistryDB.collection(Collection.NANOPUBS.toString())
                .countDocuments(session, new Document("_id", ac)));
    }

    /**
     * Builds a minimal trusty nanopub, with the npx:ProtectedNanopub type either in the
     * pubinfo graph (making it a protected nanopub) or in the assertion graph (where it
     * has no such effect).
     */
    private Nanopub buildTestNanopub(boolean protectedTypeInPubinfo) throws Exception {
        NanopubCreator creator = new NanopubCreator("http://example.org/protected-test-np/");
        SimpleValueFactory vf = SimpleValueFactory.getInstance();
        IRI thing = vf.createIRI("http://example.org/thing");
        creator.addAssertionStatement(thing, vf.createIRI("http://www.w3.org/2000/01/rdf-schema#label"), vf.createLiteral("A thing"));
        creator.addProvenanceStatement(vf.createIRI("http://www.w3.org/ns/prov#wasAttributedTo"), thing);
        creator.addPubinfoStatement(vf.createIRI("http://purl.org/dc/terms/description"), vf.createLiteral("Test nanopub"));
        if (protectedTypeInPubinfo) {
            creator.addPubinfoStatement(RDF.TYPE, NPX.PROTECTED_NANOPUB);
        } else {
            creator.addAssertionStatement(thing, RDF.TYPE, NPX.PROTECTED_NANOPUB);
        }
        return creator.finalizeTrustyNanopub();
    }

    @Test
    void loadNanopubVerifiedRejectsProtectedNanopub() throws Exception {
        RegistryDB.init();
        ClientSession session = RegistryDB.getClient().startSession();

        Nanopub nanopub = buildTestNanopub(true);
        assertFalse(RegistryDB.loadNanopubVerified(session, nanopub, "test-pubkey", null));

        String ac = TrustyUriUtils.getArtifactCode(nanopub.getUri().stringValue());
        assertFalse(RegistryDB.has(session, Collection.NANOPUBS.toString(), ac));
    }

    /**
     * A protected nanopub is refused by this instance but a local one would take it, so the
     * refusal is a 403 — the status that sends a publishing client on to the next registry,
     * rather than one that tells it to drop the nanopublication for good (see issue #187).
     */
    @Test
    void loadNanopubOrRejectReportsAProtectedNanopubAsForbidden() throws Exception {
        RegistryDB.init();
        ClientSession session = RegistryDB.getClient().startSession();

        Nanopub nanopub = buildTestNanopub(true);
        NanopubRejectedException ex = assertThrows(NanopubRejectedException.class,
                () -> RegistryDB.loadNanopubOrReject(session, nanopub, "test-pubkey", null));

        assertEquals(403, ex.getStatusCode());
        assertEquals("has type npx:ProtectedNanopub, which is only accepted on local/private instances",
                ex.getMessage());
    }

    @Test
    void loadNanopubVerifiedAcceptsProtectedNanopubOnLocalInstance() throws Exception {
        fakeEnv.addVariable("REGISTRY_LOCAL_INSTANCE", "true").build();
        RegistryDB.init();
        ClientSession session = RegistryDB.getClient().startSession();

        Nanopub nanopub = buildTestNanopub(true);
        assertTrue(RegistryDB.loadNanopubVerified(session, nanopub, "test-pubkey", null));

        String ac = TrustyUriUtils.getArtifactCode(nanopub.getUri().stringValue());
        assertTrue(RegistryDB.has(session, Collection.NANOPUBS.toString(), ac));
    }

    @Test
    void loadNanopubVerifiedAcceptsProtectedTypeOutsidePubinfo() throws Exception {
        RegistryDB.init();
        ClientSession session = RegistryDB.getClient().startSession();

        // npx:ProtectedNanopub only takes effect as a pubinfo type of the nanopub itself
        Nanopub nanopub = buildTestNanopub(false);
        assertTrue(RegistryDB.loadNanopubVerified(session, nanopub, "test-pubkey", null));

        String ac = TrustyUriUtils.getArtifactCode(nanopub.getUri().stringValue());
        assertTrue(RegistryDB.has(session, Collection.NANOPUBS.toString(), ac));
    }

    @Test
    void simpleLoadWithVerifiedPubkeyCreatesListEntries() throws MalformedNanopubException, IOException {
        RegistryDB.init();
        AgentFilter.init();
        ClientSession session = RegistryDB.getClient().startSession();

        File file = NanopubTestSuite.getLatest().getByArtifactCode("RArZHDDWzq3MYkBQ5FyWrhJJnfVYuE6Y9BmipJQVLLjNY").getFirst().toFile();
        Nanopub nanopub = new NanopubImpl(file);
        String pubkey = RegistryDB.getPubkey(nanopub);
        String pubkeyHash = Utils.getHash(pubkey);

        // Seed account so AgentFilter allows this pubkey
        RegistryDB.collection(Collection.ACCOUNTS.toString()).insertOne(session,
                new Document("pubkey", pubkeyHash).append("status", "loaded").append("quota", 10000));

        // Store the nanopub first
        RegistryDB.loadNanopubVerified(session, nanopub, pubkey, null);

        // simpleLoad should create an encountered list entry for unknown pubkeys
        NanopubLoader.simpleLoad(session, nanopub, pubkey);

        // Verify that a list was created for this pubkey (encountered status for unknown pubkey)
        assertTrue(RegistryDB.has(session, "lists",
                new Document("pubkey", pubkeyHash).append("type", NanopubLoader.INTRO_TYPE_HASH)));
    }

    @Test
    void simpleLoadWithVerifiedPubkeyMatchesSimpleLoad() throws MalformedNanopubException, IOException {
        RegistryDB.init();
        AgentFilter.init();
        ClientSession session = RegistryDB.getClient().startSession();

        File file = NanopubTestSuite.getLatest().getByArtifactCode("RArZHDDWzq3MYkBQ5FyWrhJJnfVYuE6Y9BmipJQVLLjNY").getFirst().toFile();
        Nanopub nanopub = new NanopubImpl(file);
        String pubkey = RegistryDB.getPubkey(nanopub);
        String pubkeyHash = Utils.getHash(pubkey);

        // Seed account so AgentFilter allows this pubkey
        RegistryDB.collection(Collection.ACCOUNTS.toString()).insertOne(session,
                new Document("pubkey", pubkeyHash).append("status", "loaded").append("quota", 10000));

        // Store via verified path then simpleLoad with pubkey
        RegistryDB.loadNanopubVerified(session, nanopub, pubkey, null);
        NanopubLoader.simpleLoad(session, nanopub, pubkey);

        // Capture the state created by the verified path
        Document listDoc = RegistryDB.collection("lists").find(session,
                new Document("pubkey", pubkeyHash).append("type", NanopubLoader.INTRO_TYPE_HASH)).first();
        assertNotNull(listDoc);
        assertEquals(EntryStatus.encountered.getValue(), listDoc.getString("status"));
    }

    @Test
    void loadNanopubVerifiedStoresCounter() throws MalformedNanopubException, IOException {
        RegistryDB.init();
        ClientSession session = RegistryDB.getClient().startSession();

        File file = NanopubTestSuite.getLatest().getByArtifactCode("RArZHDDWzq3MYkBQ5FyWrhJJnfVYuE6Y9BmipJQVLLjNY").getFirst().toFile();
        Nanopub nanopub = new NanopubImpl(file);
        String pubkey = RegistryDB.getPubkey(nanopub);

        assertTrue(RegistryDB.loadNanopubVerified(session, nanopub, pubkey, null));

        String ac = TrustyUriUtils.getArtifactCode(nanopub.getUri().stringValue());
        Document doc = RegistryDB.collection(Collection.NANOPUBS.toString()).find(session, new Document("_id", ac)).first();
        assertNotNull(doc);
        assertTrue(doc.getLong("counter") > 0, "counter should be assigned and > 0");
    }

    @Test
    void loadMultipleNanopubsAssignsUniqueCounters() throws MalformedNanopubException, IOException {
        RegistryDB.init();
        ClientSession session = RegistryDB.getClient().startSession();

        File file1 = NanopubTestSuite.getLatest().getByArtifactCode("RArZHDDWzq3MYkBQ5FyWrhJJnfVYuE6Y9BmipJQVLLjNY").getFirst().toFile();
        File file2 = NanopubTestSuite.getLatest().getByArtifactCode("RAjPRftIBK8ZbR2LausQpdsMbI39_eRe07AZwfHTsm2dY").getFirst().toFile();
        Nanopub np1 = new NanopubImpl(file1);
        Nanopub np2 = new NanopubImpl(file2);

        String pubkey1 = RegistryDB.getPubkey(np1);
        String pubkey2 = RegistryDB.getPubkey(np2);
        assertNotNull(pubkey1);
        assertNotNull(pubkey2);
        RegistryDB.loadNanopubVerified(session, np1, pubkey1, null);
        RegistryDB.loadNanopubVerified(session, np2, pubkey2, null);

        String ac1 = TrustyUriUtils.getArtifactCode(np1.getUri().stringValue());
        String ac2 = TrustyUriUtils.getArtifactCode(np2.getUri().stringValue());
        Document doc1 = RegistryDB.collection(Collection.NANOPUBS.toString()).find(session, new Document("_id", ac1)).first();
        Document doc2 = RegistryDB.collection(Collection.NANOPUBS.toString()).find(session, new Document("_id", ac2)).first();
        assertNotNull(doc1, "First nanopub should be stored");
        assertNotNull(doc2, "Second nanopub should be stored");

        long counter1 = doc1.getLong("counter");
        long counter2 = doc2.getLong("counter");
        assertNotEquals(counter1, counter2, "counters must be unique");
        assertTrue(counter2 > counter1, "counters should be monotonically increasing");
    }

    @Test
    void initCounterRecoversFromExistingData() throws MalformedNanopubException, IOException, NoSuchFieldException, IllegalAccessException {
        // First init and load to establish counter=50 in the DB
        RegistryDB.init();
        try (ClientSession session = RegistryDB.getClient().startSession()) {
            // Insert a document directly with a high counter to simulate existing data
            RegistryDB.collection(Collection.NANOPUBS.toString()).insertOne(session,
                    new Document("_id", "RAfakeArtifactCode00000000000000000000000000000")
                            .append("fullId", "http://example.org/fake")
                            .append("counter", 50L)
                            .append("pubkey", "fakepubkeyhash"));
        }

        // Re-init (simulates restart) — should recover from max(counter)
        TestUtils.clearStaticFields(RegistryDB.class, "mongoClient", "mongoDB");
        RegistryDB.init();

        // Load a real nanopub — its counter should be > 50
        try (ClientSession session = RegistryDB.getClient().startSession()) {
            File file = NanopubTestSuite.getLatest().getByArtifactCode("RArZHDDWzq3MYkBQ5FyWrhJJnfVYuE6Y9BmipJQVLLjNY").getFirst().toFile();
            Nanopub nanopub = new NanopubImpl(file);
            String pubkey = RegistryDB.getPubkey(nanopub);
            RegistryDB.loadNanopubVerified(session, nanopub, pubkey, null);

            String ac = TrustyUriUtils.getArtifactCode(nanopub.getUri().stringValue());
            Document doc = RegistryDB.collection(Collection.NANOPUBS.toString()).find(session, new Document("_id", ac)).first();
            assertTrue(doc.getLong("counter") > 50, "counter should be > 50 after recovery from existing data");
        }
    }

    // ------------------------------------------------- trust network hash (#223)

    private static Document trustPath(String id, String agent, String pubkey) {
        return new Document("_id", id).append("type", "primary").append("agent", agent).append("pubkey", pubkey);
    }

    /**
     * The network hash is the trust paths and nothing else, in the line format the trust state
     * hash had while it was computed from them: that is what keeps a registry on this version
     * comparable with one that still reports the old value.
     */
    @Test
    void trustNetworkHashIsTheHashOfTheTrustPathLines() {
        RegistryDB.init();
        try (ClientSession session = RegistryDB.getClient().startSession()) {
            RegistryDB.insert(session, "trustPaths", trustPath("pathB", "agentB", "pkB").append("type", "extended"));
            RegistryDB.insert(session, "trustPaths", trustPath("pathA", "agentA", "pkA"));

            assertEquals(Utils.getHash("pathA (primary)\npathB (extended)\n"), RegistryDB.calculateTrustNetworkHash(session));
        }
    }

    /**
     * Whether an account has been loaded, has reached its quota, or had its quota set by a
     * grant is local to one registry, and two registries with the same trust paths have to
     * report the same network whatever they differ in there.
     */
    @Test
    void trustNetworkHashDoesNotDependOnAccounts() {
        RegistryDB.init();
        try (ClientSession session = RegistryDB.getClient().startSession()) {
            RegistryDB.insert(session, "trustPaths", trustPath("pathA", "agentA", "pkA"));
            RegistryDB.insert(session, "trustPaths", trustPath("pathB", "agentB", "pkB"));
            String pathsOnly = RegistryDB.calculateTrustNetworkHash(session);

            RegistryDB.insert(session, Collection.ACCOUNTS.toString(),
                    new Document("agent", "agentA").append("pubkey", "pkA").append("status", EntryStatus.capped.getValue())
                            .append("quota", 20000));
            // The path of an account that is still loading counts as well: the network is the
            // same network before and after its nanopublications have arrived.
            RegistryDB.insert(session, Collection.ACCOUNTS.toString(),
                    new Document("agent", "agentB").append("pubkey", "pkB").append("status", EntryStatus.toLoad.getValue()));

            assertEquals(pathsOnly, RegistryDB.calculateTrustNetworkHash(session));
        }
    }

    @Test
    void trustNetworkHashIsAbsentWithoutTrustPaths() {
        RegistryDB.init();
        try (ClientSession session = RegistryDB.getClient().startSession()) {
            assertNull(RegistryDB.calculateTrustNetworkHash(session),
                    "a registry that computes no trust network has no network hash to compare");
        }
    }

    // --------------------------------------------------- trust state hash (#223)

    private static Document publishedAccount(String agent, String pubkey) {
        return new Document()
                .append("pubkey", pubkey)
                .append("agent", agent)
                .append("name", "Name of " + agent)
                .append("nameCreatedAt", new java.util.Date(1700000000000L))
                .append("introNanopub", "https://w3id.org/np/RAintro" + pubkey)
                .append("status", EntryStatus.loaded.getValue())
                .append("depth", 2)
                .append("pathCount", 1)
                .append("ratio", 0.25)
                .append("quota", 1000);
    }

    private static Document publishedEdge(String fromAgent, String toAgent, String via) {
        return new Document()
                .append("fromAgent", fromAgent).append("fromPubkey", "pk" + fromAgent)
                .append("toAgent", toAgent).append("toPubkey", "pk" + toAgent)
                .append("viaNanopub", via);
    }

    @Test
    void trustStateHashDoesNotDependOnTheOrderOfItsInput() {
        Document a = publishedAccount("agentA", "pkagentA");
        Document b = publishedAccount("agentB", "pkagentB");
        Document e1 = publishedEdge("agentA", "agentB", "https://w3id.org/np/RA1");
        Document e2 = publishedEdge("agentB", "agentA", "https://w3id.org/np/RA2");

        assertEquals(RegistryDB.calculateTrustStateHash(java.util.List.of(a, b), java.util.List.of(e1, e2)),
                RegistryDB.calculateTrustStateHash(java.util.List.of(b, a), java.util.List.of(e2, e1)));
    }

    /**
     * Every value a snapshot publishes has to move the hash, because a value that does not is
     * a published change no consumer is told about. Each of these was such a gap at some
     * point: the status (issue #119, capped accounts), the quota (grants), and the ratio,
     * which a change to the scoring moved on a registry that then kept serving the old
     * snapshot.
     */
    @Test
    void trustStateHashChangesWithEveryPublishedValue() {
        java.util.List<Document> edges = java.util.List.of(publishedEdge("agentA", "agentB", "https://w3id.org/np/RA1"));
        String base = RegistryDB.calculateTrustStateHash(java.util.List.of(publishedAccount("agentA", "pkagentA")), edges);

        java.util.Map<String, Object> changes = new java.util.LinkedHashMap<>();
        changes.put("status", EntryStatus.capped.getValue());
        changes.put("depth", 3);
        changes.put("pathCount", 2);
        changes.put("ratio", 0.2500000001);
        changes.put("quota", 1001);
        changes.put("name", "Another name");
        changes.put("nameCreatedAt", new java.util.Date(1700000000001L));
        changes.put("introNanopub", "https://w3id.org/np/RAother");
        for (java.util.Map.Entry<String, Object> change : changes.entrySet()) {
            Document account = publishedAccount("agentA", "pkagentA").append(change.getKey(), change.getValue());
            assertNotEquals(base, RegistryDB.calculateTrustStateHash(java.util.List.of(account), edges),
                    "a changed " + change.getKey() + " has to change the hash");
        }

        assertNotEquals(base, RegistryDB.calculateTrustStateHash(
                        java.util.List.of(publishedAccount("agentA", "pkagentA"), publishedAccount("agentB", "pkagentB")), edges),
                "an added account has to change the hash");
        assertNotEquals(base, RegistryDB.calculateTrustStateHash(
                        java.util.List.of(publishedAccount("agentA", "pkagentA")), java.util.List.of()),
                "a removed edge has to change the hash");
        assertNotEquals(base, RegistryDB.calculateTrustStateHash(java.util.List.of(publishedAccount("agentA", "pkagentA")),
                        java.util.List.of(publishedEdge("agentA", "agentB", "https://w3id.org/np/RA2"))),
                "an edge resting on another nanopublication has to change the hash");
    }

    /**
     * Accounts the trust calculation did not score ({@code skipped}, {@code contested}) carry
     * no ratio, path count or quota, and an account can lack a name and an introduction.
     */
    @Test
    void trustStateHashAcceptsMissingValues() {
        Document bare = new Document("pubkey", "pkA").append("agent", "agentA").append("status", EntryStatus.skipped.getValue());
        Document scored = publishedAccount("agentA", "pkA");

        String hash = RegistryDB.calculateTrustStateHash(java.util.List.of(bare), java.util.List.of());
        assertNotNull(hash);
        assertNotEquals(hash, RegistryDB.calculateTrustStateHash(java.util.List.of(scored), java.util.List.of()));
        // A whole number is the same value whether the database hands it back as int or long.
        assertEquals(RegistryDB.calculateTrustStateHash(java.util.List.of(scored), java.util.List.of()),
                RegistryDB.calculateTrustStateHash(java.util.List.of(publishedAccount("agentA", "pkA").append("quota", 1000L)), java.util.List.of()));
    }

    /**
     * A name is free text. Whatever it contains, it must not be possible to read one
     * account's values as another's.
     */
    @Test
    void trustStateHashKeepsValuesApartWhateverANameContains() {
        Document tricky = publishedAccount("agentA", "pkA").append("name", "x\",\"https://w3id.org/np/RAfake")
                .append("introNanopub", null);
        Document plain = publishedAccount("agentA", "pkA").append("name", "x").append("nameCreatedAt", null)
                .append("introNanopub", "https://w3id.org/np/RAfake");

        assertNotEquals(RegistryDB.calculateTrustStateHash(java.util.List.of(tricky), java.util.List.of()),
                RegistryDB.calculateTrustStateHash(java.util.List.of(plain), java.util.List.of()));
    }

}
