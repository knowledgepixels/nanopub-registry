package com.knowledgepixels.registry;

import com.google.common.base.Charsets;
import com.mongodb.client.ClientSession;
import net.trustyuri.TrustyUriUtils;
import net.trustyuri.rdf.RdfModule;
import org.apache.http.Header;
import org.apache.http.HttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.nanopub.NanopubUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;

// This class is used to connect to the 1st-generation publishing services in the form of nanopub-server.
// This code can be removed once the transition to Nanopub Registry is completed.
public class LegacyConnector {

    private LegacyConnector() {
    }  // no instances allowed

    private static final String[] serverUrls = {"https://np.knowledgepixels.com/", "https://server.np.dumontierlab.com/"};

    private static final Logger logger = LoggerFactory.getLogger(LegacyConnector.class);

    // What a legacy server answers is not trusted to be what it should be: no more than this is
    // read of one answer, and remembered of all of them. A page of a legacy server lists 1000
    // nanopubs, each with its URI of some 100 characters on a line.
    static final int MAX_LINES_PER_FETCH = 10_000;
    static final int MAX_LINE_LENGTH = 1000;
    static final int MAX_REMEMBERED = 20_000;

    /**
     * A map that forgets its oldest entry when it holds more than {@link #MAX_REMEMBERED}.
     */
    private static <V> Map<String, V> boundedMap() {
        return new LinkedHashMap<>() {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, V> eldest) {
                return size() > MAX_REMEMBERED;
            }
        };
    }

    // Just to make sure we don't need 1000+ DB requests each time we check for updates. One
    // that is forgotten is looked up in the DB again.
    private static final Map<String, Boolean> loadedCache = boundedMap();

    // The pause before a nanopub that could not be fetched is asked for again. It doubles with
    // every failure, so that one that no server has does not cost requests in every check.
    static final long FIRST_RETRY_PAUSE_MS = 10_000;
    static final long MAX_RETRY_PAUSE_MS = 3_600_000;

    private record Retry(long notBefore, long pauseMs) {
    }

    // The listed nanopubs that could not be fetched so far. One that is forgotten is asked
    // for again at the next check.
    private static final Map<String, Retry> retries = boundedMap();

    static LongSupplier clock = System::currentTimeMillis;

    public static void checkForNewNanopubs(ClientSession mongoSession) {
        String baseUrl = serverUrls[Utils.getRandom().nextInt(serverUrls.length)];
        String prev = checkUrl(mongoSession, baseUrl + "nanopubs");
        if (prev != null) {
            checkUrl(mongoSession, baseUrl + prev);
        }
    }

    static String checkUrl(ClientSession mongoSession, String url) {
        logger.info("Checking legacy URL for new nanopubs: {}", url);
        HttpGet get = null;
        String prev = null;
        try {
            get = new HttpGet(url);
            get.setHeader("Accept", "text/plain");
            HttpResponse resp = NanopubUtils.getHttpClient().execute(get);
            int httpStatus = resp.getStatusLine().getStatusCode();
            if (httpStatus < 200 || httpStatus >= 300) {
                // Not a list of nanopubs, whatever its body is: an error page was read as one.
                logger.info("Request to {} was not successful: HTTP {}", url, httpStatus);
                get.abort();
                return null;
            }
            for (Header h : resp.getHeaders("Link")) {
                if (h.getValue().endsWith("; rel=\"prev\"")) {
                    prev = h.getValue().replaceFirst("^.*<(.+)>.*$", "$1");
                }
            }
            try (BufferedReader i = new BufferedReader(new InputStreamReader(resp.getEntity().getContent(), Charsets.UTF_8))) {
                boolean readToTheEnd = false;
                try {
                    int lines = 0;
                    String npUri;
                    while ((npUri = readLine(i)) != null) {
                        if (++lines > MAX_LINES_PER_FETCH) {
                            throw new IOException("more than " + MAX_LINES_PER_FETCH + " lines; not reading on");
                        }
                        if (!isNanopubUri(npUri)) {
                            logger.debug("{} lists '{}', which is not the URI of a nanopub; skipping it", url, npUri);
                            continue;
                        }
                        if (loadedCache.containsKey(npUri)) continue;
                        Retry retry = retries.get(npUri);
                        if (retry != null && clock.getAsLong() < retry.notBefore()) continue;
                        boolean fetched;
                        try {
                            // TODO: Here we need to make sure to append to existing lists:
                            fetched = NanopubLoader.loadFromPeer(mongoSession, npUri);
                        } catch (RuntimeException ex) {
                            // One line that cannot be dealt with does not keep the others from
                            // being loaded, nor the task from finishing. Tried again like one
                            // that could not be fetched.
                            logger.warn("Loading nanopub {} listed by {} failed: {}", npUri, url, ex.toString());
                            fetched = false;
                        }
                        if (fetched) {
                            loadedCache.put(npUri, true);
                            retries.remove(npUri);
                        } else {
                            // Not done with it: nothing else brings a nanopub that only the legacy
                            // servers have.
                            long pauseMs = retry == null ? FIRST_RETRY_PAUSE_MS : Math.min(2 * retry.pauseMs(), MAX_RETRY_PAUSE_MS);
                            retries.put(npUri, new Retry(clock.getAsLong() + pauseMs, pauseMs));
                            logger.info("Nanopub {} could not be fetched; trying again in {}s", npUri, pauseMs / 1000);
                        }
                    }
                    readToTheEnd = true;
                } finally {
                    if (!readToTheEnd) {
                        // Before the reader is closed: closing reads the answer to its end,
                        // however long it is.
                        get.abort();
                    }
                }
            }
        } catch (IOException | IllegalArgumentException ex) {
            // IllegalArgumentException: a URL that is none, which the link to the previous
            // page can make it.
            if (get != null) get.abort();
            logger.info("Request to {} was not successful: ", url, ex);
        }
        return prev;
    }

    /**
     * Reads a line, without reading more than {@link #MAX_LINE_LENGTH} characters into one.
     *
     * @return the line without its end, or null at the end of the stream
     * @throws IOException if the line is longer; the rest of it is left unread
     */
    static String readLine(Reader in) throws IOException {
        StringBuilder line = new StringBuilder();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') {
                if (!line.isEmpty() && line.charAt(line.length() - 1) == '\r') {
                    line.setLength(line.length() - 1);
                }
                return line.toString();
            }
            if (line.length() >= MAX_LINE_LENGTH) {
                throw new IOException("a line longer than " + MAX_LINE_LENGTH + " characters; not reading on");
            }
            line.append((char) c);
        }
        return line.isEmpty() ? null : line.toString();
    }

    /**
     * Whether a line is what a legacy server lists: the trusty URI of a nanopub. Anything
     * else is no nanopub to ask the peers for.
     */
    static boolean isNanopubUri(String line) {
        String artifactCode = TrustyUriUtils.getArtifactCode(line);
        return artifactCode != null && artifactCode.startsWith(RdfModule.MODULE_ID);
    }

    /**
     * How many nanopubs are remembered as loaded.
     */
    static int remembered() {
        return loadedCache.size();
    }

    /**
     * Forgets which nanopubs were loaded, and which are to be tried again.
     */
    static void forgetSeen() {
        loadedCache.clear();
        retries.clear();
    }

}
