package com.knowledgepixels.registry;

import org.apache.http.HttpEntity;
import org.apache.http.ProtocolVersion;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.methods.HttpUriRequest;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.message.BasicHeader;
import org.apache.http.message.BasicStatusLine;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.nanopub.NanopubUtils;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Tests how {@link NanopubLoader} vets peers when fetching a nanopub list. A peer is
 * only used when it answers 2xx and advertises a usable registry status; otherwise the
 * loader must move on to the next peer rather than importing a partial list.
 */
class NanopubLoaderPeerTest {

    private static final String PEER_A = "https://peer-a.example.org/";
    private static final String PEER_B = "https://peer-b.example.org/";
    private static final String PEER_C = "https://peer-c.example.org/";
    private static final String TYPE_HASH = "b".repeat(64);
    private static final String PUBKEY_HASH = "a".repeat(64);

    private Field peerUrlsField;
    private Object previousPeerUrls;

    @BeforeEach
    void pinPeerUrls() throws Exception {
        peerUrlsField = Utils.class.getDeclaredField("peerUrls");
        peerUrlsField.setAccessible(true);
        previousPeerUrls = peerUrlsField.get(null);
        RegistryPeerConnector.forgetKinds();
    }

    @AfterEach
    void restorePeerUrls() throws Exception {
        peerUrlsField.set(null, previousPeerUrls);
    }

    private void setPeers(String... urls) throws Exception {
        peerUrlsField.set(null, List.of(urls));
    }

