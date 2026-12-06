package com.knowledgepixels.registry;

import com.knowledgepixels.registry.utils.FakeEnv;
import com.knowledgepixels.registry.utils.TestUtils;
import com.mongodb.client.ClientSession;
import org.apache.http.HttpEntity;
import org.apache.http.HttpVersion;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpRequestBase;
import org.apache.http.client.methods.HttpUriRequest;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.message.BasicHeader;
import org.apache.http.message.BasicStatusLine;
import org.bson.Document;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.nanopub.NanopubUtils;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static com.knowledgepixels.registry.RegistryDB.collection;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/**
 * Following a directory of stores: what is put on record of the stores it lists, and what
 * that costs in requests.
 */
@Testcontainers
class StoreDirectoriesTest {

    private static final String DIR = "https://stores.example.org/";
    private static final String STORE_A = DIR + "r/a/";
    private static final String STORE_B = DIR + "r/b/";
    private static final String PK1 = "1".repeat(64);
    private static final String PK2 = "2".repeat(64);
    private static final String PK3 = "3".repeat(64);

    @Container
    private final MongoDBContainer mongoDBContainer = new MongoDBContainer("mongo:7.0.0");

    private FakeEnv fakeEnv;
    private ClientSession session;
    private MockedStatic<NanopubUtils> httpMock;

    /**
     * What the fake directory host answers, by URL, and the requests it got.
     */
    private final Map<String, Function<HttpUriRequest, CloseableHttpResponse>> answers = new HashMap<>();
    private final List<String> requests = new ArrayList<>();
    private int requestsAnswered304 = 0;

    @BeforeEach
    void setUp() throws Exception {
        fakeEnv = TestUtils.setupFakeEnv();
        TestUtils.setupDBEnv(mongoDBContainer, "nanopubRegistryTest");
        TestUtils.clearStaticFields(RegistryDB.class, "mongoClient", "mongoDB");
        RegistryDB.init();
        session = RegistryDB.getClient().startSession();
        StoreDirectories.forgetAll();

        CloseableHttpClient client = mock(CloseableHttpClient.class);
        when(client.execute(any(HttpUriRequest.class))).thenAnswer(invocation -> {
            HttpUriRequest request = invocation.getArgument(0);
            String url = request.getURI().toString();
            requests.add(url);
            Function<HttpUriRequest, CloseableHttpResponse> answer = answers.get(url);
            return answer == null ? response(404, "not found") : answer.apply(request);
        });
        httpMock = mockStatic(NanopubUtils.class, CALLS_REAL_METHODS);
        httpMock.when(NanopubUtils::getHttpClient).thenReturn(client);
    }

    @AfterEach
    void tearDown() throws Exception {
        httpMock.close();
        if (session != null) {
            session.close();
        }
        StoreDirectories.forgetAll();
        TestUtils.cleanupDataDir();
        fakeEnv.reset();
    }

    // ------------------------------------------------------------------ the fake host

