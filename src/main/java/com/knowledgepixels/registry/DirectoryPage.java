package com.knowledgepixels.registry;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.knowledgepixels.registry.store.RegistryReader;
import com.knowledgepixels.registry.store.RegistryStore;
import com.knowledgepixels.registry.store.RegistryStores;
import io.vertx.core.http.HttpMethod;
import io.vertx.ext.web.RoutingContext;
import org.apache.commons.io.IOUtils;
import org.apache.commons.lang.StringEscapeUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a directory of stores serves at its root (see {@link ReadOnlyMode}).
 *
 * <p>
 * A directory is listed as a registry, and answers as a read-only one that serves its info
 * and single nanopubs, and nothing else: no lists and no stream, which only make sense for
 * one store. Its info lists the stores, each with the path it is served under and the
 * checksum it announces, so that whoever follows the stores learns of all of them, and of
 * whether any of them changed, in one request.
 */
public final class DirectoryPage {

    private DirectoryPage() {
    }

    private static final Logger logger = LoggerFactory.getLogger(DirectoryPage.class);

    private static final Gson gson = new GsonBuilder().disableHtmlEscaping().create();

    private static final Pattern ARTIFACT_CODE = Pattern.compile("RA[A-Za-z0-9_\\-]{43}");

    /**
     * The headers every answer of the directory itself carries.
     */
    private static void putHeaders(RoutingContext c) {
        c.response().putHeader("Nanopub-Registry-Version", Utils.getVersion());
        c.response().putHeader("Nanopub-Registry-Status", "ready");
        c.response().putHeader("Nanopub-Registry-Read-Only", "true");
        c.response().putHeader("Nanopub-Registry-Directory", "true");
    }