    private static CloseableHttpResponse peerResponse(int status, String registryStatus, String body) throws IOException {
        CloseableHttpResponse resp = mock(CloseableHttpResponse.class);
        when(resp.getStatusLine()).thenReturn(new BasicStatusLine(new ProtocolVersion("HTTP", 1, 1), status, "Reason"));
        when(resp.getFirstHeader("Nanopub-Registry-Status"))
                .thenReturn(registryStatus == null ? null : new BasicHeader("Nanopub-Registry-Status", registryStatus));
        HttpEntity entity = mock(HttpEntity.class);
        when(resp.getEntity()).thenReturn(entity);
        when(entity.getContent()).thenReturn(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
        return resp;
    }

    @Test
    void requestsTheJellyListForTheGivenPubkeyAndType() throws Exception {
        setPeers(PEER_A);
        try (MockedStatic<NanopubUtils> httpMock = mockStatic(NanopubUtils.class)) {
            CloseableHttpClient client = mock(CloseableHttpClient.class);
            httpMock.when(NanopubUtils::getHttpClient).thenReturn(client);
            CloseableHttpResponse ok = peerResponse(200, "ready", "");
            when(client.execute(any(HttpUriRequest.class))).thenReturn(ok);

            NanopubLoader.retrieveNanopubsFromPeers(TYPE_HASH, PUBKEY_HASH);

            ArgumentCaptor<HttpUriRequest> request = ArgumentCaptor.forClass(HttpUriRequest.class);
            verify(client).execute(request.capture());
            assertEquals(PEER_A + "list/" + PUBKEY_HASH + "/" + TYPE_HASH + ".jelly",
                    request.getValue().getURI().toString());
        }
    }

    @Test
    void appendsTheChecksumSkipAheadParameter() throws Exception {
        setPeers(PEER_A);
        try (MockedStatic<NanopubUtils> httpMock = mockStatic(NanopubUtils.class)) {
            CloseableHttpClient client = mock(CloseableHttpClient.class);
            httpMock.when(NanopubUtils::getHttpClient).thenReturn(client);
            CloseableHttpResponse ok = peerResponse(200, "updating", "");
            when(client.execute(any(HttpUriRequest.class))).thenReturn(ok);

            NanopubLoader.retrieveNanopubsFromPeers(TYPE_HASH, PUBKEY_HASH, "cs1,cs2");

            ArgumentCaptor<HttpUriRequest> request = ArgumentCaptor.forClass(HttpUriRequest.class);
            verify(client).execute(request.capture());
            assertTrue(request.getValue().getURI().toString().endsWith("?afterChecksums=cs1,cs2"),
                    "the skip-ahead checksums are forwarded to the peer");
        }
    }

    @Test
    void movesOnToTheNextPeerAfterAnHttpError() throws Exception {
        setPeers(PEER_A, PEER_B);
        try (MockedStatic<NanopubUtils> httpMock = mockStatic(NanopubUtils.class)) {
            CloseableHttpClient client = mock(CloseableHttpClient.class);
            httpMock.when(NanopubUtils::getHttpClient).thenReturn(client);
            CloseableHttpResponse failing = peerResponse(500, "ready", "");
            CloseableHttpResponse ok = peerResponse(200, "ready", "");
            when(client.execute(any(HttpUriRequest.class))).thenReturn(failing).thenReturn(ok);

            NanopubLoader.retrieveNanopubsFromPeers(TYPE_HASH, PUBKEY_HASH);

            verify(client, times(2)).execute(any(HttpUriRequest.class));
        }
    }

    @Test
    void skipsPeersThatDoNotIdentifyAsARegistry() throws Exception {
        setPeers(PEER_A);
        try (MockedStatic<NanopubUtils> httpMock = mockStatic(NanopubUtils.class)) {
            CloseableHttpClient client = mock(CloseableHttpClient.class);
            httpMock.when(NanopubUtils::getHttpClient).thenReturn(client);
            // No Nanopub-Registry-Status header: this is not a registry we can trust.
            CloseableHttpResponse anonymous = peerResponse(200, null, "");
            when(client.execute(any(HttpUriRequest.class))).thenReturn(anonymous);

            assertEquals(0, NanopubLoader.retrieveNanopubsFromPeers(TYPE_HASH, PUBKEY_HASH).count());
        }
    }

    @Test
    void skipsPeersThatAreNotReadyYet() throws Exception {
        setPeers(PEER_A);
        try (MockedStatic<NanopubUtils> httpMock = mockStatic(NanopubUtils.class)) {
            CloseableHttpClient client = mock(CloseableHttpClient.class);
            httpMock.when(NanopubUtils::getHttpClient).thenReturn(client);
            // A launching registry has an incomplete list; importing from it would lose entries.
            CloseableHttpResponse launching = peerResponse(200, "launching", "");
            when(client.execute(any(HttpUriRequest.class))).thenReturn(launching);

            assertEquals(0, NanopubLoader.retrieveNanopubsFromPeers(TYPE_HASH, PUBKEY_HASH).count());
        }
    }

    /**
     * A registry that declares itself read-only is ready, for clients to read from, but its
     * lists stop where its file was built: no list is loaded from it (issue #268).
     */
    @Test
    void skipsPeersThatAreReadOnly() throws Exception {
        setPeers(PEER_A);
        try (MockedStatic<NanopubUtils> httpMock = mockStatic(NanopubUtils.class)) {
            CloseableHttpClient client = mock(CloseableHttpClient.class);
            httpMock.when(NanopubUtils::getHttpClient).thenReturn(client);
            CloseableHttpResponse readOnly = peerResponse(200, "ready", "");
            when(readOnly.getFirstHeader("Nanopub-Registry-Read-Only")).thenReturn(new BasicHeader("Nanopub-Registry-Read-Only", "true"));
            when(client.execute(any(HttpUriRequest.class))).thenReturn(readOnly);

            assertNull(NanopubLoader.retrieveNanopubsFromPeer(PEER_A, TYPE_HASH, PUBKEY_HASH, null));
            assertEquals(Map.of(), NanopubLoader.retrieveListsFromPeers(PUBKEY_HASH));
        }
    }

    /**
     * A peer that is known to be read-only, or a directory of stores, is not even asked for a
     * list: the answer is known, and asking would cost a request per peer for every list this
     * registry loads.
     */
    @Test
    void doesNotAskPeersKnownToServeNoLists() throws Exception {
        setPeers(PEER_A, PEER_B, PEER_C);
        RegistryPeerConnector.rememberKind(PEER_A, RegistryPeerConnector.PeerKind.READ_ONLY);
        RegistryPeerConnector.rememberKind(PEER_B, RegistryPeerConnector.PeerKind.DIRECTORY);
        assertEquals(List.of(PEER_C), RegistryPeerConnector.livePeerUrls());
        try (MockedStatic<NanopubUtils> httpMock = mockStatic(NanopubUtils.class)) {
            CloseableHttpClient client = mock(CloseableHttpClient.class);
            httpMock.when(NanopubUtils::getHttpClient).thenReturn(client);
            CloseableHttpResponse live = peerResponse(200, "ready",
                    "[{\"pubkey\": \"" + PUBKEY_HASH + "\", \"type\": \"$\", \"maxPosition\": 3, \"checksum\": \"c\"}]");
            when(client.execute(any(HttpUriRequest.class))).thenReturn(live);

            assertEquals(Map.of(PEER_C, Map.of("$", new NanopubLoader.PeerList(4, "c"))), NanopubLoader.retrieveListsFromPeers(PUBKEY_HASH));

            ArgumentCaptor<HttpUriRequest> request = ArgumentCaptor.forClass(HttpUriRequest.class);
            verify(client).execute(request.capture());
            assertEquals(PEER_C + "list/" + PUBKEY_HASH + ".json", request.getValue().getURI().toString());
        }
    }

    /**
     * A registry that says it is not read-only, as a writable one of a version with read-only
     * mode does, is used like any other.
     */
    @Test
    void usesPeersThatSayTheyAreNotReadOnly() throws Exception {
        setPeers(PEER_A);
        try (MockedStatic<NanopubUtils> httpMock = mockStatic(NanopubUtils.class)) {
            CloseableHttpClient client = mock(CloseableHttpClient.class);
            httpMock.when(NanopubUtils::getHttpClient).thenReturn(client);
            CloseableHttpResponse writable = peerResponse(200, "ready",
                    "[{\"pubkey\": \"" + PUBKEY_HASH + "\", \"type\": \"$\", \"maxPosition\": 3, \"checksum\": \"c\"}]");
            when(writable.getFirstHeader("Nanopub-Registry-Read-Only")).thenReturn(new BasicHeader("Nanopub-Registry-Read-Only", "false"));
            when(client.execute(any(HttpUriRequest.class))).thenReturn(writable);

            assertEquals(Map.of(PEER_A, Map.of("$", new NanopubLoader.PeerList(4, "c"))), NanopubLoader.retrieveListsFromPeers(PUBKEY_HASH));
        }
    }

    @Test
    void networkFailureExhaustsPeersAndReturnsAnEmptyStream() throws Exception {
        setPeers(PEER_A, PEER_B);
        try (MockedStatic<NanopubUtils> httpMock = mockStatic(NanopubUtils.class)) {
            CloseableHttpClient client = mock(CloseableHttpClient.class);
            httpMock.when(NanopubUtils::getHttpClient).thenReturn(client);
            when(client.execute(any(HttpUriRequest.class))).thenThrow(new IOException("connection refused"));

            assertEquals(0, NanopubLoader.retrieveNanopubsFromPeers(TYPE_HASH, PUBKEY_HASH).count());
            verify(client, atLeastOnce()).execute(any(HttpGet.class));
        }
    }

    // --- lists of a pubkey on the peers (issues #260, #266) -------------------

    /**
     * The lists of a pubkey are asked of every peer, and each peer's are kept apart: their sizes
     * and, where the peer reports it, the checksum of their last entry.
     */
    @Test
    void readsTheListsOfAPubkeyFromEveryPeer() throws Exception {
        setPeers(PEER_A, PEER_B);
        try (MockedStatic<NanopubUtils> httpMock = mockStatic(NanopubUtils.class)) {
            CloseableHttpClient client = mock(CloseableHttpClient.class);
            httpMock.when(NanopubUtils::getHttpClient).thenReturn(client);
            String emptyType = "e".repeat(64);
            // As /list/{pubkey}.json serves them; a list without entries has no maxPosition
            // and no checksum.
            CloseableHttpResponse fromA = peerResponse(200, "ready", "[\n"
                    + "{\"pubkey\": \"" + PUBKEY_HASH + "\", \"type\": \"$\", \"status\": \"loaded\", \"maxPosition\": 22, \"checksum\": \"checksumA\"},\n"
                    + "{\"pubkey\": \"" + PUBKEY_HASH + "\", \"type\": \"" + emptyType + "\", \"status\": \"loaded\"},\n"
                    // Not the hash of a type: it would become a part of the URLs of requests.
                    + "{\"pubkey\": \"" + PUBKEY_HASH + "\", \"type\": \"../../np/x y\", \"status\": \"loaded\", \"maxPosition\": 7},\n"
                    + "{\"pubkey\": \"" + PUBKEY_HASH + "\", \"type\": \"" + TYPE_HASH.toUpperCase() + "\", \"status\": \"loaded\", \"maxPosition\": 7}\n"
                    + "]");
            // A peer of a version before issue #266 reports no checksums.
            CloseableHttpResponse fromB = peerResponse(200, "updating", "[\n"
                    + "{\"pubkey\": \"" + PUBKEY_HASH + "\", \"type\": \"" + TYPE_HASH + "\", \"maxPosition\": {\"$numberLong\": \"5\"}}\n"
                    + "]");
            when(client.execute(any(HttpUriRequest.class))).thenAnswer(i -> {
                String uri = ((HttpUriRequest) i.getArgument(0)).getURI().toString();
                if (uri.equals(PEER_A + "list/" + PUBKEY_HASH + ".json")) {
                    return fromA;
                }
                assertEquals(PEER_B + "list/" + PUBKEY_HASH + ".json", uri);
                return fromB;
            });

            assertEquals(Map.of(
                            PEER_A, Map.of("$", new NanopubLoader.PeerList(23, "checksumA"), emptyType, new NanopubLoader.PeerList(0, null)),
                            PEER_B, Map.of(TYPE_HASH, new NanopubLoader.PeerList(6, null))),
                    NanopubLoader.retrieveListsFromPeers(PUBKEY_HASH));
        }
    }

    /**
     * What is not the hash of a pubkey is not asked of any peer: it came from a peer, and
     * would be made a part of the URL as it is. With a space in it, that used to throw out
     * of the task that loads the lists, which then failed every time it ran.
     */
    @Test
    void asksNoPeerForTheListsOfWhatIsNoPubkeyHash() throws Exception {
        setPeers(PEER_A, PEER_B);
        try (MockedStatic<NanopubUtils> httpMock = mockStatic(NanopubUtils.class)) {
            CloseableHttpClient client = mock(CloseableHttpClient.class);
            httpMock.when(NanopubUtils::getHttpClient).thenReturn(client);

            for (String noPubkey : new String[]{"not a pubkey", "../../np/RA", PUBKEY_HASH + "?x=y", PUBKEY_HASH.toUpperCase(), "", null}) {
                assertEquals(0, NanopubLoader.retrieveNanopubsFromPeers(TYPE_HASH, noPubkey).count(), String.valueOf(noPubkey));
                assertNull(NanopubLoader.retrieveNanopubsFromPeer(PEER_A, TYPE_HASH, noPubkey, null), String.valueOf(noPubkey));
            }

            verify(client, never()).execute(any(HttpUriRequest.class));
        }
    }

    /**
     * A URL that cannot be made of what is asked for is a peer that did not answer, and not
     * a failure of the caller.
     */
    @Test
    void aRequestThatMakesNoUrlIsAPeerThatDidNotAnswer() throws Exception {
        setPeers(PEER_A);
        try (MockedStatic<NanopubUtils> httpMock = mockStatic(NanopubUtils.class)) {
            CloseableHttpClient client = mock(CloseableHttpClient.class);
            httpMock.when(NanopubUtils::getHttpClient).thenReturn(client);

            assertNull(NanopubLoader.retrieveNanopubsFromPeer(PEER_A, "not a type", PUBKEY_HASH, null));
            assertEquals(0, NanopubLoader.retrieveNanopubsFromPeers("not a type", PUBKEY_HASH).count());
            verify(client, never()).execute(any(HttpUriRequest.class));
        }
    }

    /**
     * A registry that holds nanopubs of a pubkey it has not approved does not list them: it
     * reports the list of all nanopubs as {@code encountered}, or not at all. Such a list is
     * told apart from a loaded one, which shows what the registry holds.
     */
    @Test
    void tellsAListThePeerHasNotLoadedFromOneItHas() {
        String answer = "[\n"
                + "{\"pubkey\": \"" + PUBKEY_HASH + "\", \"type\": \"$\", \"status\": \"encountered\"},\n"
                + "{\"pubkey\": \"" + PUBKEY_HASH + "\", \"type\": \"" + TYPE_HASH + "\", \"status\": \"loaded\", \"maxPosition\": 0, \"checksum\": \"c\"}\n"
                + "]";
        Map<String, NanopubLoader.PeerList> lists = NanopubLoader.parsePeerLists(
                new java.io.ByteArrayInputStream(answer.getBytes(java.nio.charset.StandardCharsets.UTF_8)));

        assertEquals(new NanopubLoader.PeerList(0, null, false), lists.get("$"));
        org.junit.jupiter.api.Assertions.assertFalse(lists.get("$").loaded());
        assertTrue(lists.get(TYPE_HASH).loaded());
    }

    /**
     * A peer that fails, answers with something else than the lists, or is not ready or
     * updating is left out, as for the fetch of a list.
     */
    @Test
    void leavesOutThePeersThatDoNotAnswerWithTheirLists() throws Exception {
        setPeers(PEER_A, PEER_B, PEER_C);
        try (MockedStatic<NanopubUtils> httpMock = mockStatic(NanopubUtils.class)) {
            CloseableHttpClient client = mock(CloseableHttpClient.class);
            httpMock.when(NanopubUtils::getHttpClient).thenReturn(client);
            CloseableHttpResponse failing = peerResponse(500, "ready", "");
            CloseableHttpResponse garbled = peerResponse(200, "ready", "not json");
            CloseableHttpResponse loading = peerResponse(200, "coreLoading",
                    "[{\"pubkey\": \"" + PUBKEY_HASH + "\", \"type\": \"$\", \"maxPosition\": 3}]");
            when(client.execute(any(HttpUriRequest.class))).thenReturn(failing).thenReturn(garbled).thenReturn(loading);

            assertEquals(Map.of(), NanopubLoader.retrieveListsFromPeers(PUBKEY_HASH));
            verify(client, times(3)).execute(any(HttpUriRequest.class));
        }
    }

}
