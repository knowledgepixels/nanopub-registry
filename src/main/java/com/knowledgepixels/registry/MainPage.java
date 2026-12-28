package com.knowledgepixels.registry;

import com.knowledgepixels.registry.store.RegistryReader;
import com.knowledgepixels.registry.store.RegistryStores;
import io.vertx.ext.web.RoutingContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;

public class MainPage extends Page {

    private static final Logger logger = LoggerFactory.getLogger(MainPage.class);

    public static void show(RoutingContext context) {
        MainPage page = null;
        logger.info("Received main request: {}", context.request().path());
        try (RegistryReader r = RegistryStores.forRequest(context).snapshotReader()) {
            page = new MainPage(r, context);
            page.show();
        } catch (IOException ex) {
            logger.warn("Failed to show main page for request {}: {} ({})", context.request().path(), ex.getMessage(), ex.getClass().getSimpleName(), ex);
        } finally {
            logger.debug("Ending response for main request: {}", context.request().path());
            end(page, context);
            // TODO Clean-up here?
        }
    }

    private MainPage(RegistryReader reader, RoutingContext context) {
        super(reader, context);
    }

    /**
     * A link to a setting nanopub; a read-only registry built without one has none.
     */
    private String settingLink(Object settingAc) {
        if (settingAc == null) {
            return "none";
        }
        String s = settingAc.toString();
        return "<a href=\"" + base() + "/np/" + escapeHtml(s) + "\"><code>" + escapeHtml(s.length() > 10 ? s.substring(0, 10) : s) + "</code></a>";
    }

