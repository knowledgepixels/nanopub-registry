package com.knowledgepixels.registry;

import com.knowledgepixels.registry.store.RegistryStores;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.ext.web.RoutingContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Serves the file of a store of a directory as it is, at {@code /r/<name>.rete}, whole or in
 * the part a {@code Range} header asks for.
 *
 * <p>
 * A rete file is laid out to be queried by reading parts of it, so a client that can do that
 * ({@code rete sparql-url}) runs SPARQL over a store with nothing but these requests: no
 * query is evaluated here. Only stores served from a file this registry can read have one,
 * which are the ones from a folder (see {@link StoreFolder}), unless that is switched off
 * there.
 *
 * <p>
 * The answers allow a script of any origin to read them, parts included, so that such a
 * client can run in a browser: the files are public, and served to anybody without
 * credentials.
 */
public final class StoreFilePage {

    private StoreFilePage() {
    }

    private static final Logger logger = LoggerFactory.getLogger(StoreFilePage.class);

    private static final String SUFFIX = ".rete";

    /**
     * The paths this page answers, as a regular expression with the name of the store as the
     * group {@code store}.
     */
    static final String ROUTE = "/r/(?<store>[^/]+)\\.rete";

    private static final Pattern RANGE = Pattern.compile("\\s*bytes\\s*=\\s*(\\d{0,18})\\s*-\\s*(\\d{0,18})\\s*");

    /**
     * The path of the file of a store, relative to the directory, as the listing gives it.
     */
    static String path(String store) {
        return "r/" + store + SUFFIX;
    }

    /**
     * What a {@code Range} header asks for of a file of the given size.
     *
     * @return the first and the last byte to send; an empty array if no part of the file is
     * in the range; null if the header asks for no single range of bytes, and the whole file
     * is to be sent, which is what a server answers to a range it does not serve
     */
    static long[] range(String header, long size) {
        if (header == null) {
            return null;
        }
        Matcher m = RANGE.matcher(header);
        if (!m.matches() || (m.group(1).isEmpty() && m.group(2).isEmpty())) {
            // Not a range of bytes, or several ranges, which are not served in parts.
            return null;
        }
        if (m.group(1).isEmpty()) {
            // The last so many bytes.
            long last = Long.parseLong(m.group(2));
            return last == 0 || size == 0 ? new long[0] : new long[]{Math.max(0, size - last), size - 1};
        }
        long from = Long.parseLong(m.group(1));
        long to = m.group(2).isEmpty() ? size - 1 : Math.min(Long.parseLong(m.group(2)), size - 1);
        if (!m.group(2).isEmpty() && Long.parseLong(m.group(2)) < from) {
            return null;
        }
        return from >= size ? new long[0] : new long[]{from, to};
    }

    /**
     * Lets a script of any origin read the answer, with the headers that tell which part of
     * the file it is.
     */
    private static void allowAnyOrigin(HttpServerResponse response) {
        response.putHeader("Access-Control-Allow-Origin", "*");
        response.putHeader("Access-Control-Expose-Headers", "Accept-Ranges, Content-Length, Content-Range, ETag");
    }

    /**
     * Answers the question a browser asks before it sends a request with a {@code Range}
     * header from a page of another origin.
     */
    public static void preflight(RoutingContext c) {
        allowAnyOrigin(c.response());
        c.response().putHeader("Access-Control-Allow-Methods", "GET, HEAD, OPTIONS");
        c.response().putHeader("Access-Control-Allow-Headers", "Range, If-Range, If-None-Match");
        c.response().putHeader("Access-Control-Max-Age", "86400");
        c.response().setStatusCode(204).end();
    }

    /**
     * Serves the file of the store a request names.
     */
    public static void show(RoutingContext c) {
        allowAnyOrigin(c.response());
        String name = c.pathParam("store");
        RegistryStores.StoreFile file = name == null ? null : RegistryStores.file(name);
        if (file == null) {
            DirectoryPage.notFound(c, name != null && RegistryStores.named().containsKey(name)
                    ? "The store of that name is not served from a file that this directory offers."
                    : "This directory has no store of that name.");
            return;
        }
        long size;
        try {
            size = Files.size(file.path());
        } catch (IOException ex) {
            size = -1;
        }
        if (size != file.size()) {
            // Removed or replaced since the folder was last looked at: no longer the file the
            // path names.
            DirectoryPage.notFound(c, "That file is no longer there.");
            return;
        }

        HttpServerResponse response = c.response();
        // The store is named by the content hash of its file, so that is what tells one
        // version of what is at this path from another.
        String etag = "\"" + name + "\"";
        response.putHeader("ETag", etag);
        response.putHeader("Accept-Ranges", "bytes");
        response.putHeader("Content-Type", "application/octet-stream");
        if (etag.equals(c.request().getHeader("If-None-Match"))) {
            response.setStatusCode(304).end();
            return;
        }
        String ifRange = c.request().getHeader("If-Range");
        long[] range = ifRange != null && !ifRange.equals(etag) ? null : range(c.request().getHeader("Range"), size);
        long from = 0;
        long length = size;
        if (range != null) {
            if (range.length == 0) {
                response.setStatusCode(416).putHeader("Content-Range", "bytes */" + size).end();
                return;
            }
            from = range[0];
            length = range[1] - range[0] + 1;
            response.setStatusCode(206).putHeader("Content-Range", "bytes " + range[0] + "-" + range[1] + "/" + size);
        }
        response.putHeader("Content-Length", Long.toString(length));
        if (c.request().method() == HttpMethod.HEAD || length == 0) {
            response.end();
            return;
        }
        response.sendFile(file.path().toString(), from, length).onFailure(ex -> {
            logger.warn("Sending {} failed: {}", file.path(), ex.getMessage());
            if (!response.headWritten()) {
                response.setStatusCode(500).putHeader("Content-Length", "0").end();
            } else if (!response.closed()) {
                c.request().connection().close();
            }
        });
    }

}
