package com.knowledgepixels.registry;

import com.knowledgepixels.registry.utils.PageMocks;
import com.mongodb.client.FindIterable;
import io.vertx.core.http.HttpMethod;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What the pages print comes from nanopubs, peers, request parameters and store files, and is
 * text of whoever wrote it. These tests give the pages markup where they expect names, IRIs
 * and hashes, and check that none of it reaches the browser as markup: it is escaped in the
 * HTML pages, a link is only made to an http(s) IRI, and what is not an HTML page is never
 * sent as one.
 */
class PageEscapingTest {

    private static final String ARTIFACT_CODE = "RAeFsphUvGCAkryLarEz5mTQm3Wk4Yx5XCi5jY3Rfkn6k";
    private static final String PUBKEY = "a".repeat(64);
    private static final String SCRIPT = "<script>alert(1)</script>";
    private static final String BREAKOUT = "x\"><img src=x onerror=alert(1)>";

    /**
     * A nanopub with markup in a literal, as anyone can publish one.
     */
    private static final String TRIG_CONTENT = """
            @prefix : <http://example.org/np1#> .
            @prefix np: <http://www.nanopub.org/nschema#> .
            @prefix prov: <http://www.w3.org/ns/prov#> .
            @prefix dct: <http://purl.org/dc/terms/> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            :Head {
              <http://example.org/np1> a np:Nanopublication ;
                np:hasAssertion :assertion ;
                np:hasProvenance :provenance ;
                np:hasPublicationInfo :pubinfo .
            }
            :assertion {
              <http://example.org/subject> <http://example.org/predicate> "<script>alert(1)</script>" .
            }
            :provenance {
              :assertion prov:wasAttributedTo <http://example.org/someone> .
            }
            :pubinfo {
              <http://example.org/np1> dct:created "2026-01-01T00:00:00Z"^^xsd:dateTime .
            }
            """;

    private static void stubNanopub(PageMocks.Db db, String fullId) {
        FindIterable<Document> it = PageMocks.findIterable(List.of(
                new Document("_id", ARTIFACT_CODE).append("fullId", fullId).append("content", TRIG_CONTENT)));
        when(db.collection(Collection.NANOPUBS.toString()).find(any(Document.class))).thenReturn(it);
    }

    private static void assertNoMarkup(String body) {
        assertFalse(body.contains("<script>"), body);
        assertFalse(body.contains("<img"), body);
    }

    // --- what is not an HTML page is not sent as one ---------------------------

