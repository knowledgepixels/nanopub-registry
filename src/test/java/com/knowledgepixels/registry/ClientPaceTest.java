package com.knowledgepixels.registry;

import com.knowledgepixels.registry.utils.TestUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * How slowly a client may read a response before it is given up.
 */
class ClientPaceTest {

    private static final long SECOND = 1_000_000_000L;

    @AfterEach
    void resetEnv() {
        TestUtils.setupFakeEnv().reset();
    }

    /**
     * Has the writing wait for the client all of the time, a second at a time, while the
     * client reads so many bytes a second.
     *
     * @return the second in which the client was given up, or -1 if it was not
     */
    private static long waitAllTheTime(ClientPace pace, long fromMs, int seconds, long bytesPerSecond) {
        for (int i = 1; i <= seconds; i++) {
            pace.wrote(bytesPerSecond);
            if (pace.waited(fromMs + i * 1000L, SECOND)) {
                return i;
            }
        }
        return -1;
    }

    @Test
    void aClientThatReadsTooLittleIsGivenUpAfterAStretch() {
        ClientPace pace = new ClientPace(8192, 60_000);
        assertEquals(60, waitAllTheTime(pace, 0, 600, 500), "500 bytes a second, where 8192 are asked for");
    }

    @Test
    void aClientThatReadsEnoughIsNotGivenUpHoweverLongItTakes() {
        ClientPace pace = new ClientPace(8192, 60_000);
        assertEquals(-1, waitAllTheTime(pace, 0, 3600, 8192), "just fast enough, for an hour");
    }

    /**
     * What is asked for is a speed over a stretch, not at every moment: a client that pauses
     * and catches up is as fast as one that reads evenly.
     */
    @Test
    void aClientMayPauseWithinAStretch() {
        ClientPace pace = new ClientPace(8192, 60_000);
        assertEquals(-1, waitAllTheTime(pace, 0, 40, 0), "nothing for 40 seconds");
        pace.wrote(60 * 8192);
        assertEquals(-1, waitAllTheTime(pace, 40_000, 20, 0), "but a minute's worth within the minute");
    }

    /**
     * A response that comes slowly because its store delivers slowly is not the client's
     * doing: only the time the writing waits for the client counts against it.
     */
    @Test
    void aSlowStoreIsNotHeldAgainstTheClient() {
        ClientPace pace = new ClientPace(8192, 60_000);
        for (int i = 1; i <= 600; i++) {
            pace.wrote(100);
            // Of every second, the writing waits a tenth for the client.
            assertFalse(pace.waited(i * 1000L, SECOND / 10), "second " + i);
        }
    }

    /**
     * A client that kept up for long and then slows down is given up one stretch after it
     * did, and has no credit from what it read before.
     */
    @Test
    void whatWasReadBeforeGivesNoCredit() {
        ClientPace pace = new ClientPace(8192, 60_000);
        // Ten minutes at 50 MB a second, hardly ever waited for.
        for (int i = 1; i <= 600; i++) {
            pace.wrote(50_000_000);
            assertFalse(pace.waited(i * 1000L, 1_000_000));
        }
        long givenUp = waitAllTheTime(pace, 600_000, 600, 500);
        assertTrue(givenUp > 0 && givenUp <= 120, "given up after " + givenUp + " s of reading too little");
    }

    /**
     * The stretch starts with the first wait: what was written before the client fell behind
     * is not counted as read during it.
     */
    @Test
    void theStretchStartsWhenTheClientFallsBehind() {
        ClientPace pace = new ClientPace(8192, 60_000);
        pace.wrote(1_000_000_000);
        assertEquals(60, waitAllTheTime(pace, 5_000_000, 600, 0));
    }

    @Test
    void zeroIsNoLimit() {
        ClientPace pace = new ClientPace(0, 60_000);
        assertEquals(-1, waitAllTheTime(pace, 0, 3600, 0));
    }

    @Test
    void theSpeedIsSetByTheEnvironment() {
        TestUtils.setupFakeEnv().build();
        assertEquals(ClientPace.DEFAULT_MIN_BYTES_PER_SECOND, ClientPace.fromEnvironment().minBytesPerSecond());
        assertEquals(ClientPace.WINDOW_MS, ClientPace.fromEnvironment().windowMs());

        TestUtils.setupFakeEnv().addVariable(ClientPace.MIN_RATE_ENV, " 100000 ").build();
        assertEquals(100_000, ClientPace.fromEnvironment().minBytesPerSecond());

        TestUtils.setupFakeEnv().addVariable(ClientPace.MIN_RATE_ENV, "0").build();
        assertEquals(0, ClientPace.fromEnvironment().minBytesPerSecond());

        TestUtils.setupFakeEnv().addVariable(ClientPace.MIN_RATE_ENV, "fast").build();
        assertEquals(ClientPace.DEFAULT_MIN_BYTES_PER_SECOND, ClientPace.fromEnvironment().minBytesPerSecond(), "no number: the default");

        TestUtils.setupFakeEnv().addVariable(ClientPace.MIN_RATE_ENV, "-5").build();
        assertEquals(0, ClientPace.fromEnvironment().minBytesPerSecond());
    }

}