    private static CloseableHttpResponse response(int status, String body, String... headers) {
        CloseableHttpResponse resp = mock(CloseableHttpResponse.class);
        when(resp.getStatusLine()).thenReturn(new BasicStatusLine(HttpVersion.HTTP_1_1, status, "Reason"));
        for (int i = 0; i < headers.length; i += 2) {
            when(resp.getFirstHeader(headers[i])).thenReturn(new BasicHeader(headers[i], headers[i + 1]));
        }
        HttpEntity entity = mock(HttpEntity.class);
        when(resp.getEntity()).thenReturn(entity);
        try {
            when(entity.getContent()).thenAnswer(i -> new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
        } catch (java.io.IOException ex) {
            throw new RuntimeException(ex);
        }
        return resp;
    }

    private static String store(String name, String checksum) {
        return "{\"name\":\"" + name + "\",\"path\":\"r/" + name + "/\",\"storeChecksum\":\"" + checksum + "\",\"nanopubCount\":3}";
    }

    /**
     * Has the directory list the given stores, with an ETag that it answers 304 to.
     */
    private void directoryLists(String etag, String... stores) {
        String json = "{\"status\":\"ready\",\"isReadOnly\":true,\"isDirectory\":true,\"stores\":[" + String.join(",", stores) + "]}";
        answers.put(DIR + ".json", request -> {
            var ifNoneMatch = request.getFirstHeader("If-None-Match");
            if (etag != null && ifNoneMatch != null && etag.equals(ifNoneMatch.getValue())) {
                requestsAnswered304++;
                return response(304, "");
            }
            return etag == null
                    ? response(200, json, "Nanopub-Registry-Directory", "true")
                    : response(200, json, "Nanopub-Registry-Directory", "true", "ETag", etag);
        });
    }

    /**
     * Has a store serve the given pubkeys, announcing the given checksum.
     */
    private void storeServes(String storeUrl, String checksum, String... pubkeys) {
        String json = pubkeys.length == 0 ? "[]" : "[\"" + String.join("\",\"", pubkeys) + "\"]";
        answers.put(storeUrl + "pubkeys.json", request -> response(200, json,
                "Nanopub-Registry-Read-Only", "true", "Nanopub-Registry-Store-Checksum", checksum));
    }

    /**
     * Runs a check that is due, and gives the requests it made.
     */
    private List<String> check() throws Exception {
        requests.clear();
        // What is remembered between checks is kept, but the next check is made due.
        var field = StoreDirectories.class.getDeclaredField("directories");
        field.setAccessible(true);
        for (Object state : ((Map<?, ?>) field.get(null)).values()) {
            var nextCheckAt = state.getClass().getDeclaredField("nextCheckAt");
            nextCheckAt.setAccessible(true);
            nextCheckAt.setLong(state, 0L);
        }
        StoreDirectories.check(session, DIR);
        return List.copyOf(requests);
    }

    private Document storeRow(String storeUrl) {
        return collection(StoreDirectories.STORES).find(session, new Document("_id", storeUrl)).first();
    }

    private List<String> pubkeysOnRecord(String storeUrl) {
        List<String> pubkeys = new ArrayList<>();
        for (Document row : collection(StoreDirectories.STORE_PUBKEYS).find(session, new Document("store", storeUrl)).sort(new Document("pubkey", 1))) {
            pubkeys.add(row.getString("pubkey") + "@" + row.getString("checksum"));
        }
        return pubkeys;
    }

    // ------------------------------------------------------------------ taking up stores

    @Test
    void aNewStoreIsTakenUpWithItsPubkeys() throws Exception {
        directoryLists("v1", store("a", "c1"));
        storeServes(STORE_A, "c1", PK1, PK2, PK1, "not a pubkey hash");

        assertEquals(List.of(DIR + ".json", STORE_A + "pubkeys.json"), check());

        Document row = storeRow(STORE_A);
        assertEquals("c1", row.getString("checksum"));
        assertEquals(DIR, row.getString("directory"));
        assertEquals(2, row.getInteger("pubkeyCount"));
        assertNotNull(row.getDate("takenAt"));
        assertEquals(List.of(PK1 + "@c1", PK2 + "@c1"), pubkeysOnRecord(STORE_A), "each pubkey once, and nothing that is no pubkey hash");
        assertEquals(java.util.Set.of(DIR), StoreDirectories.knownDirectories());
    }

    /**
     * The point of it all: a directory whose stores have not changed costs one request, however
     * many stores it lists, and that one is answered without a body.
     */
    @Test
    void anUnchangedDirectoryCostsOneRequest() throws Exception {
        directoryLists("v1", store("a", "c1"), store("b", "c2"));
        storeServes(STORE_A, "c1", PK1);
        storeServes(STORE_B, "c2", PK2);
        assertEquals(3, check().size());

        assertEquals(List.of(DIR + ".json"), check());
        assertEquals(List.of(PK1 + "@c1"), pubkeysOnRecord(STORE_A));
        assertEquals(List.of(PK2 + "@c2"), pubkeysOnRecord(STORE_B));
    }

    @Test
    void aDirectoryWithoutETagsIsReadInFullButItsStoresAreNot() throws Exception {
        directoryLists(null, store("a", "c1"));
        storeServes(STORE_A, "c1", PK1);
        check();

        assertEquals(List.of(DIR + ".json"), check(), "the list is read, the store with the checksum on record is not");
    }

    @Test
    void aCheckThatIsNotDueMakesNoRequest() throws Exception {
        directoryLists("v1", store("a", "c1"));
        storeServes(STORE_A, "c1", PK1);
        check();

        requests.clear();
        StoreDirectories.check(session, DIR);
        assertEquals(List.of(), requests);
    }

    @Test
    void switchedOffNothingIsAsked() throws Exception {
        fakeEnv.addVariable("REGISTRY_STORE_CHECK_INTERVAL", "0").build();
        directoryLists("v1", store("a", "c1"));

        assertEquals(List.of(), check());
        assertFalse(StoreDirectories.isEnabled());
        assertNull(storeRow(STORE_A));
    }

    @Test
    void aStoreAddedLaterCostsOnlyItsOwnPubkeys() throws Exception {
        directoryLists("v1", store("a", "c1"));
        storeServes(STORE_A, "c1", PK1);
        check();

        directoryLists("v2", store("a", "c1"), store("b", "c2"));
        storeServes(STORE_B, "c2", PK2, PK3);

        assertEquals(List.of(DIR + ".json", STORE_B + "pubkeys.json"), check());
        assertEquals(List.of(PK2 + "@c2", PK3 + "@c2"), pubkeysOnRecord(STORE_B));
    }

    // ------------------------------------------------------------------ changed checksums

    /**
     * A store that announces another checksum holds other nanopubs, and what was taken from it
     * for a pubkey says nothing about them: its rows are written anew. But at most once a day,
     * so that a directory cannot have it read over and over.
     */
    @Test
    void aStoreWithAnotherChecksumIsTakenUpAgainButNotWithinADay() throws Exception {
        directoryLists("v1", store("a", "c1"));
        storeServes(STORE_A, "c1", PK1);
        check();
        collection(StoreDirectories.STORE_PUBKEYS).updateMany(session, new Document("store", STORE_A),
                new Document("$set", new Document("coreDone", new Date())));

        directoryLists("v2", store("a", "c2"));
        storeServes(STORE_A, "c2", PK2);
        assertEquals(List.of(DIR + ".json"), check(), "read less than a day ago");
        assertEquals("c1", storeRow(STORE_A).getString("checksum"));
        assertEquals(List.of(PK1 + "@c1"), pubkeysOnRecord(STORE_A));

        collection(StoreDirectories.STORES).updateOne(session, new Document("_id", STORE_A),
                new Document("$set", new Document("takenAt", new Date(System.currentTimeMillis() - StoreDirectories.RETAKE_INTERVAL_MS - 1000))));
        directoryLists("v3", store("a", "c2"));
        assertEquals(List.of(DIR + ".json", STORE_A + "pubkeys.json"), check());
        assertEquals("c2", storeRow(STORE_A).getString("checksum"));
        assertEquals(List.of(PK2 + "@c2"), pubkeysOnRecord(STORE_A));
        assertNull(collection(StoreDirectories.STORE_PUBKEYS).find(session, new Document("store", STORE_A)).first().get("coreDone"),
                "nothing is recorded as taken from the new file");
    }

    /**
     * Should the file behind a store be swapped before the directory lists its new checksum,
     * or the other way round, the store's own answer tells: nothing is put on record under a
     * checksum the store does not announce.
     */
    @Test
    void aStoreThatAnnouncesAnotherChecksumThanListedIsNotTakenUp() throws Exception {
        directoryLists(null, store("a", "c1"));
        storeServes(STORE_A, "c0", PK1);

        check();
        assertNull(storeRow(STORE_A));
        assertEquals(List.of(), pubkeysOnRecord(STORE_A));

        storeServes(STORE_A, "c1", PK1);
        check();
        assertEquals("c1", storeRow(STORE_A).getString("checksum"), "taken up once the two agree");
    }

    /**
     * A store that could not be taken up is tried again at the next check, although the list
     * it is on has not changed: an unchanged list alone would never bring it up again.
     */
    @Test
    void aStoreThatCouldNotBeTakenUpIsTriedAgainThoughTheListIsUnchanged() throws Exception {
        directoryLists("v1", store("a", "c1"), store("b", "c2"));
        storeServes(STORE_A, "c1", PK1);
        answers.put(STORE_B + "pubkeys.json", request -> response(503, "down"));
        check();
        assertNull(storeRow(STORE_B));

        storeServes(STORE_B, "c2", PK2);
        assertEquals(List.of(DIR + ".json", STORE_B + "pubkeys.json"), check());
        assertEquals("c2", storeRow(STORE_B).getString("checksum"));

        assertEquals(List.of(DIR + ".json"), check(), "and with everything in line, the list is not read in full any more");
        assertEquals(1, requestsAnswered304);
    }

    /**
     * A directory that lists many new stores at once does not hold up the loading loop for all
     * of them: so many are taken up per check, and the next check, due right away, goes on.
     */
    @Test
    void manyNewStoresAreTakenUpOverSeveralChecks() throws Exception {
        int count = StoreDirectories.MAX_TAKE_UPS_PER_CHECK + 3;
        String[] stores = new String[count];
        for (int i = 0; i < count; i++) {
            stores[i] = store("s" + i, "c" + i);
            storeServes(DIR + "r/s" + i + "/", "c" + i, PK1);
        }
        directoryLists("v1", stores);

        assertEquals(1 + StoreDirectories.MAX_TAKE_UPS_PER_CHECK, check().size());
        assertEquals(StoreDirectories.MAX_TAKE_UPS_PER_CHECK, collection(StoreDirectories.STORES).countDocuments(session));

        requests.clear();
        StoreDirectories.check(session, DIR);
        assertEquals(1 + 3, requests.size(), "the next check is due right away, and takes up the rest");
        assertEquals(count, collection(StoreDirectories.STORES).countDocuments(session));

        requests.clear();
        StoreDirectories.check(session, DIR);
        assertEquals(List.of(), requests, "after which checks are an interval apart again");
    }

    /**
     * A directory chooses the paths of its stores, and one that names them by the hash of
     * their file has a new store for every other file. So many are taken up within a day, and
     * the rest waits, so that a directory cannot have this registry read stores without end.
     */
    @Test
    void onlySoManyStoresOfADirectoryAreTakenUpWithinADay() throws Exception {
        fakeEnv.addVariable("REGISTRY_STORE_DAILY_LIMIT", "2").build();
        String storeC = DIR + "r/c/";
        directoryLists("v1", store("a", "c1"), store("b", "c2"), store("c", "c3"));
        storeServes(STORE_A, "c1", PK1);
        storeServes(STORE_B, "c2", PK2);
        storeServes(storeC, "c3", PK3);

        assertEquals(List.of(DIR + ".json", STORE_A + "pubkeys.json", STORE_B + "pubkeys.json"), check());
        assertNull(storeRow(storeC));
        assertEquals(List.of(DIR + ".json"), check(), "asked for the list again, as something is left to do, but for no store");
        assertNull(storeRow(storeC));

        collection(StoreDirectories.STORES).updateOne(session, new Document("_id", STORE_A),
                new Document("$set", new Document("takenAt", new Date(System.currentTimeMillis() - StoreDirectories.RETAKE_INTERVAL_MS - 1000))));
        assertEquals(List.of(DIR + ".json", storeC + "pubkeys.json"), check());
        assertEquals("c3", storeRow(storeC).getString("checksum"));
        assertEquals(List.of(PK1 + "@c1"), pubkeysOnRecord(STORE_A), "what was taken up before is left as it is");
    }

    /**
     * A store named by the hash of its file, as a directory serving the files of a folder
     * names them, is a path like any other.
     */
    @Test
    void aStoreNamedByAHashIsTakenUp() throws Exception {
        String hash = "0123456789abcdef0123456789abcdef";
        directoryLists("v1", "{\"name\":\"" + hash + "\",\"path\":\"r/" + hash + "/\",\"label\":\"Workshop 2026\",\"contentHash\":\"" + hash + "\",\"storeChecksum\":\"c1\"}");
        storeServes(DIR + "r/" + hash + "/", "c1", PK1);

        check();

        assertEquals("c1", storeRow(DIR + "r/" + hash + "/").getString("checksum"));
    }

    @Test
    void aStoreThatDoesNotAnswerAsAReadOnlyRegistryIsNotTakenUp() throws Exception {
        directoryLists(null, store("a", "c1"), store("b", "c2"));
        answers.put(STORE_A + "pubkeys.json", request -> response(200, "[\"" + PK1 + "\"]", "Nanopub-Registry-Store-Checksum", "c1"));
        answers.put(STORE_B + "pubkeys.json", request -> response(503, "down"));

        check();
        assertNull(storeRow(STORE_A), "no read-only header");
        assertNull(storeRow(STORE_B), "not reachable");
        assertEquals(0, collection(StoreDirectories.STORE_PUBKEYS).countDocuments(session));
    }

    // ------------------------------------------------------------------ unlisted stores

    /**
     * A store that is not listed any more keeps its rows for a month: listed again with the
     * checksum on record, it costs nothing. Only after that is it forgotten.
     */
    @Test
    void anUnlistedStoreIsKeptOnRecordForAWhile() throws Exception {
        directoryLists("v1", store("a", "c1"), store("b", "c2"));
        storeServes(STORE_A, "c1", PK1);
        storeServes(STORE_B, "c2", PK2);
        check();

        directoryLists("v2", store("a", "c1"));
        check();
        assertNotNull(storeRow(STORE_B).getDate("unlistedSince"));
        assertNull(storeRow(STORE_A).get("unlistedSince"));
        assertEquals(List.of(PK2 + "@c2"), pubkeysOnRecord(STORE_B));

        directoryLists("v3", store("a", "c1"), store("b", "c2"));
        assertEquals(List.of(DIR + ".json"), check(), "listed again with the checksum on record");
        assertNull(storeRow(STORE_B).get("unlistedSince"));

        directoryLists("v4", store("a", "c1"));
        check();
        collection(StoreDirectories.STORES).updateOne(session, new Document("_id", STORE_B),
                new Document("$set", new Document("unlistedSince", new Date(System.currentTimeMillis() - StoreDirectories.PURGE_AFTER_MS - 1000))));
        check();
        assertNull(storeRow(STORE_B));
        assertEquals(List.of(), pubkeysOnRecord(STORE_B));
        assertEquals(List.of(PK1 + "@c1"), pubkeysOnRecord(STORE_A));
    }

    // ------------------------------------------------------------------ what is refused

    @Test
    void entriesThisRegistryCannotUseAreLeftOut() throws Exception {
        directoryLists(null,
                "{\"name\":\"x\",\"path\":\"https://elsewhere.example.org/r/x/\",\"storeChecksum\":\"c\"}",
                "{\"name\":\"y\",\"path\":\"../y/\",\"storeChecksum\":\"c\"}",
                "{\"name\":\"z\",\"path\":\"r/z/\"}",
                "\"not an object\"",
                store("a", "c1"));
        storeServes(STORE_A, "c1", PK1);

        assertEquals(List.of(DIR + ".json", STORE_A + "pubkeys.json"), check(), "no request leaves the directory's own paths");
        assertEquals(1, collection(StoreDirectories.STORES).countDocuments(session));
    }

    /**
     * A list that is too long is refused as a whole: taking a part of it would have the rest
     * count as not listed any more.
     */
    @Test
    void aListWithTooManyStoresChangesNothing() throws Exception {
        directoryLists("v1", store("a", "c1"));
        storeServes(STORE_A, "c1", PK1);
        check();

        fakeEnv.addVariable("REGISTRY_STORE_LIMIT", "1").build();
        directoryLists("v2", store("b", "c2"), store("c", "c3"));
        assertEquals(List.of(DIR + ".json"), check());
        assertNull(storeRow(STORE_A).get("unlistedSince"));
        assertNull(storeRow(STORE_B));
    }

    @Test
    void aStoreWithTooManyPubkeysIsNotTakenUp() throws Exception {
        directoryLists(null, store("a", "c1"));
        String[] pubkeys = new String[StoreDirectories.MAX_PUBKEYS_PER_STORE + 1];
        for (int i = 0; i < pubkeys.length; i++) {
            pubkeys[i] = String.format("%064x", i);
        }
        storeServes(STORE_A, "c1", pubkeys);

        check();
        assertNull(storeRow(STORE_A));
        assertEquals(0, collection(StoreDirectories.STORE_PUBKEYS).countDocuments(session));
    }

    @Test
    void aDirectoryThatDoesNotAnswerChangesNothing() throws Exception {
        directoryLists("v1", store("a", "c1"));
        storeServes(STORE_A, "c1", PK1);
        check();

        answers.put(DIR + ".json", request -> response(500, "broken"));
        check();
        answers.put(DIR + ".json", request -> response(200, "{\"stores\":[]}"));
        check();
        answers.put(DIR + ".json", request -> response(200, "this is not JSON", "Nanopub-Registry-Directory", "true"));
        check();

        assertNull(storeRow(STORE_A).get("unlistedSince"), "neither an error, nor an answer that is not a directory's, unlists a store");
        assertEquals(List.of(PK1 + "@c1"), pubkeysOnRecord(STORE_A));

        directoryLists("v1", store("a", "c1"));
        assertEquals(List.of(DIR + ".json"), check(), "and after a failure the list is read in full again");
    }

    @Test
    void requestsDoNotFollowRedirects() throws Exception {
        HttpRequestBase get = StoreDirectories.get(DIR + ".json");
        assertFalse(get.getConfig().isRedirectsEnabled());
        assertEquals(10000, get.getConfig().getSocketTimeout(), "a request's own configuration replaces the client's, timeouts included");
    }

}
