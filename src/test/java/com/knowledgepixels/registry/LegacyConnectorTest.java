package com.knowledgepixels.registry;

import com.mongodb.client.ClientSession;
import org.apache.http.Header;
import org.apache.http.HttpEntity;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpUriRequest;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.ProtocolVersion;
import org.apache.http.message.BasicHeader;
import org.apache.http.message.BasicStatusLine;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.nanopub.NanopubUtils;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.mockito.Mockito.eq;

/**
 * Tests for {@link LegacyConnector}, which polls the first-generation nanopub-server
 * instances. It walks backwards through their {@code Link: rel="prev"} pagination and
 * keeps an in-memory cache so a poll does not re-load nanopubs it already saw.
 */
class LegacyConnectorTest {

    // Trusty URIs of nanopubs, as a legacy server lists them: anything else is passed over.
    private static final String NP1 = "http://example.org/np/RA" + "1".repeat(43);
    private static final String NP2 = "http://example.org/np/RA" + "2".repeat(43);
    private static final String NP3 = "http://example.org/np/RA" + "3".repeat(43);

    private long now = 1_000_000;

    @BeforeEach
    void forgetSeen() {
        // What was seen is kept in static state across polls; each test needs a clean slate.
        LegacyConnector.forgetSeen();
        LegacyConnector.clock = () -> now;
    }

    @AfterEach
    void restoreClock() {
        LegacyConnector.forgetSeen();
        LegacyConnector.clock = System::currentTimeMillis;
    }

    private static CloseableHttpResponse response(String body, String prevLink) throws IOException {
        return response(200, body, prevLink);
    }

