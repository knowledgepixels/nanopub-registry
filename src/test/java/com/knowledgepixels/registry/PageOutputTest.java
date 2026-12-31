package com.knowledgepixels.registry;

import com.knowledgepixels.registry.store.MongoRegistryReader;
import com.knowledgepixels.registry.utils.FakeEnv;
import com.knowledgepixels.registry.utils.PageMocks;
import com.knowledgepixels.registry.utils.TestUtils;
import io.vertx.core.http.HttpMethod;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Tests for {@link Page}'s output helpers and the registry headers it stamps on every
 * response. Those headers are the contract peers use to decide whether to sync, so
 * they are asserted explicitly. {@link PageTest} covers request parsing.
 */
class PageOutputTest {

    /**
     * A minimal concrete Page; the base class does all the work under test.
     */
    private static Page page(PageMocks.Db db, PageMocks.MockContext ctx) {
        return new Page(MongoRegistryReader.of(db.session), ctx.context) {
            @Override
            protected void show() {
            }
        };
    }

    @Test
    void printAndPrintlnWriteToTheResponse() {
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            PageMocks.MockContext ctx = PageMocks.context("/anything");

            Page p = page(db, ctx);
            p.print("a");
            p.println("b");
            p.print("c");
            assertEquals("", ctx.body(), "collected first: every write is a message to the event loop");

            p.flush();
            assertEquals("ab\nc", ctx.body());
            p.flush();
            assertEquals("ab\nc", ctx.body(), "written once");
        }
    }

    /**
     * A listing is printed as millions of short strings. They are written to the response in
     * pieces of {@link Page#WRITE_CHARS} and not one by one, and the rest when the page ends.
     */
    @Test
    void whatIsPrintedIsWrittenInLargePieces() {
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            PageMocks.MockContext ctx = PageMocks.context("/anything");
            Page p = page(db, ctx);
            String line = "0123456789abcdef";
            int lines = 3 * Page.WRITE_CHARS / line.length() + 5;
            for (int i = 0; i < lines; i++) {
                p.print(line);
            }
            verify(ctx.response, org.mockito.Mockito.times(3)).write(anyString());
            assertEquals(3 * Page.WRITE_CHARS, ctx.body().length());

            Page.end(p, ctx.context);
            assertEquals(lines * line.length(), ctx.body().length(), "the rest is written when the page ends");
            verify(ctx.response).end();
        }
    }

    @Test
    void aPageThatCouldNotBeMadeIsEndedAllTheSame() {
        PageMocks.MockContext ctx = PageMocks.context("/anything");
        Page.end(null, ctx.context);
        verify(ctx.response).end();
    }

    /**
     * A listing is written as fast as its store delivers. What the client has not taken yet
     * is kept in memory, so the writing waits for a client that is behind.
     */
    @Test
    void writingWaitsForAClientThatIsBehind() {
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            PageMocks.MockContext ctx = PageMocks.context("/anything");
            // Behind for the first seven looks, caught up at the eighth.
            when(ctx.response.writeQueueFull()).thenReturn(true, true, true, true, true, true, true, false);

            Page p = page(db, ctx);
            long start = System.nanoTime();
            p.print("a");
            p.flush();
            long waitedMicros = (System.nanoTime() - start) / 1_000;
            p.print("b");
            p.flush();

            assertEquals("ab", ctx.body());
            assertTrue(waitedMicros >= 1_000, "waited " + waitedMicros + " µs for the client");
        }
    }

    /**
     * A listing of minutes is not written to the end for a client that has gone.
     */
    @Test
    void nothingIsWrittenForAClientThatHasGone() {
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            PageMocks.MockContext ctx = PageMocks.context("/anything");
            Page p = page(db, ctx);
            p.print("a");
            p.flush();

            when(ctx.response.closed()).thenReturn(true);
            p.print("b");
            assertThrows(Page.ClientGone.class, p::flush);
            assertEquals("a", ctx.body());

            // Gone while the writing waited for it.
            when(ctx.response.closed()).thenReturn(false, true);
            when(ctx.response.writeQueueFull()).thenReturn(true);
            p.print("c");
            assertThrows(Page.ClientGone.class, p::flush);
        }
    }

    /**
     * A client that takes a little every now and then is not gone, and holds the thread that
     * writes for it all the same. It is given up once it has read too little for a stretch,
     * and the response is not ended, so that it does not take the part for the whole.
     */
    @Test
    void aClientThatReadsTooSlowlyIsGivenUp() {
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            PageMocks.MockContext ctx = PageMocks.context("/nanopubs.json");
            io.vertx.core.http.HttpConnection connection = org.mockito.Mockito.mock(io.vertx.core.http.HttpConnection.class);
            when(ctx.request.connection()).thenReturn(connection);
            // Behind, and stays behind.
            when(ctx.response.writeQueueFull()).thenReturn(true);

            Page p = page(db, ctx);
            p.setPace(new ClientPace(8192, 100));
            p.print("a");
            long start = System.currentTimeMillis();
            Page.ClientGone gone = assertThrows(Page.ClientGone.class, p::flush);
            long waited = System.currentTimeMillis() - start;

            assertTrue(gone.getMessage().contains("less than 8192 bytes a second"), gone.getMessage());
            assertTrue(waited >= 100 && waited < 10_000, "given up after " + waited + " ms");
            verify(connection).close();
            Page.end(p, ctx.context);
            verify(ctx.response, never()).end();
        }
    }

    /**
     * What is not printed goes to the response through a stream of bytes, in the same pieces.
     */
    @Test
    void bytesAreWrittenInPiecesAfterWhatWasPrinted() throws Exception {
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            PageMocks.MockContext ctx = PageMocks.context("/anything");
            Page p = page(db, ctx);
            p.print("head:");
            byte[] bytes = new byte[2 * Page.WRITE_CHARS + 100];
            java.util.Arrays.fill(bytes, (byte) 'x');
            try (java.io.OutputStream out = p.bytes()) {
                out.write(bytes, 0, 10);
                out.write('x');
                out.flush();
                assertEquals("head:", ctx.body(), "a flush does not send a piece that is not full");
                out.write(bytes, 11, bytes.length - 11);
                assertEquals(5 + 2 * Page.WRITE_CHARS, ctx.body().length(), "full pieces are sent");
            }
            assertEquals("head:" + new String(bytes, java.nio.charset.StandardCharsets.US_ASCII), ctx.body());
            verify(ctx.response, org.mockito.Mockito.times(3)).write(org.mockito.ArgumentMatchers.any(io.vertx.core.buffer.Buffer.class));
        }
    }

    /**
     * A stream of nanopubs as a store delivers it, which fails after so many of them.
     */
    private static org.nanopub.jelly.NanopubStream nanopubs(int count, int failAfter) throws Exception {
        org.nanopub.Nanopub np = com.knowledgepixels.registry.utils.ReadOnlyFixtures.simple(
                com.knowledgepixels.registry.utils.ReadOnlyFixtures.KEY1, "a nanopub", com.knowledgepixels.registry.utils.ReadOnlyFixtures.TYPE_A);
        byte[] jelly = org.nanopub.jelly.JellyUtils.writeNanopubForDB(np);
        java.util.Iterator<Document> docs = new java.util.Iterator<>() {
            private int i;

            @Override
            public boolean hasNext() {
                return i < count;
            }

            @Override
            public Document next() {
                if (i == failAfter) {
                    throw new IllegalStateException("the store has gone");
                }
                return new Document("jelly", new org.bson.types.Binary(jelly)).append("counter", (long) ++i);
            }
        };
        return org.nanopub.jelly.NanopubStream.fromMongoCursorWithCounter(new com.knowledgepixels.registry.store.DocumentCursor(docs));
    }

    @Test
    void aJellyStreamIsWrittenAsItComes() throws Exception {
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            PageMocks.MockContext ctx = PageMocks.context("/nanopubs.jelly");
            Page p = page(db, ctx);
            p.writeJelly(nanopubs(200, -1));
            int afterStream = ctx.body().length();
            assertTrue(afterStream > 3 * Page.WRITE_CHARS, "a stream of " + afterStream + " bytes");
            verify(ctx.response, org.mockito.Mockito.atLeast(4)).write(org.mockito.ArgumentMatchers.any(io.vertx.core.buffer.Buffer.class));
            Page.end(p, ctx.context);
            verify(ctx.response).end();
        }
    }

    /**
     * A Jelly stream has no mark at its end: one that breaks off reads as a shorter one. A
     * client that got a part must not be told that this was all.
     */
    @Test
    void aJellyStreamThatFailsAfterAPartWasWrittenIsNotEnded() throws Exception {
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            PageMocks.MockContext ctx = PageMocks.context("/nanopubs.jelly");
            io.vertx.core.http.HttpConnection connection = org.mockito.Mockito.mock(io.vertx.core.http.HttpConnection.class);
            when(ctx.request.connection()).thenReturn(connection);
            Page p = page(db, ctx);

            assertThrows(Page.ClientGone.class, () -> p.writeJelly(nanopubs(200, 150)));
            assertTrue(ctx.body().length() >= Page.WRITE_CHARS, "a part was written");
            verify(connection).close();
            Page.end(p, ctx.context);
            verify(ctx.response, never()).end();
        }
    }

    /**
     * With nothing written yet, the failure is the store's, and is answered as one.
     */
    @Test
    void aJellyStreamThatFailsAtOnceFailsTheRequest() throws Exception {
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            PageMocks.MockContext ctx = PageMocks.context("/nanopubs.jelly");
            Page p = page(db, ctx);
            RuntimeException ex = assertThrows(RuntimeException.class, () -> p.writeJelly(nanopubs(200, 0)));
            assertTrue(!(ex instanceof Page.ClientGone), "not given up: " + ex);
            assertEquals("", ctx.body());
            Page.end(p, ctx.context);
            verify(ctx.response).end();
        }
    }

    @Test
    void aJellyStreamIsNotWrittenOnForAClientThatHasGone() throws Exception {
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            PageMocks.MockContext ctx = PageMocks.context("/nanopubs.jelly");
            Page p = page(db, ctx);
            when(ctx.response.closed()).thenReturn(true);
            assertThrows(Page.ClientGone.class, () -> p.writeJelly(nanopubs(200, -1)));
            assertEquals("", ctx.body(), "nothing is written, and the store is not read to the end");
        }
    }

    @Test
    void headRequestsGetHeadersButNoBody() {
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            PageMocks.MockContext ctx = PageMocks.context("/anything", HttpMethod.HEAD, Map.of(), null);

            Page p = page(db, ctx);
            p.println("this must not be sent");

            assertEquals("", ctx.body(), "HEAD responses carry no body");
        }
    }

    @Test
    void htmlHeaderAndFooterWrapTheDocument() {
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            PageMocks.MockContext ctx = PageMocks.context("/anything");

            Page p = page(db, ctx);
            p.printHtmlHeader("My Title");
            p.printHtmlFooter();
            p.flush();

            String body = ctx.body();
            assertTrue(body.startsWith("<!DOCTYPE HTML>"), "emits a doctype");
            assertTrue(body.contains("<title>My Title</title>"), "uses the given title");
            assertTrue(body.contains("href=\"/style.css\""), "links the stylesheet");
            assertTrue(body.trim().endsWith("</body></html>"), "closes the document");
        }
    }

    @Test
    void escapeHtmlNeutralisesMarkup() {
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            PageMocks.MockContext ctx = PageMocks.context("/anything");

            assertEquals("&lt;script&gt;alert(1)&lt;/script&gt;",
                    page(db, ctx).escapeHtml("<script>alert(1)</script>"));
        }
    }

    @Test
    void everyResponseCarriesTheRegistryHeaders() {
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            PageMocks.MockContext ctx = PageMocks.context("/anything");

            page(db, ctx);

            // Peers read these headers to decide whether and from where to sync.
            verify(ctx.response).putHeader("Nanopub-Registry-Status", "ready");
            verify(ctx.response).putHeader("Nanopub-Registry-Setup-Id", "1");
            verify(ctx.response).putHeader("Nanopub-Registry-Trust-State-Counter", "0");
            verify(ctx.response).putHeader("Nanopub-Registry-Trust-State-Hash", "abcdef1234567890");
            verify(ctx.response).putHeader("Nanopub-Registry-Trust-Network-Hash", "fedcba0987654321");
            verify(ctx.response).putHeader("Nanopub-Registry-Load-Counter", "0");
            verify(ctx.response).putHeader("Nanopub-Registry-Nanopub-Count", "0");
            verify(ctx.response).putHeader("Nanopub-Registry-Test-Instance", "false");
            verify(ctx.response).putHeader("Nanopub-Registry-Version", Utils.getVersion());
            // Unset coverage falls back to the permissive defaults.
            verify(ctx.response).putHeader("Nanopub-Registry-Coverage-Types", "all");
            verify(ctx.response).putHeader("Nanopub-Registry-Coverage-Agents", "viaSetting");
        }
    }

    /**
     * The headers advertise the coverage this registry runs with. They used to repeat a copy
     * stored in the database at first launch, which kept naming explicit pubkeys long after
     * they had been taken out of the configuration; such a copy is ignored now.
     */
    @Test
    void configuredCoverageIsAdvertisedInTheHeaders() {
        FakeEnv fakeEnv = TestUtils.setupFakeEnv();
        fakeEnv.addVariable("REGISTRY_COVERAGE_TYPES", "http://example.org/TypeA")
                .addVariable("REGISTRY_COVERAGE_AGENTS", "abc123:5000").build();
        CoverageFilter.init();
        AgentFilter.init();
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock, List.of(
                    new Document("_id", "status").append("value", "ready"),
                    new Document("_id", "setupId").append("value", 1L),
                    new Document("_id", "testInstance").append("value", true),
                    new Document("_id", "coverageTypes").append("value", "http://example.org/StoredLongAgo"),
                    new Document("_id", "coverageAgents").append("value", "viaSetting def456:100000")));
            PageMocks.MockContext ctx = PageMocks.context("/anything");

            page(db, ctx);

            verify(ctx.response).putHeader("Nanopub-Registry-Coverage-Types", "http://example.org/TypeA");
            verify(ctx.response).putHeader("Nanopub-Registry-Coverage-Agents", "abc123:5000");
            verify(ctx.response).putHeader("Nanopub-Registry-Test-Instance", "true");
        } finally {
            fakeEnv.reset();
            CoverageFilter.init();
            AgentFilter.init();
        }
    }

    @Test
    void missingServerInfoIsRenderedAsNullRatherThanFailing() {
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            // A registry that has not finished INIT_DB yet has no serverInfo at all.
            PageMocks.Db db = PageMocks.mockDb(dbMock, List.of());
            PageMocks.MockContext ctx = PageMocks.context("/anything");

            page(db, ctx);

            verify(ctx.response).putHeader("Nanopub-Registry-Status", "null");
            verify(ctx.response).putHeader("Nanopub-Registry-Test-Instance", "false");
            // Without a network hash the header is left out, not sent as "null": its absence is
            // what tells a reader to fall back to the trust state hash, as for an older registry.
            verify(ctx.response, never()).putHeader(eq("Nanopub-Registry-Trust-Network-Hash"), anyString());
        }
    }

}
