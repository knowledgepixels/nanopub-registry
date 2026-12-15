package com.knowledgepixels.registry;

import com.google.common.base.Charsets;
import com.mongodb.client.ClientSession;
import org.apache.http.Header;
import org.apache.http.HttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.util.EntityUtils;
import org.nanopub.NanopubUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.HashMap;
import java.util.Map;
import java.util.function.LongSupplier;

// This class is used to connect to the 1st-generation publishing services in the form of nanopub-server.
// This code can be removed once the transition to Nanopub Registry is completed.
public class LegacyConnector {

    private LegacyConnector() {
    }  // no instances allowed

    private static final String[] serverUrls = {"https://np.knowledgepixels.com/", "http://server.np.dumontierlab.com/"};

    private static final Logger logger = LoggerFactory.getLogger(LegacyConnector.class);

    // Just to make sure we don't need 1000+ DB requests each time we check for updates:
    private static final Map<String, Boolean> loadedCache = new HashMap<>();

    // The pause before a nanopub that could not be fetched is asked for again. It doubles with
    // every failure, so that one that no server has does not cost requests in every check.
    static final long FIRST_RETRY_PAUSE_MS = 10_000;
    static final long MAX_RETRY_PAUSE_MS = 3_600_000;

    private record Retry(long notBefore, long pauseMs) {
    }

    // The listed nanopubs that could not be fetched so far:
    private static final Map<String, Retry> retries = new HashMap<>();

    static LongSupplier clock = System::currentTimeMillis;

    public static void checkForNewNanopubs(ClientSession mongoSession) {
        String baseUrl = serverUrls[Utils.getRandom().nextInt(serverUrls.length)];
        String prev = checkUrl(mongoSession, baseUrl + "nanopubs");
        if (prev != null) {
            checkUrl(mongoSession, baseUrl + prev);
        }
    }

    private static String checkUrl(ClientSession mongoSession, String url) {
        logger.info("Checking legacy URL for new nanopubs: {}", url);
        HttpGet get = new HttpGet(url);
        get.setHeader("Accept", "text/plain");
        HttpResponse resp = null;
        String prev = null;
        try {
            resp = NanopubUtils.getHttpClient().execute(get);
            for (Header h : resp.getHeaders("Link")) {
                if (h.getValue().endsWith("; rel=\"prev\"")) {
                    prev = h.getValue().replaceFirst("^.*<(.+)>.*$", "$1");
                }
            }
            try (BufferedReader i = new BufferedReader(new InputStreamReader(resp.getEntity().getContent(), Charsets.UTF_8))) {
                String npUri;
                while ((npUri = i.readLine()) != null) {
                    if (loadedCache.containsKey(npUri)) continue;
                    Retry retry = retries.get(npUri);
                    if (retry != null && clock.getAsLong() < retry.notBefore()) continue;
                    // TODO: Here we need to make sure to append to existing lists:
                    if (NanopubLoader.loadFromPeer(mongoSession, npUri)) {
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
            }
        } catch (IOException ex) {
            if (resp != null) EntityUtils.consumeQuietly(resp.getEntity());
            logger.info("Request to {} was not successful: ", url, ex);
        }
        return prev;
    }

    /**
     * Forgets which nanopubs were loaded, and which are to be tried again.
     */
    static void forgetSeen() {
        loadedCache.clear();
        retries.clear();
    }

}