    private static CloseableHttpResponse response(int status, String body, String prevLink) throws IOException {
        CloseableHttpResponse resp = mock(CloseableHttpResponse.class);
        when(resp.getStatusLine()).thenReturn(new BasicStatusLine(new ProtocolVersion("HTTP", 1, 1), status, "Reason"));
        Header[] headers = prevLink == null
                ? new Header[0]
                : new Header[]{new BasicHeader("Link", "<" + prevLink + ">; rel=\"prev\"")};
        when(resp.getHeaders("Link")).thenReturn(headers);
        HttpEntity entity = mock(HttpEntity.class);
        when(resp.getEntity()).thenReturn(entity);
        when(entity.getContent()).thenReturn(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
        return resp;
    }

    @Test
    void loadsEveryListedNanopubAndFollowsThePrevLink() throws Exception {
        try (MockedStatic<NanopubUtils> httpMock = mockStatic(NanopubUtils.class);
             MockedStatic<NanopubLoader> loaderMock = mockStatic(NanopubLoader.class)) {

            CloseableHttpClient client = mock(CloseableHttpClient.class);
            httpMock.when(NanopubUtils::getHttpClient).thenReturn(client);
            // Both responses are built before stubbing: creating mocks inside a stubbing
            // argument confuses Mockito's stubbing state machine.
            CloseableHttpResponse first = response(NP1 + "\n" + NP2 + "\n", "page1");
            CloseableHttpResponse second = response(NP3 + "\n", null);
            when(client.execute(any(HttpUriRequest.class))).thenReturn(first).thenReturn(second);

            ClientSession session = mock(ClientSession.class);
            LegacyConnector.checkForNewNanopubs(session);

            loaderMock.verify(() -> NanopubLoader.loadFromPeer(session, NP1));
            loaderMock.verify(() -> NanopubLoader.loadFromPeer(session, NP2));
            // The prev link is followed exactly once, so the previous page is loaded too.
            loaderMock.verify(() -> NanopubLoader.loadFromPeer(session, NP3));
        }
    }

    @Test
    void stopsAfterOnePageWhenThereIsNoPrevLink() throws Exception {
        try (MockedStatic<NanopubUtils> httpMock = mockStatic(NanopubUtils.class);
             MockedStatic<NanopubLoader> loaderMock = mockStatic(NanopubLoader.class)) {

            CloseableHttpClient client = mock(CloseableHttpClient.class);
            httpMock.when(NanopubUtils::getHttpClient).thenReturn(client);
            CloseableHttpResponse only = response(NP1 + "\n", null);
            when(client.execute(any(HttpUriRequest.class))).thenReturn(only);

            ClientSession session = mock(ClientSession.class);
            LegacyConnector.checkForNewNanopubs(session);

            verify(client, times(1)).execute(any(HttpUriRequest.class));
        }
    }

    /**
     * Makes the legacy server list the given nanopubs, on a single page, in every check.
     */
    private static void serveList(MockedStatic<NanopubUtils> httpMock, String... npUris) throws IOException {
        CloseableHttpClient client = mock(CloseableHttpClient.class);
        httpMock.when(NanopubUtils::getHttpClient).thenReturn(client);
        when(client.execute(any(HttpUriRequest.class))).thenAnswer(i -> response(String.join("\n", npUris) + "\n", null));
    }

    @Test
    void alreadySeenNanopubsAreNotReloaded() throws Exception {
        try (MockedStatic<NanopubUtils> httpMock = mockStatic(NanopubUtils.class);
             MockedStatic<NanopubLoader> loaderMock = mockStatic(NanopubLoader.class)) {
            ClientSession session = mock(ClientSession.class);
            loaderMock.when(() -> NanopubLoader.loadFromPeer(any(ClientSession.class), anyString())).thenReturn(true);

            serveList(httpMock, NP1);
            LegacyConnector.checkForNewNanopubs(session);
            now += 10 * LegacyConnector.MAX_RETRY_PAUSE_MS;
            serveList(httpMock, NP1, NP2);
            LegacyConnector.checkForNewNanopubs(session);

            // The cache exists to avoid 1000+ redundant DB round-trips on every poll.
            loaderMock.verify(() -> NanopubLoader.loadFromPeer(session, NP1), times(1));
            loaderMock.verify(() -> NanopubLoader.loadFromPeer(session, NP2), times(1));
        }
    }

    @Test
    void aNanopubThatCouldNotBeFetchedIsTriedAgain() throws Exception {
        try (MockedStatic<NanopubUtils> httpMock = mockStatic(NanopubUtils.class);
             MockedStatic<NanopubLoader> loaderMock = mockStatic(NanopubLoader.class)) {
            ClientSession session = mock(ClientSession.class);
            serveList(httpMock, NP1, NP2);
            loaderMock.when(() -> NanopubLoader.loadFromPeer(session, NP1)).thenReturn(false, true);
            loaderMock.when(() -> NanopubLoader.loadFromPeer(session, NP2)).thenReturn(true);

            LegacyConnector.checkForNewNanopubs(session);
            now += LegacyConnector.FIRST_RETRY_PAUSE_MS - 1;
            LegacyConnector.checkForNewNanopubs(session);
            loaderMock.verify(() -> NanopubLoader.loadFromPeer(session, NP1), times(1));

            now += 1;
            LegacyConnector.checkForNewNanopubs(session);
            loaderMock.verify(() -> NanopubLoader.loadFromPeer(session, NP1), times(2));

            // Fetched now, so that was the last time.
            now += 10 * LegacyConnector.MAX_RETRY_PAUSE_MS;
            LegacyConnector.checkForNewNanopubs(session);
            loaderMock.verify(() -> NanopubLoader.loadFromPeer(session, NP1), times(2));
            loaderMock.verify(() -> NanopubLoader.loadFromPeer(session, NP2), times(1));
        }
    }

    @Test
    void aNanopubThatNoServerHasIsAskedForLessAndLessOften() throws Exception {
        try (MockedStatic<NanopubUtils> httpMock = mockStatic(NanopubUtils.class);
             MockedStatic<NanopubLoader> loaderMock = mockStatic(NanopubLoader.class)) {
            ClientSession session = mock(ClientSession.class);
            serveList(httpMock, NP1);
            loaderMock.when(() -> NanopubLoader.loadFromPeer(session, NP1)).thenReturn(false);

            LegacyConnector.checkForNewNanopubs(session);
            int attempts = 1;
            long pause = LegacyConnector.FIRST_RETRY_PAUSE_MS;
            for (int i = 0; i < 12; i++) {
                now += pause - 1;
                LegacyConnector.checkForNewNanopubs(session);
                loaderMock.verify(() -> NanopubLoader.loadFromPeer(session, NP1), times(attempts));
                now += 1;
                LegacyConnector.checkForNewNanopubs(session);
                attempts++;
                loaderMock.verify(() -> NanopubLoader.loadFromPeer(session, NP1), times(attempts));
                pause = Math.min(2 * pause, LegacyConnector.MAX_RETRY_PAUSE_MS);
            }
            assertEquals(LegacyConnector.MAX_RETRY_PAUSE_MS, pause, "the pause stops growing at its maximum");
        }
    }

    @Test
    void networkFailureIsSwallowed() throws Exception {
        try (MockedStatic<NanopubUtils> httpMock = mockStatic(NanopubUtils.class);
             MockedStatic<NanopubLoader> loaderMock = mockStatic(NanopubLoader.class)) {

            CloseableHttpClient client = mock(CloseableHttpClient.class);
            httpMock.when(NanopubUtils::getHttpClient).thenReturn(client);
            when(client.execute(any(HttpUriRequest.class))).thenThrow(new IOException("connection refused"));

            ClientSession session = mock(ClientSession.class);
            // Legacy servers go down regularly; that must not abort the update cycle.
            LegacyConnector.checkForNewNanopubs(session);

            loaderMock.verify(() -> NanopubLoader.loadFromPeer(any(ClientSession.class), anyString()), never());
        }
    }

    @Test
    void nonPrevLinkHeadersAreIgnored() throws Exception {
        try (MockedStatic<NanopubUtils> httpMock = mockStatic(NanopubUtils.class);
             MockedStatic<NanopubLoader> loaderMock = mockStatic(NanopubLoader.class)) {

            CloseableHttpClient client = mock(CloseableHttpClient.class);
            httpMock.when(NanopubUtils::getHttpClient).thenReturn(client);
            CloseableHttpResponse resp = mock(CloseableHttpResponse.class);
            when(resp.getStatusLine()).thenReturn(new BasicStatusLine(new ProtocolVersion("HTTP", 1, 1), 200, "OK"));
            when(resp.getHeaders(eq("Link")))
                    .thenReturn(new Header[]{new BasicHeader("Link", "<page9>; rel=\"next\"")});
            HttpEntity entity = mock(HttpEntity.class);
            when(resp.getEntity()).thenReturn(entity);
            when(entity.getContent()).thenReturn(new ByteArrayInputStream((NP1 + "\n").getBytes(StandardCharsets.UTF_8)));
            when(client.execute(any(HttpUriRequest.class))).thenReturn(resp);

            ClientSession session = mock(ClientSession.class);
            LegacyConnector.checkForNewNanopubs(session);

            // Only rel="prev" drives the backwards walk; rel="next" must not be followed.
            Mockito.verify(client, times(1)).execute(any(HttpUriRequest.class));
        }
    }

    // --- what a legacy server answers is not trusted to be a list of nanopubs -----------------

    /**
     * An error page is not a list of nanopubs: its lines used to be loaded as ids, and its
     * link followed.
     */
    @Test
    void anAnswerWithAnErrorStatusIsNotRead() throws Exception {
        try (MockedStatic<NanopubUtils> httpMock = mockStatic(NanopubUtils.class);
             MockedStatic<NanopubLoader> loaderMock = mockStatic(NanopubLoader.class)) {
            CloseableHttpClient client = mock(CloseableHttpClient.class);
            httpMock.when(NanopubUtils::getHttpClient).thenReturn(client);
            CloseableHttpResponse error = response(503, NP1 + "\n", "page1");
            when(client.execute(any(HttpUriRequest.class))).thenReturn(error);

            ClientSession session = mock(ClientSession.class);
            LegacyConnector.checkForNewNanopubs(session);

            loaderMock.verify(() -> NanopubLoader.loadFromPeer(any(ClientSession.class), anyString()), never());
            verify(client, times(1)).execute(any(HttpUriRequest.class));
        }
    }

    /**
     * A line that is not the trusty URI of a nanopub made the loader throw, which failed the
     * task that checks for new nanopubs. It is passed over, and the lines after it are loaded.
     */
    @Test
    void linesThatAreNoNanopubUrisArePassedOver() throws Exception {
        try (MockedStatic<NanopubUtils> httpMock = mockStatic(NanopubUtils.class);
             MockedStatic<NanopubLoader> loaderMock = mockStatic(NanopubLoader.class)) {
            ClientSession session = mock(ClientSession.class);
            loaderMock.when(() -> NanopubLoader.loadFromPeer(any(ClientSession.class), anyString())).thenReturn(true);
            serveList(httpMock, "", "<html>", "http://example.org/np1", "http://example.org/FA" + "1".repeat(43), "not a uri", NP1 + "\r", NP2);

            LegacyConnector.checkForNewNanopubs(session);

            loaderMock.verify(() -> NanopubLoader.loadFromPeer(session, NP1), times(1));
            loaderMock.verify(() -> NanopubLoader.loadFromPeer(session, NP2), times(1));
            loaderMock.verify(() -> NanopubLoader.loadFromPeer(any(ClientSession.class), anyString()), times(2));
        }
    }

    /**
     * A nanopub whose loading throws does not keep the ones after it from being loaded, and
     * is tried again like one that could not be fetched.
     */
    @Test
    void aNanopubWhoseLoadingFailsDoesNotStopTheOthers() throws Exception {
        try (MockedStatic<NanopubUtils> httpMock = mockStatic(NanopubUtils.class);
             MockedStatic<NanopubLoader> loaderMock = mockStatic(NanopubLoader.class)) {
            ClientSession session = mock(ClientSession.class);
            serveList(httpMock, NP1, NP2);
            loaderMock.when(() -> NanopubLoader.loadFromPeer(session, NP1)).thenThrow(new IllegalArgumentException("Not a trusty URI of type RA"));
            loaderMock.when(() -> NanopubLoader.loadFromPeer(session, NP2)).thenReturn(true);

            LegacyConnector.checkForNewNanopubs(session);
            loaderMock.verify(() -> NanopubLoader.loadFromPeer(session, NP2), times(1));

            // Not again before the pause is over, and again after it.
            now += LegacyConnector.FIRST_RETRY_PAUSE_MS - 1;
            LegacyConnector.checkForNewNanopubs(session);
            loaderMock.verify(() -> NanopubLoader.loadFromPeer(session, NP1), times(1));
            now += 1;
            LegacyConnector.checkForNewNanopubs(session);
            loaderMock.verify(() -> NanopubLoader.loadFromPeer(session, NP1), times(2));
        }
    }

    @Test
    void noMoreThanSoManyLinesAreReadOfAnAnswer() throws Exception {
        try (MockedStatic<NanopubUtils> httpMock = mockStatic(NanopubUtils.class);
             MockedStatic<NanopubLoader> loaderMock = mockStatic(NanopubLoader.class)) {
            ClientSession session = mock(ClientSession.class);
            loaderMock.when(() -> NanopubLoader.loadFromPeer(any(ClientSession.class), anyString())).thenReturn(true);
            String[] lines = new String[LegacyConnector.MAX_LINES_PER_FETCH + 50];
            for (int i = 0; i < lines.length; i++) {
                lines[i] = "http://example.org/np/RA" + String.format("%043d", i);
            }
            serveList(httpMock, lines);

            LegacyConnector.checkForNewNanopubs(session);

            loaderMock.verify(() -> NanopubLoader.loadFromPeer(any(ClientSession.class), anyString()), times(LegacyConnector.MAX_LINES_PER_FETCH));
        }
    }

    @Test
    void aLineLongerThanAnyUriEndsTheReading() throws Exception {
        try (MockedStatic<NanopubUtils> httpMock = mockStatic(NanopubUtils.class);
             MockedStatic<NanopubLoader> loaderMock = mockStatic(NanopubLoader.class)) {
            ClientSession session = mock(ClientSession.class);
            loaderMock.when(() -> NanopubLoader.loadFromPeer(any(ClientSession.class), anyString())).thenReturn(true);
            serveList(httpMock, NP1, "x".repeat(LegacyConnector.MAX_LINE_LENGTH + 1) + NP3, NP2);

            // Does not throw: the task that checks for new nanopubs goes on.
            LegacyConnector.checkForNewNanopubs(session);

            loaderMock.verify(() -> NanopubLoader.loadFromPeer(session, NP1), times(1));
            loaderMock.verify(() -> NanopubLoader.loadFromPeer(any(ClientSession.class), anyString()), times(1));
        }
    }

    @Test
    void readLineGivesTheLinesAsTheyAre() throws Exception {
        java.io.Reader in = new java.io.StringReader("one\ntwo\r\n\nlast");
        assertEquals("one", LegacyConnector.readLine(in));
        assertEquals("two", LegacyConnector.readLine(in));
        assertEquals("", LegacyConnector.readLine(in));
        assertEquals("last", LegacyConnector.readLine(in));
        assertNull(LegacyConnector.readLine(in));
        assertEquals("y".repeat(LegacyConnector.MAX_LINE_LENGTH),
                LegacyConnector.readLine(new java.io.StringReader("y".repeat(LegacyConnector.MAX_LINE_LENGTH) + "\n")));
        assertThrows(IOException.class, () -> LegacyConnector.readLine(new java.io.StringReader("y".repeat(LegacyConnector.MAX_LINE_LENGTH + 1))));
    }

    /**
     * What is remembered of the nanopubs seen is bounded: a server listing ever new ones does
     * not fill the memory. One that was forgotten is looked up again.
     */
    @Test
    void noMoreThanSoManyNanopubsAreRemembered() throws Exception {
        try (MockedStatic<NanopubUtils> httpMock = mockStatic(NanopubUtils.class);
             MockedStatic<NanopubLoader> loaderMock = mockStatic(NanopubLoader.class)) {
            ClientSession session = mock(ClientSession.class);
            loaderMock.when(() -> NanopubLoader.loadFromPeer(any(ClientSession.class), anyString())).thenReturn(true);
            int perFetch = LegacyConnector.MAX_LINES_PER_FETCH;
            int fetches = LegacyConnector.MAX_REMEMBERED / perFetch + 1;
            for (int f = 0; f < fetches; f++) {
                String[] lines = new String[perFetch];
                for (int i = 0; i < perFetch; i++) {
                    lines[i] = "http://example.org/np/RA" + String.format("%043d", f * perFetch + i);
                }
                serveList(httpMock, lines);
                LegacyConnector.checkForNewNanopubs(session);
            }
            assertEquals(LegacyConnector.MAX_REMEMBERED, LegacyConnector.remembered());

            // The first ones have been forgotten, the last ones have not.
            String first = "http://example.org/np/RA" + String.format("%043d", 0);
            String last = "http://example.org/np/RA" + String.format("%043d", fetches * perFetch - 1);
            serveList(httpMock, first, last);
            LegacyConnector.checkForNewNanopubs(session);
            loaderMock.verify(() -> NanopubLoader.loadFromPeer(session, first), times(2));
            loaderMock.verify(() -> NanopubLoader.loadFromPeer(session, last), times(1));
        }
    }

}
