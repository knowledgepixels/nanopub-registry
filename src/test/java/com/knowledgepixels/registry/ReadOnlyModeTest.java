package com.knowledgepixels.registry;

import com.knowledgepixels.registry.utils.FakeEnv;
import com.knowledgepixels.registry.utils.PageMocks;
import com.knowledgepixels.registry.utils.TestUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.verify;

class ReadOnlyModeTest {

    private FakeEnv fakeEnv;

    @BeforeEach
    void setUp() {
        fakeEnv = TestUtils.setupFakeEnv();
    }

    @AfterEach
    void tearDown() {
        fakeEnv.reset();
    }

    @Test
    void disabledWithoutTheVariable() {
        fakeEnv.build();
        assertFalse(ReadOnlyMode.isEnabled());
        assertNull(ReadOnlyMode.sparqlUrl());
    }

    @Test
    void blankDoesNotEnable() {
        fakeEnv.addVariable(ReadOnlyMode.ENV, "  ").build();
        assertFalse(ReadOnlyMode.isEnabled());
    }

    @Test
    void enabledWithAnEndpoint() {
        fakeEnv.addVariable(ReadOnlyMode.ENV, "http://rete:7878/sparql").build();
        assertTrue(ReadOnlyMode.isEnabled());
        assertEquals("http://rete:7878/sparql", ReadOnlyMode.sparqlUrl());
    }

    /**
     * With several stores given by name, the registry is a directory of them, which is a
     * read-only registry too.
     */
    @Test
    void aDirectoryWithItsStores() {
        fakeEnv.addVariable(ReadOnlyMode.STORES_ENV, " a=http://rete-a:7878/sparql   b-2=http://rete-b:7878/sparql?x=y ").build();
        assertTrue(ReadOnlyMode.isDirectory());
        assertTrue(ReadOnlyMode.isEnabled());
        assertEquals(java.util.List.of("a", "b-2"), java.util.List.copyOf(ReadOnlyMode.storeUrls().keySet()), "in the order given");
        assertEquals("http://rete-b:7878/sparql?x=y", ReadOnlyMode.storeUrls().get("b-2"));
    }

    /**
     * A folder of registry files makes a directory as well, with no store configured by name.
     */
    @Test
    void aDirectoryOfTheFilesInAFolder() {
        fakeEnv.addVariable(StoreFolder.DIR_ENV, "/data/stores").build();
        assertTrue(ReadOnlyMode.isDirectory());
        assertTrue(ReadOnlyMode.isEnabled());
        assertTrue(ReadOnlyMode.storeUrls().isEmpty());
        assertEquals("/data/stores", StoreFolder.configuredDir());
        assertEquals(30_000, StoreFolder.scanIntervalMs());
    }

    @Test
    void notADirectoryWithoutStores() {
        fakeEnv.addVariable(ReadOnlyMode.ENV, "http://rete:7878/sparql").addVariable(ReadOnlyMode.STORES_ENV, " ").build();
        assertFalse(ReadOnlyMode.isDirectory());
        assertTrue(ReadOnlyMode.storeUrls().isEmpty());
    }

    /**
     * The name of a store is part of its URL, and of the path live registries accept from a
     * directory: a setting that names one otherwise, or twice, is refused at startup.
     */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"A=http://x/sparql", "a_b=http://x/sparql", "=http://x/sparql", "a", "a=",
            "a=http://x/sparql a=http://y/sparql", "-a=http://x/sparql"})
    void aStoreSettingThatCannotBeUsedIsRefused(String setting) {
        fakeEnv.addVariable(ReadOnlyMode.STORES_ENV, setting).build();
        assertThrows(IllegalArgumentException.class, ReadOnlyMode::storeUrls);
    }

    @Test
    void postIsAnsweredWith405AndAReason() {
        PageMocks.MockContext ctx = PageMocks.context("/");
        MainVerticle.respondReadOnly(ctx.context);
        verify(ctx.response).setStatusCode(405);
        verify(ctx.response).putHeader("Allow", "GET, HEAD");
        verify(ctx.response).end(org.mockito.ArgumentMatchers.contains("read-only"));
    }

}
