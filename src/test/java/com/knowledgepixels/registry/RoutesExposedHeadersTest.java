package com.knowledgepixels.registry;

import io.vertx.core.MultiMap;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Which headers of an answer a page of another origin is allowed to read.
 */
class RoutesExposedHeadersTest {

    private static final String EXPOSE = "Access-Control-Expose-Headers";

    @Test
    void namesTheStatusHeadersOfTheAnswer() {
        MultiMap headers = MultiMap.caseInsensitiveMultiMap()
                .add("Content-Type", "text/html")
                .add("Nanopub-Registry-Version", "1.0.0")
                .add("Nanopub-Registry-Status", "ready")
                .add("X-Content-Type-Options", "nosniff");

        Routes.exposeStatusHeaders(headers);

        assertEquals("Nanopub-Registry-Status, Nanopub-Registry-Version", headers.get(EXPOSE));
    }

    @Test
    void keepsTheNamesThatAreListedAlready() {
        MultiMap headers = MultiMap.caseInsensitiveMultiMap()
                .add(EXPOSE, "Accept-Ranges, Content-Range")
                .add("Nanopub-Registry-Status", "ready");

        Routes.exposeStatusHeaders(headers);

        assertEquals("Accept-Ranges, Content-Range, Nanopub-Registry-Status", headers.get(EXPOSE));
        assertEquals(1, headers.getAll(EXPOSE).size());
    }

    @Test
    void addsNoListToAnAnswerWithoutStatusHeaders() {
        MultiMap headers = MultiMap.caseInsensitiveMultiMap().add("Content-Type", "text/css");

        Routes.exposeStatusHeaders(headers);

        assertFalse(headers.contains(EXPOSE));
    }

}