    /**
     * The stores, as the info lists them. A store whose endpoint does not answer is listed as
     * unavailable, without a checksum.
     */
    static List<Map<String, Object>> listing() {
        List<Map<String, Object>> stores = new ArrayList<>();
        for (Map.Entry<String, RegistryStore> store : RegistryStores.named().entrySet()) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("name", store.getKey());
            entry.put("path", "r/" + store.getKey() + "/");
            String label = RegistryStores.label(store.getKey());
            if (label != null) {
                // Served from a file in a folder: named by the content hash of the file, so
                // that the same file has the same path on every directory that serves it.
                entry.put("label", label);
                entry.put("contentHash", store.getKey());
            }
            RegistryStores.StoreFile file = RegistryStores.file(store.getKey());
            if (file != null) {
                // The file itself, which a client can query by reading ranges of it.
                entry.put("file", StoreFilePage.path(store.getKey()));
                entry.put("fileSize", file.size());
            }
            try (RegistryReader reader = store.getValue().reader()) {
                Map<String, Object> serverInfo = reader.serverInfo();
                entry.put("status", serverInfo.get("status"));
                entry.put("storeChecksum", reader.storeChecksum());
                entry.put("setupId", serverInfo.get("setupId"));
                entry.put("nanopubCount", reader.nanopubCount());
                entry.put("pubkeyCount", reader.pubkeyCount());
                entry.put("coverageTypes", RegistryInfo.coverageTypes(serverInfo));
                entry.put("coverageAgents", RegistryInfo.coverageAgents(serverInfo));
            } catch (RuntimeException ex) {
                logger.warn("Store {} does not answer: {}", store.getKey(), ex.getMessage());
                entry.keySet().retainAll(List.of("name", "path", "label", "contentHash", "file", "fileSize"));
                entry.put("status", "unavailable");
            }
            stores.add(entry);
        }
        return stores;
    }

    /**
     * Serves the info of the directory: {@code /} and {@code /.json}.
     */
    public static void show(RoutingContext c) {
        String path = c.request().path();
        if (!path.equals("/") && !path.equals("/.json")) {
            notFound(c, "A directory of stores serves its info at / and single nanopubs at /np/; everything else is served by its stores, under r/<name>/.");
            return;
        }
        putHeaders(c);
        List<Map<String, Object>> stores = listing();
        // Over the stores alone: the list is what a follower needs to know has not changed.
        String etag = "\"" + Utils.getHash(gson.toJson(stores)) + "\"";
        c.response().putHeader("ETag", etag);
        if (etag.equals(c.request().getHeader("If-None-Match"))) {
            c.response().setStatusCode(304).end();
            return;
        }
        boolean json = path.equals("/.json") || Utils.TYPE_JSON.equals(Utils.getMimeType(c, Utils.TYPE_JSON + "," + Utils.TYPE_HTML));
        String body;
        if (json) {
            Map<String, Object> info = new LinkedHashMap<>();
            info.put("registryVersion", Utils.getVersion());
            info.put("status", "ready");
            info.put("isReadOnly", true);
            info.put("isDirectory", true);
            info.put("stores", stores);
            body = gson.toJson(info);
            c.response().putHeader("Content-Type", Utils.TYPE_JSON);
        } else {
            body = html(stores);
            c.response().putHeader("Content-Type", Utils.TYPE_HTML + "; charset=utf-8");
        }
        if (c.request().method() == HttpMethod.HEAD) {
            c.response().end();
        } else {
            c.response().end(body);
        }
    }

    private static String html(List<Map<String, Object>> stores) {
        StringBuilder s = new StringBuilder();
        s.append("<!DOCTYPE HTML>\n<html><head>\n<title>Nanopub Registry: directory of stores</title>\n<meta charset=\"utf-8\"/>\n");
        s.append("<link rel=\"stylesheet\" href=\"/style.css\" type=\"text/css\" media=\"screen\" title=\"Stylesheet\" />\n</head><body>\n");
        s.append("<h1>Nanopub Registry: directory of stores</h1>\n");
        s.append("<p>This is a read-only registry that hosts several fixed sets of nanopublications, each a registry of its own. ");
        s.append("It serves single nanopublications at <code>/np/&lt;artifact code&gt;</code> from whichever store holds them.</p>\n");
        s.append("<h3>Formats</h3>\n<p><a href=\"/.json\">.json</a></p>\n");
        s.append("<h3>Stores</h3>\n<ul>\n");
        for (Map<String, Object> store : stores) {
            String name = StringEscapeUtils.escapeHtml(String.valueOf(store.get("label") == null ? store.get("name") : store.get("label")));
            s.append("<li><a href=\"/").append(store.get("path")).append("\">").append(name).append("</a>");
            if (store.get("label") != null) {
                s.append(" (<code>").append(StringEscapeUtils.escapeHtml(String.valueOf(store.get("name")))).append("</code>)");
            }
            if (store.get("storeChecksum") == null) {
                s.append(" (").append(StringEscapeUtils.escapeHtml(String.valueOf(store.get("status")))).append(")");
            } else {
                s.append(": ").append(store.get("nanopubCount")).append(" nanopublications, checksum <code>")
                        .append(StringEscapeUtils.escapeHtml(String.valueOf(store.get("storeChecksum")))).append("</code>");
            }
            if (store.get("file") != null) {
                s.append(", <a href=\"/").append(store.get("file")).append("\">file</a> (").append(store.get("fileSize")).append(" bytes)");
            }
            s.append("</li>\n");
        }
        if (stores.isEmpty()) {
            s.append("<li><em>none</em></li>\n");
        }
        s.append("</ul>\n</body></html>\n");
        return s.toString();
    }

    /**
     * Serves a single nanopub from whichever store holds it: {@code /np/<artifact code>} with
     * the extensions a registry serves. The directory answers itself and does not redirect,
     * so that a client need not be sent on, and one that is wary of redirects need not follow
     * any.
     */
    public static void lookup(RoutingContext c) {
        Matcher m = ARTIFACT_CODE.matcher(c.request().path());
        String store = m.find() ? StoreIndex.find(m.group()) : null;
        if (store == null) {
            putHeaders(c);
            notFound(c, "None of the stores of this directory holds that nanopublication.");
            return;
        }
        c.put(RegistryStores.CONTEXT_STORE, store);
        c.response().putHeader("Nanopub-Registry-Directory", "true");
        c.response().putHeader("Nanopub-Registry-Store", store);
        NanopubPage.show(c);
    }

    /**
     * Serves the stylesheet of the pages.
     */
    public static void style(RoutingContext c) {
        try (InputStream in = MainVerticle.class.getResourceAsStream("style.css")) {
            c.response().putHeader("Content-Type", "text/css").end(new String(IOUtils.toByteArray(in), StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException ex) {
            c.response().setStatusCode(500).end();
        }
    }

    static void notFound(RoutingContext c, String message) {
        c.response().setStatusCode(404).putHeader("Content-Type", "text/plain; charset=utf-8").end(message + "\n");
    }

}