    protected void show() throws IOException {
        RoutingContext c = getContext();
        String format;
        String ext = getExtension();

        logger.debug("Preparing main page response for request: {} (ext={})", getFullRequest(), ext);

        if ("json".equals(ext)) {
            format = "application/json";
        } else if (ext == null || "html".equals(ext)) {
            String suppFormats = "application/json,text/html";
            format = Utils.getMimeType(c, suppFormats);
        } else {
            logger.warn("Invalid main request (unsupported extension) for {}: {}", getFullRequest(), ext);
            c.response().setStatusCode(400).setStatusMessage("Invalid request: " + getFullRequest());
            return;
        }

        setRespContentType(contentTypeFor(format));
        logger.debug("Set response content type: {} (format={}, presentation format={})", contentTypeFor(format), format, getPresentationFormat());

        if ("application/json".equals(format)) {
            logger.info("Serving main registry info as JSON for {}", getFullRequest());
            println(RegistryInfo.getLocal(reader).asJson());
        } else {
            String status = serverInfo.get("status") != null ? serverInfo.get("status").toString() : "launching";
            printHtmlHeader("Nanopub Registry");
            println("<h1>Nanopub Registry</h1>");
            if (serverInfo.get("testInstance") != null && (Boolean) serverInfo.get("testInstance")) {
                println("<p class=\"warning\">This is a test instance.</p>");
            }
            println("<h3>Formats</h3>");
            println("<p>");
            println("<a href=\".json\">.json</a> |");
            println("<a href=\".json.txt\">.json.txt</a>");
            println("</p>");
            println("<h3>Server</h3>");
            println("<ul>");
            println("<li><em>setupId:</em> " + escapeHtml(serverInfo.get("setupId")) + "</li>");
            println("<li><em>coverageTypes:</em> " + escapeHtml(RegistryInfo.coverageTypes(serverInfo)) + "</li>");
            println("<li><em>coverageAgents:</em> " + escapeHtml(RegistryInfo.coverageAgents(serverInfo)) + "</li>");
            // The pubkeys whose quota grants this registry applies, as configured right now.
            // They decide quotas here, and registries that list different ones can differ in
            // their trust state hash, so they are shown for anyone comparing registries.
            StringBuilder quotaAuthorities = new StringBuilder();
            for (String authority : RegistryInfo.quotaAuthorities()) {
                quotaAuthorities.append(" <a href=\"" + base() + "/list/").append(escapeHtml(authority)).append("\"><code>").append(escapeHtml(authority.substring(0, 10))).append("</code></a>");
            }
            println("<li><em>quotaAuthorities:</em>" + (quotaAuthorities.isEmpty() ? " none" : quotaAuthorities) + "</li>");
            println("<li><em>optionalLoadEnabled:</em> " + !"false".equals(Utils.getEnv("REGISTRY_ENABLE_OPTIONAL_LOAD", null)) + "</li>");
            println("<li><em>trustCalculationEnabled:</em> " + !"false".equals(Utils.getEnv("REGISTRY_ENABLE_TRUST_CALCULATION", null)) + "</li>");
            println("<li><em>localInstance:</em> " + Utils.isLocalInstance() + "</li>");
            println("<li><em>readOnly:</em> " + ReadOnlyMode.isEnabled() + "</li>");
            if (reader.storeChecksum() != null) {
                println("<li><em>storeChecksum:</em> <code>" + escapeHtml(reader.storeChecksum()) + "</code></li>");
            }
            println("<li><em>status:</em> " + escapeHtml(status) + "</li>");
            println("<li><em>loadCounter:</em> " + reader.maxCounter() + "</li>");
            println("<li><em>nanopubCount:</em> " + reader.nanopubCount() + "</li>");
            println("<li><em>trustStateCounter:</em> " + escapeHtml(serverInfo.get("trustStateCounter")) + "</li>");
            Object lastTimeUpdate = serverInfo.get("lastTrustStateUpdate");
            if (lastTimeUpdate != null) {
                println("<li><em>lastTrustStateUpdate:</em> " + escapeHtml(lastTimeUpdate.toString().replaceFirst("\\.[^.]*$", "")) + "</li>");
            } else {
                println("<li><em>lastTrustStateUpdate:</em> null</li>");
            }
            Object trustStateHash = serverInfo.get("trustStateHash");
            if (trustStateHash != null) {
                trustStateHash = trustStateHash.toString().substring(0, 10);
            }
            println("<li><em>trustStateHash:</em> " + escapeHtml(trustStateHash) + "</li>");
            // A registry without trust paths has no network hash, and leaves the line out as it
            // leaves out the response header.
            Object trustNetworkHash = serverInfo.get("trustNetworkHash");
            if (trustNetworkHash != null) {
                println("<li><em>trustNetworkHash:</em> " + escapeHtml(trustNetworkHash.toString().substring(0, 10)) + "</li>");
            }
            println("<li><em>originalSetting:</em> " + settingLink(reader.settingValue("original")) + "</li>");
            println("<li><em>currentSetting:</em> " + settingLink(reader.settingValue("current")) + "</li>");
            println("</ul>");

            println("<h3>Pubkeys</h3>");
            if (status.equals("launching") || status.equals("coreLoading")) {
                println("<p><em>(loading...)</em></p>");
            } else {
                println("<p>Count: " + reader.pubkeyNanopubCounts().size() + "</p>");
                println("<p><a href=\"" + base() + "/pubkeys\">&gt; pubkeys</a></p>");
            }

            // a read-only registry computes no trust, so the trust sections do not apply
            if (!ReadOnlyMode.isEnabled()) {
                if (!"false".equals(Utils.getEnv("REGISTRY_ENABLE_TRUST_CALCULATION", null))) {
                    println("<h3>Agents</h3>");
                    if (status.equals("launching") || status.equals("coreLoading")) {
                        println("<p><em>(loading...)</em></p>");
                    } else {
                        println("<p>Count: " + reader.agentCount() + "</p>");
                        println("<p><a href=\"" + base() + "/agents\">&gt; agents</a></pi>");
                    }
                }

                println("<h3>Current Trust State</h3>");
                if (status.equals("launching") || status.equals("coreLoading")) {
                    println("<p><em>(loading...)</em></p>");
                } else {
                    println("<p>Accounts: " + reader.accountCount() + "</p>");
                    println("<p><a href=\"" + base() + "/list\">&gt; current trust state</a></pi>");
                }

                println("<h3>Trust State History</h3>");
                println("<p>Retained snapshots: " + reader.trustStateSnapshotCount() + "</p>");
                println("<p><a href=\"" + base() + "/trust-state\">&gt; trust state history</a></p>");
            }

            println("<h3>Nanopubs</h3>");
            println("<p>Count: " + reader.nanopubCount() + "</p>");
            println("<p><a href=\"" + base() + "/nanopubs\">&gt; nanopubs</a></pi>");
            printHtmlFooter();
        }
    }

}