    /**
     * A path may end in {@code .html}. That used to send whatever was served as
     * {@code text/html}: the TriG, N-Quads or JSON-LD of a nanopub, with its literals as they
     * are, which a browser ran. It is sent as plain text now.
     */
    @ParameterizedTest
    @ValueSource(strings = {".trig.html", ".nq.html", ".jsonld.html", ".xml.html", ".html"})
    void aNanopubAskedForWithHtmlAtTheEndIsSentAsPlainText(String suffix) {
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            stubNanopub(db, "https://w3id.org/np/" + ARTIFACT_CODE);

            // No Accept header: the last one is served as TriG.
            PageMocks.MockContext ctx = PageMocks.context("/np/" + ARTIFACT_CODE + suffix);
            NanopubPage.show(ctx.context);

            // TriG is printed; the other formats are written to the response in one piece.
            if (ctx.body().isEmpty()) {
                verify(ctx.response).write(org.mockito.ArgumentMatchers.contains("alert(1)"), org.mockito.ArgumentMatchers.anyString());
            } else {
                assertTrue(ctx.body().contains(SCRIPT), "the nanopub is served as it is: " + ctx.body());
            }
            verify(ctx.response).putHeader("Content-Type", "text/plain");
            verify(ctx.response, never()).putHeader("Content-Type", "text/html");
        }
    }

    /**
     * The HTML page of a nanopub is HTML, with or without {@code .html}, and has the content
     * escaped.
     */
    @ParameterizedTest
    @ValueSource(strings = {"", ".html"})
    void theHtmlPageOfANanopubIsSentAsHtmlAndEscaped(String suffix) {
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            stubNanopub(db, "https://w3id.org/np/" + ARTIFACT_CODE);

            PageMocks.MockContext ctx = PageMocks.contextAccepting("/np/" + ARTIFACT_CODE + suffix, "text/html");
            NanopubPage.show(ctx.context);

            verify(ctx.response).putHeader("Content-Type", "text/html");
            assertTrue(ctx.body().contains("<h1>Nanopublication</h1>"));
            assertTrue(ctx.body().contains("&lt;script&gt;alert(1)&lt;/script&gt;"), ctx.body());
            assertNoMarkup(ctx.body());
        }
    }

    @Test
    void aListAskedForWithHtmlAtTheEndIsSentAsPlainText() {
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            db.stubFindAll(Collection.ACCOUNTS.toString(), List.of(
                    new Document("pubkey", PUBKEY).append("agent", "https://example.org/a").append("name", SCRIPT)));

            PageMocks.MockContext ctx = PageMocks.context("/list.json.html");
            ListPage.show(ctx.context);

            assertTrue(ctx.body().contains(SCRIPT), "JSON is served as it is: " + ctx.body());
            verify(ctx.response).putHeader("Content-Type", "text/plain");
            verify(ctx.response, never()).putHeader("Content-Type", "text/html");
        }
    }

    @Test
    void aTrustStateAskedForWithHtmlAtTheEndIsSentAsPlainText() {
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            db.stubFindAll(Collection.TRUST_STATE_SNAPSHOTS.toString(), List.of());

            PageMocks.MockContext ctx = PageMocks.context("/trust-state.json.html");
            TrustStatePage.show(ctx.context);

            verify(ctx.response).putHeader("Content-Type", "text/plain");
            verify(ctx.response, never()).putHeader("Content-Type", "text/html");
        }
    }

    @Test
    void theInfoAskedForWithHtmlAtTheEndIsSentAsPlainText() {
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            stubMainPage(dbMock, db);

            PageMocks.MockContext ctx = PageMocks.context("/.json.html");
            MainPage.show(ctx.context);

            assertTrue(ctx.body().contains("\"setupId\""), ctx.body());
            verify(ctx.response).putHeader("Content-Type", "text/plain");
            verify(ctx.response, never()).putHeader("Content-Type", "text/html");
        }
    }

    // --- the nanopub page -------------------------------------------------------

    /**
     * The URI of a nanopub is linked to. One that is not an http(s) IRI is shown and not
     * linked to: a click on a {@code javascript:} link runs it.
     */
    @Test
    void aNanopubUriThatIsNoHttpIriIsNotLinkedTo() {
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            stubNanopub(db, "javascript:alert(1)//" + ARTIFACT_CODE);

            PageMocks.MockContext ctx = PageMocks.contextAccepting("/np/" + ARTIFACT_CODE, "text/html");
            NanopubPage.show(ctx.context);

            assertFalse(ctx.body().contains("href=\"javascript:"), ctx.body());
            assertTrue(ctx.body().contains("<p><code>javascript:alert(1)//" + ARTIFACT_CODE + "</code></p>"), ctx.body());
        }
    }

    @Test
    void aNanopubUriIsEscapedInItsLink() {
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            stubNanopub(db, "https://example.org/x\">" + SCRIPT + "/" + ARTIFACT_CODE);

            PageMocks.MockContext ctx = PageMocks.contextAccepting("/np/" + ARTIFACT_CODE, "text/html");
            NanopubPage.show(ctx.context);

            assertNoMarkup(ctx.body());
            assertTrue(ctx.body().contains("<a href=\"https://example.org/x&quot;&gt;&lt;script&gt;alert(1)&lt;/script&gt;/" + ARTIFACT_CODE + "\">"), ctx.body());
        }
    }

    // --- the list pages ---------------------------------------------------------

    @Test
    void theTrustStateListEscapesNamesAgentsAndPubkeys() {
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            db.stubFindAll(Collection.ACCOUNTS.toString(), List.of(
                    new Document("pubkey", BREAKOUT).append("agent", "https://example.org/" + SCRIPT).append("name", SCRIPT)
                            .append("status", SCRIPT).append("depth", 1).append("ratio", 0.5).append("quota", 1000)));

            PageMocks.MockContext ctx = PageMocks.contextAccepting("/list", "text/html");
            ListPage.show(ctx.context);

            String body = ctx.body();
            assertNoMarkup(body);
            assertTrue(body.contains("(&lt;script&gt;alert(1)&lt;/script&gt;)"), "the name is shown as text: " + body);
            assertTrue(body.contains("status: &lt;script&gt;"), body);
            assertTrue(body.contains("/list/x&quot;&gt;&lt;img"), "the pubkey cannot end its attribute: " + body);
        }
    }

    /**
     * The {@code id} of {@code /agentAccounts} goes into the title and the heading of the
     * page, whether or not this registry knows such an agent: a link with markup for an id
     * had it run in the browser of whoever followed it.
     */
    @Test
    void theIdOfAnAgentIsNotReflectedAsMarkup() {
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            db.stubFindFiltered(Collection.ACCOUNTS.toString(), List.of());

            PageMocks.MockContext ctx = PageMocks.context("/agentAccounts", HttpMethod.GET, Map.of("id", "</title>" + SCRIPT), "text/html");
            ListPage.show(ctx.context);

            String body = ctx.body();
            assertNoMarkup(body);
            assertEquals(1, body.split("</title>", -1).length - 1, "the title is ended once, by the page: " + body);
            assertTrue(body.contains("<h1>Accounts of Agent &lt;/title&gt;&lt;script&gt;alert(1)&lt;/script&gt;</h1>"), body);
        }
    }

    @Test
    void theAgentPageEscapesItsIdAndNameAndOnlyLinksToHttpIris() {
        String agentId = "javascript:alert(1)//" + BREAKOUT;
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            db.stubGetOne(Collection.AGENTS.toString(), new Document("agent", agentId),
                    new Document("agent", agentId).append("name", SCRIPT).append("accountCount", 1)
                            .append("avgPathCount", 1.5).append("totalRatio", 0.5));

            PageMocks.MockContext ctx = PageMocks.context("/agent", HttpMethod.GET, Map.of("id", agentId), "text/html");
            ListPage.show(ctx.context);

            String body = ctx.body();
            assertNoMarkup(body);
            assertFalse(body.contains("href=\"javascript:"), body);
            assertTrue(body.contains("<li>Name: &lt;script&gt;alert(1)&lt;/script&gt;</li>"), body);
            assertTrue(body.contains("<p><code>javascript:alert(1)//x&quot;&gt;&lt;img"), "the id is shown, without a link: " + body);
        }
    }

    @Test
    void theAgentPageLinksToAnHttpIri() {
        String agentId = "https://orcid.org/0000-0000-0000-0001";
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            db.stubGetOne(Collection.AGENTS.toString(), new Document("agent", agentId),
                    new Document("agent", agentId).append("name", "Alice").append("accountCount", 1)
                            .append("avgPathCount", 1.5).append("totalRatio", 0.5));

            PageMocks.MockContext ctx = PageMocks.context("/agent", HttpMethod.GET, Map.of("id", agentId), "text/html");
            ListPage.show(ctx.context);

            assertTrue(ctx.body().contains("<p><a href=\"" + agentId + "\"><code>" + agentId + "</code></a></p>"), ctx.body());
        }
    }

    @Test
    void theAgentListEscapesNamesAndAgents() {
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            db.stubFindAll(Collection.AGENTS.toString(), List.of(
                    new Document("agent", "https://example.org/" + SCRIPT).append("name", SCRIPT).append("accountCount", 1)
                            .append("totalRatio", 0.5).append("avgPathCount", 2.0)));

            PageMocks.MockContext ctx = PageMocks.contextAccepting("/agents", "text/html");
            ListPage.show(ctx.context);

            assertNoMarkup(ctx.body());
            assertTrue(ctx.body().contains("(&lt;script&gt;alert(1)&lt;/script&gt;)"), ctx.body());
        }
    }

    /**
     * The pubkeys of the lists were taken from the peers as they gave them, so one could be
     * any string, and ended the attribute of its link.
     */
    @Test
    void thePubkeyListEscapesPubkeys() {
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            db.stubDistinct("lists", "pubkey", List.of(BREAKOUT, SCRIPT));
            db.stubFindFiltered("lists", List.of());

            PageMocks.MockContext ctx = PageMocks.contextAccepting("/pubkeys", "text/html");
            ListPage.show(ctx.context);

            assertNoMarkup(ctx.body());
            assertTrue(ctx.body().contains("<a href=\"/list/x&quot;&gt;&lt;img src=x onerror=alert(1)&gt;\">"), ctx.body());
        }
    }

    @Test
    void theListsOfAPubkeyEscapeTheTypes() {
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            db.stubFindFiltered("lists", List.of(new Document("pubkey", PUBKEY).append("type", BREAKOUT)));

            PageMocks.MockContext ctx = PageMocks.contextAccepting("/list/" + PUBKEY, "text/html");
            ListPage.show(ctx.context);

            assertNoMarkup(ctx.body());
        }
    }

    // --- the trust state page ---------------------------------------------------

    @Test
    void theTrustStatePageEscapesNamesAgentsAndPubkeys() {
        String hash = "abcdef1234567890";
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            db.stubFindFiltered(Collection.TRUST_STATE_SNAPSHOTS.toString(), List.of(
                    new Document("_id", hash).append("trustStateCounter", 42L).append("trustNetworkHash", SCRIPT)
                            .append("accounts", List.of(new Document("pubkey", BREAKOUT)
                                    .append("agent", "https://example.org/" + SCRIPT).append("name", SCRIPT)
                                    .append("introNanopub", "http://example.org/" + ARTIFACT_CODE)
                                    .append("status", SCRIPT).append("depth", 1)))));

            PageMocks.MockContext ctx = PageMocks.contextAccepting("/trust-state/" + hash, "text/html");
            TrustStatePage.show(ctx.context);

            String body = ctx.body();
            assertNoMarkup(body);
            assertTrue(body.contains("(&lt;script&gt;alert(1)&lt;/script&gt;)"), "the name is shown as text: " + body);
            assertTrue(body.contains("/np/" + ARTIFACT_CODE + "\">intro</a>"), "the link to the introduction is as before: " + body);
        }
    }

    // --- the main page ----------------------------------------------------------

    private static void stubMainPage(MockedStatic<RegistryDB> dbMock, PageMocks.Db db) {
        dbMock.when(() -> RegistryDB.getValue(db.session, Collection.SETTING.toString(), "original")).thenReturn(BREAKOUT);
        dbMock.when(() -> RegistryDB.getValue(db.session, Collection.SETTING.toString(), "current")).thenReturn(BREAKOUT);
        when(db.collection(Collection.AGENTS.toString()).countDocuments(db.session)).thenReturn(0L);
        when(db.collection(Collection.ACCOUNTS.toString()).countDocuments(db.session)).thenReturn(0L);
        when(db.collection(Collection.TRUST_STATE_SNAPSHOTS.toString()).countDocuments(db.session)).thenReturn(0L);
        db.stubFindFiltered("lists", List.of());
    }

    /**
     * On a read-only registry the status and the setting come from the file it serves, which
     * anyone can have built.
     */
    @Test
    void theMainPageEscapesWhatTheStoreSaysAboutItself() {
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            List<Document> serverInfo = new ArrayList<>(PageMocks.DEFAULT_SERVER_INFO);
            serverInfo.removeIf(d -> List.of("status", "trustStateHash", "lastTrustStateUpdate").contains(d.getString("_id")));
            serverInfo.add(new Document("_id", "status").append("value", SCRIPT));
            serverInfo.add(new Document("_id", "trustStateHash").append("value", BREAKOUT));
            serverInfo.add(new Document("_id", "lastTrustStateUpdate").append("value", SCRIPT));
            PageMocks.Db db = PageMocks.mockDb(dbMock, serverInfo);
            stubMainPage(dbMock, db);

            PageMocks.MockContext ctx = PageMocks.contextAccepting("/", "text/html");
            MainPage.show(ctx.context);

            String body = ctx.body();
            assertNoMarkup(body);
            assertTrue(body.contains("<em>status:</em> &lt;script&gt;alert(1)&lt;/script&gt;"), body);
            assertTrue(body.contains("<em>originalSetting:</em> <a href=\"/np/x&quot;&gt;&lt;img"), body);
        }
    }

    // --- the helpers ------------------------------------------------------------

    @Test
    void onlyHttpIrisAreLinkedTo() {
        assertTrue(Page.isLinkable("https://w3id.org/np/" + ARTIFACT_CODE));
        assertTrue(Page.isLinkable("http://example.org/a?b=c#d"));
        assertTrue(Page.isLinkable("HTTPS://example.org/"));
        assertFalse(Page.isLinkable("javascript:alert(1)"));
        assertFalse(Page.isLinkable("JavaScript:alert(1)//https://example.org/"));
        assertFalse(Page.isLinkable("data:text/html,<script>alert(1)</script>"));
        assertFalse(Page.isLinkable(" https://example.org/"));
        assertFalse(Page.isLinkable("https://example.org/a b"));
        assertFalse(Page.isLinkable("https://example.org/a\nb"));
        assertFalse(Page.isLinkable("urn:uuid:1234"));
        assertFalse(Page.isLinkable("https://"));
        assertFalse(Page.isLinkable(""));
        assertFalse(Page.isLinkable(null));
    }

    @Test
    void aValueIsEscapedWhateverItsType() {
        try (MockedStatic<RegistryDB> dbMock = mockStatic(RegistryDB.class)) {
            PageMocks.Db db = PageMocks.mockDb(dbMock);
            Page page = new Page(com.knowledgepixels.registry.store.MongoRegistryReader.of(db.session), PageMocks.context("/").context) {
                @Override
                protected void show() {
                }
            };
            assertEquals("&lt;b&gt; &amp; &quot;c&quot;", page.escapeHtml("<b> & \"c\""));
            assertEquals("42", page.escapeHtml(42L));
            assertEquals("&lt;b&gt;", page.escapeHtml(new StringBuilder("<b>")));
            assertNull(page.escapeHtml(null));
        }
    }

}
