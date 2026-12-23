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

            assertEquals("ab\nc", ctx.body());
        }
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
            // Behind for the first three looks, caught up at the fourth.
            when(ctx.response.writeQueueFull()).thenReturn(true, true, true, false);

            Page p = page(db, ctx);
            long start = System.nanoTime();
            p.print("a");
            long waitedMs = (System.nanoTime() - start) / 1_000_000;
            p.print("b");

            assertEquals("ab", ctx.body());
            assertTrue(waitedMs >= 5, "waited " + waitedMs + " ms for the client");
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

            when(ctx.response.closed()).thenReturn(true);
            assertThrows(Page.ClientGone.class, () -> p.print("b"));
            assertEquals("a", ctx.body());

            // Gone while the writing waited for it.
            when(ctx.response.closed()).thenReturn(false, true);
            when(ctx.response.writeQueueFull()).thenReturn(true);
            assertThrows(Page.ClientGone.class, () -> p.print("c"));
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
