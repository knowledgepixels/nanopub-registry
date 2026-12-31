package com.knowledgepixels.registry;

/**
 * Whether the client of a response reads it fast enough for the response to be written on.
 * <p>
 * A response that is being written holds one of the threads that serve read requests
 * ({@link ReadLoad}) for as long as its client takes to read it. A client is given up when it
 * reads nothing for {@link Page#CLIENT_STALLED_MS}, but that alone lets a client hold a thread
 * for days by taking a few bytes every now and then. So a client is also given up when it
 * has read less than so many bytes a second ({@link #MIN_RATE_ENV}) over a stretch of time
 * ({@link #WINDOW_MS}) of which the writing waited for it for more than half.
 * <p>
 * Only the time the writing waits for the client counts against it. A response that comes
 * slowly because its store delivers slowly is not given up, whatever its speed.
 * <p>
 * What is counted as read is what was written. The few megabytes on the way to a client that
 * it has not taken yet are counted as read too early, so a client that stops reading may be
 * found out one stretch later than it stopped.
 */
final class ClientPace {

    /**
     * The bytes a second a client has to read at least; 0 for no such limit.
     */
    static final String MIN_RATE_ENV = "REGISTRY_READ_MIN_BYTES_PER_SECOND";

    static final long DEFAULT_MIN_BYTES_PER_SECOND = 8 * 1024;

    /**
     * The stretch of time a client's speed is taken over.
     */
    static final long WINDOW_MS = 60_000;

    private final long minBytesPerSecond;
    private final long windowMs;

    private long windowStartMs = -1;
    private long windowBytes;
    private long windowWaitedNanos;
    private long lastWritten;

    /**
     * @param minBytesPerSecond the bytes a second a client has to read at least; 0 for no limit
     * @param windowMs          the stretch of time its speed is taken over, in milliseconds
     */
    ClientPace(long minBytesPerSecond, long windowMs) {
        this.minBytesPerSecond = Math.max(0, minBytesPerSecond);
        this.windowMs = Math.max(1, windowMs);
    }

    /**
     * The pace as the environment sets it.
     */
    static ClientPace fromEnvironment() {
        return new ClientPace(configuredMinBytesPerSecond(), WINDOW_MS);
    }

    /**
     * The bytes a second a client has to read at least, as the environment sets it.
     */
    static long configuredMinBytesPerSecond() {
        String value = Utils.getEnv(MIN_RATE_ENV, "");
        if (value.isBlank()) {
            return DEFAULT_MIN_BYTES_PER_SECOND;
        }
        try {
            return Math.max(0, Long.parseLong(value.trim()));
        } catch (NumberFormatException ex) {
            return DEFAULT_MIN_BYTES_PER_SECOND;
        }
    }

    long minBytesPerSecond() {
        return minBytesPerSecond;
    }

    long windowMs() {
        return windowMs;
    }

    /**
     * Notes that so many bytes were written to the response.
     */
    void wrote(long bytes) {
        windowBytes += bytes;
        lastWritten = bytes;
    }

    /**
     * Notes that the writing has waited for the client, and tells whether the client is too
     * slow for the response to be written on.
     *
     * @param nowMs       the time now, in milliseconds
     * @param waitedNanos the time waited since this was last noted
     * @return whether the client has read too little over the stretch of time that just ended
     */
    boolean waited(long nowMs, long waitedNanos) {
        if (minBytesPerSecond == 0) {
            return false;
        }
        if (windowStartMs < 0) {
            // With the first wait, as before it the client was not behind: of what was
            // written until then, only the piece it is waited for now is counted.
            windowStartMs = nowMs - waitedNanos / 1_000_000;
            windowBytes = lastWritten;
        }
        windowWaitedNanos += waitedNanos;
        long elapsedMs = nowMs - windowStartMs;
        if (elapsedMs < windowMs) {
            return false;
        }
        boolean waitedMostly = 2 * (windowWaitedNanos / 1_000_000) > elapsedMs;
        boolean readLittle = windowBytes * 1000 < minBytesPerSecond * elapsedMs;
        windowStartMs = nowMs;
        windowBytes = 0;
        windowWaitedNanos = 0;
        return waitedMostly && readLittle;
    }

}
