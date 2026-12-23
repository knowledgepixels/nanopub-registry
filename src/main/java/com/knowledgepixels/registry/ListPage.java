package com.knowledgepixels.registry;

import com.google.gson.Gson;
import com.knowledgepixels.registry.store.CloseableIterator;
import com.knowledgepixels.registry.store.JellyStream;
import com.knowledgepixels.registry.store.RegistryReader;
import com.knowledgepixels.registry.store.RegistryStores;
import io.vertx.ext.web.RoutingContext;
import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URLEncoder;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import static com.knowledgepixels.registry.Utils.*;

public class ListPage extends Page {

    private static final Gson gson = new Gson();
    private static final Logger logger = LoggerFactory.getLogger(ListPage.class);

    public static void show(RoutingContext context) {
        ListPage page = null;
        logger.info("Received list request: {}", context.request().path());
        try (RegistryReader r = RegistryStores.forRequest(context).reader()) {
            // No transaction here: the nanopubs.jelly endpoint streams large result sets
            // that would exceed MongoDB's transaction timeout.
            page = new ListPage(r, context);
            page.show();
        } catch (IOException ex) {
            logger.warn("Failed to show list for request {}: {} ({})", context.request().path(), ex.getMessage(), ex.getClass().getSimpleName(), ex);
        } finally {
            logger.debug("Ending response for list request: {}", context.request().path());
            end(page, context);
        }
    }

    private ListPage(RegistryReader reader, RoutingContext context) {
        super(reader, context);
    }

    protected void show() throws IOException {
        RoutingContext context = getContext();
        String format;
        String ext = getExtension();
        final String req = getRequestString();

        logger.debug("Preparing list response for request: {} (ext={})", getFullRequest(), ext);

        if ("json".equals(ext)) {
            format = TYPE_JSON;
        } else if ("jelly".equals(ext)) {
            format = TYPE_JELLY;
        } else if (ext == null || "html".equals(ext)) {
            format = Utils.getMimeType(context, SUPPORTED_TYPES_LIST);
        } else {
            logger.warn("Invalid list request (unsupported extension) for {}: {}", getFullRequest(), ext);
            context.response().setStatusCode(400).setStatusMessage("Invalid request: " + getFullRequest());
            return;
        }

        if (getPresentationFormat() != null) {
            setRespContentType(getPresentationFormat());
            logger.debug("Overriding response content type with presentation format: {}", getPresentationFormat());
        } else {
            setRespContentType(format);
            logger.debug("Set response content type: {}", format);
        }

        if (req.matches("/list/[0-9a-f]{64}/([0-9a-f]{64}|\\$)")) {
            String pubkey = req.replaceFirst("/list/([0-9a-f]{64})/([0-9a-f]{64}|\\$)", "$1");
            String type = req.replaceFirst("/list/([0-9a-f]{64})/([0-9a-f]{64}|\\$)", "$2");

            logger.info("Serving list for pubkey={} type={} format={}", getLabel(pubkey), getLabel(type), format);

            if (TYPE_JELLY.equals(format)) {
                // Determine start position from afterChecksums parameter (comma-separated, geometric fallback)
                long afterPosition = -1;
                String afterChecksums = getParam("afterChecksums", null);
                if (afterChecksums != null) {
                    for (String checksum : afterChecksums.split(",")) {
                        checksum = checksum.trim();
                        if (checksum.isEmpty()) {
                            continue;
                        }
                        Long matchPos = reader.listEntryPosition(pubkey, type, checksum);
                        if (matchPos != null && matchPos > afterPosition) {
                            afterPosition = matchPos;
                        }
                    }
                }

                try (JellyStream result = reader.listEntriesAfterPosition(pubkey, type, afterPosition)) {
                    logger.info("Streaming Jelly nanopubs for pubkey={} type={} afterPosition={}", getLabel(pubkey), getLabel(type), afterPosition);
                    BufferOutputStream outputStream = new BufferOutputStream();
                    result.stream().writeToByteStream(outputStream);
                    flush();
                    context.response().write(outputStream.getBuffer());
                    logger.info("Finished streaming Jelly nanopubs for pubkey={} type={}", getLabel(pubkey), getLabel(type));
                }
            } else {
                try (CloseableIterator<Document> c = reader.listEntries(pubkey, type)) {

                    if (TYPE_JSON.equals(format)) {
                        int count = 0;
                        println("[");
                        while (c.hasNext()) {
                            Document d = c.next();
                            // Transforming long to int, so the JSON output looks nice:
                            // TODO Make this scale beyond the int range
                            d.replace("position", d.getLong("position").intValue());
                            print(d.toJson());
                            println(c.hasNext() ? "," : "");
                            count++;
                        }
                        println("]");
                        logger.info("Served {} list entries for pubkey={} type={} (format=json)", count, getLabel(pubkey), getLabel(type));
                    } else {
                        int listed = 0;
                        printHtmlHeader("List for pubkey " + getLabel(pubkey) + " / type " + getLabel(type) + " - Nanopub Registry");
                        println("<h1>List</h1>");
                        println("<p><a href=\"" + base() + "/list/" + pubkey + "\">&lt; Pubkey</a></p>");
                        println("<h3>Formats</h3>");
                        println("<p>");
                        println("<a href=\"" + base() + "/list/" + pubkey + "/" + type + ".json\">.json</a> |");
                        println("<a href=\"" + base() + "/list/" + pubkey + "/" + type + ".json.txt\">.json.txt</a>");
                        println("</p>");
                        println("<h3>Pubkey Hash</h3>");
                        println("<p><code>" + pubkey + "</code></p>");
                        println("<h3>Type Hash</h3>");
                        println("<p><code>" + type + "</code></p>");
                        println("<h3>Entries</h3>");
                        println("<ol>");
                        while (c.hasNext()) {
                            Document d = c.next();
                            println("<li><a href=\"" + base() + "/np/" + d.getString("np") + "\"><code>" + getLabel(d.getString("np")) + "</code></a></li>");
                            listed++;
                        }
                        println("</ol>");
                        printHtmlFooter();
                        logger.info("Listed {} entries for pubkey={} type={} (format=html)", listed, getLabel(pubkey), getLabel(type));
                    }
                }
            }
        } else if (req.matches("/list/[0-9a-f]{64}")) {
            String pubkey = req.replaceFirst("/list/([0-9a-f]{64})", "$1");
            List<Document> lists = reader.listsForPubkey(pubkey);
            Iterator<Document> c = lists.iterator();
            if (TYPE_JSON.equals(format)) {
                // For peers to tell whether their list holds the same nanopubs (issue #266).
                Map<String, String> checksums = reader.listChecksums(pubkey, lists.stream().map(l -> l.getString("type")).toList());
                int count = 0;
                println("[");
                while (c.hasNext()) {
                    Document list = c.next();
                    String checksum = checksums.get(list.getString("type"));
                    if (checksum != null) {
                        list.append("checksum", checksum);
                    }
                    print(list.toJson());
                    println(c.hasNext() ? "," : "");
                    count++;
                }
                println("]");
                logger.info("Served {} account documents for pubkey={} (format=json)", count, getLabel(pubkey));
            } else {
                int listed = 0;
                printHtmlHeader("Accounts for Pubkey " + getLabel(pubkey) + " - Nanopub Registry");
                println("<h1>Accounts for Pubkey " + getLabel(pubkey) + "</h1>");
                if (ReadOnlyMode.isEnabled()) {
                    println("<p><a href=\"" + base() + "/pubkeys\">&lt; Pubkeys</a></p>");
                } else {
                    println("<p><a href=\"" + base() + "/pubkeys\">&lt; Pubkeys</a> | <a href=\"" + base() + "/list\">&lt; Current Trust State</a></p>");
                }
                println("<h3>Formats</h3>");
                println("<p>");
                println("<a href=\"" + base() + "/list/" + pubkey + ".json\">.json</a> |");
                println("<a href=\"" + base() + "/list/" + pubkey + ".json.txt\">.json.txt</a>");
                println("</p>");
                println("<h3>Pubkey Hash</h3>");
                println("<p><code>" + pubkey + "</code></p>");
                println("<h3>Entry Lists</h3>");
                println("<ol>");
                while (c.hasNext()) {
                    Document d = c.next();
                    String type = d.getString("type");
                    println("<li>");
                    println("<a href=\"" + base() + "/list/" + pubkey + "/" + type + "\"><code>" + getLabel(type) + "</code></a> ");
                    if (type.equals("$")) {
                        println("(all types)");
                    } else {
                        String typeUri = reader.unhash(type);
                        println("(type " + (typeUri != null ? typeUri : type) + ")");
                    }
                    println("</li>");
                    listed++;
                }
                println("</ol>");
                printHtmlFooter();
                logger.info("Listed {} entry lists for pubkey={} (format=html)", listed, getLabel(pubkey));
            }
        } else if (req.equals("/list")) {
            Iterator<Document> c = reader.accounts().iterator();
            if (TYPE_JSON.equals(format)) {
                int count = 0;
                println("[");
                while (c.hasNext()) {
                    print(c.next().toJson());
                    println(c.hasNext() ? "," : "");
                    count++;
                }
                println("]");
                logger.info("Served {} accounts (format=json) for {}", count, getFullRequest());
            } else {
                int listed = 0;
                printHtmlHeader("Current Trust State - Nanopub Registry");
                println("<h1>Current Trust State</h1>");
                println("<p><a href=\"" + base() + "/\">&lt; Home</a></p>");
                println("<h3>Formats</h3>");
                println("<p>");
                println("<a href=\"list.json\">.json</a> |");
                println("<a href=\"list.json.txt\">.json.txt</a>");
                println("</p>");
                println("<h3>Accounts</h3>");
                println("<ol>");
                while (c.hasNext()) {
                    Document d = c.next();
                    String pubkey = d.getString("pubkey");
                    if (!pubkey.equals("$")) {
                        println("<li>");
                        println("<a href=\"" + base() + "/list/" + pubkey + "\"><code>" + getLabel(pubkey) + "</code></a>");
                        String a = d.getString("agent");
                        if (a != null && !a.isBlank()) {
                            print(" by <a href=\"" + base() + "/agent?id=" + URLEncoder.encode(a, "UTF-8") + "\">" + Utils.getAgentLabel(a) + "</a>");
                            String name = d.getString("name");
                            if (name != null && !name.isBlank()) {
                                print(" (" + name + ")");
                            }
                        }
                        print(", status: " + d.get("status"));
                        print(", depth: " + d.get("depth"));
                        if (d.get("pathCount") != null) {
                            print(", pathCount: " + d.get("pathCount"));
                        }
                        if (d.get("ratio") != null) {
                            print(", ratio: " + df8.format(d.get("ratio")));
                        }
                        Document dollarList = reader.getList(pubkey, "$");
                        if (dollarList != null && dollarList.get("maxPosition") != null) {
                            print(", count: " + (dollarList.getLong("maxPosition") + 1));
                        }
                        if (d.get("quota") != null) {
                            print(", quota: " + d.get("quota"));
                        }
                        println("");
                        println("</li>");
                        listed++;
                    }
                }
                println("</ol>");
                printHtmlFooter();
                logger.info("Listed {} accounts (format=html) for {}", listed, getFullRequest());
            }
        } else if (req.equals("/agent") && context.request().getParam("id") != null) {
            String agentId = context.request().getParam("id");
            logger.info("Serving agent detail for id={} format={}", Utils.getAgentLabel(agentId), format);
            // An agent this registry does not know is not an error on our side: the agents are
            // rebuilt with every trust calculation, and a registry that is still loading has
            // none yet, while clients keep asking for the ones they know from elsewhere.
            if (TYPE_JSON.equals(format)) {
                AgentInfo agentInfo = AgentInfo.get(reader, agentId);
                if (agentInfo == null) {
                    respondAgentNotFound(agentId);
                    return;
                }
                print(agentInfo.asJson());
            } else {
                Document agentDoc = reader.getAgent(agentId);
                if (agentDoc == null) {
                    respondAgentNotFound(agentId);
                    return;
                }
                String agentName = agentDoc.getString("name");
                String headingSuffix = (agentName != null && !agentName.isBlank()) ? " (" + agentName + ")" : "";
                printHtmlHeader("Agent " + Utils.getAgentLabel(agentId) + headingSuffix + " - Nanopub Registry");
                println("<h1>Agent " + Utils.getAgentLabel(agentId) + headingSuffix + "</h1>");
                println("<p><a href=\"" + base() + "/agents\">&lt; Agent List</a></p>");
                println("<h3>Formats</h3>");
                println("<p>");
                println("<a href=\"agent.json?id=" + URLEncoder.encode(agentId, "UTF-8") + "\">.json</a> |");
                println("<a href=\"agent.json.txt?id=" + URLEncoder.encode(agentId, "UTF-8") + "\">.json.txt</a>");
                println("</p>");
                println("<h3>ID</h3>");
                println("<p><a href=\"" + agentId + "\"><code>" + agentId + "</code></a></p>");
                println("<h3>Properties</h3>");
                println("<ul>");
                if (agentName != null && !agentName.isBlank()) {
                    println("<li>Name: " + agentName + "</li>");
                }
                println("<li>Average path count: " + agentDoc.get("avgPathCount") + "</li>");
                println("<li>Total ratio: " + agentDoc.get("totalRatio") + "</li>");
                println("</ul>");
                println("<h3>Accounts</h3>");
                println("<p>Count: " + agentDoc.get("accountCount") + "</p>");
                println("<p><a href=\"agentAccounts?id=" + URLEncoder.encode(agentId, "UTF-8") + "\">&gt; agentAccounts</a></p>");
                printHtmlFooter();
            }
        } else if (req.equals("/agentAccounts") && context.request().getParam("id") != null) {
            String agentId = context.request().getParam("id");
            logger.info("Serving agent accounts for id={} format={}", Utils.getAgentLabel(agentId), format);
            Iterator<Document> c = reader.accountsByAgent(agentId).iterator();
            if (TYPE_JSON.equals(format)) {
                int count = 0;
                println("[");
                while (c.hasNext()) {
                    print(c.next().toJson());
                    println(c.hasNext() ? "," : "");
                    count++;
                }
                println("]");
                logger.info("Served {} agent accounts for id={} (format=json)", count, Utils.getAgentLabel(agentId));
            } else {
                Document agentDoc = reader.getAgent(agentId);
                String agentName = (agentDoc != null) ? agentDoc.getString("name") : null;
                String headingSuffix = (agentName != null && !agentName.isBlank()) ? " (" + agentName + ")" : "";
                printHtmlHeader("Accounts of Agent " + Utils.getAgentLabel(agentId) + headingSuffix + " - Nanopub Registry");
                println("<h1>Accounts of Agent " + Utils.getAgentLabel(agentId) + headingSuffix + "</h1>");
                println("<p><a href=\"" + base() + "/agent?id=" + URLEncoder.encode(agentId, "UTF-8") + "\">&lt; Agent</a></p>");
                println("<h3>Formats</h3>");
                println("<p>");
                println("<a href=\"agentAccounts.json?id=" + URLEncoder.encode(agentId, "UTF-8") + "\">.json</a> |");
                println("<a href=\"agentAccounts.json.txt?id=" + URLEncoder.encode(agentId, "UTF-8") + "\">.json.txt</a>");
                println("</p>");
                println("<h3>Account List</h3>");
                println("<ul>");
                int listed = 0;
                while (c.hasNext()) {
                    Document d = c.next();
                    String pubkey = d.getString("pubkey");
                    //				Object iCount = getMaxValue("listEntries", new Document("pubkey", pubkey).append("type", INTRO_TYPE_HASH), "position");
                    //				Object eCount = getMaxValue("listEntries", new Document("pubkey", pubkey).append("type", ENDORSE_TYPE), "position");
                    //				Object fCount = getMaxValue("listEntries", new Document("pubkey", pubkey).append("type", "$"), "position");
                    Document dollarList = reader.getList(pubkey, "$");
                    long npCount = (dollarList != null && dollarList.get("maxPosition") != null)
                            ? dollarList.getLong("maxPosition") + 1 : 0;
                    String accountName = d.getString("name");
                    String nameSuffix = (accountName != null && !accountName.isBlank()) ? " (" + accountName + ")" : "";
                    println("<li><a href=\"" + base() + "/list/" + pubkey + "\"><code>" + getLabel(pubkey) + "</code></a>" + nameSuffix + " (" + d.get("status") + "), " + "count " + npCount + ", " + "quota " + d.get("quota") + ", " + "ratio " + df8.format(d.get("ratio")) + ", " + "path count " + d.get("pathCount") + "</li>");
                    listed++;
                }
                println("</ul>");
                printHtmlFooter();
                logger.info("Listed {} accounts for agent id={} (format=html)", listed, Utils.getAgentLabel(agentId));
            }
        } else if (req.equals("/agents")) {
            Iterator<Document> c = reader.agents().iterator();
            if (TYPE_JSON.equals(format)) {
                int count = 0;
                println("[");
                while (c.hasNext()) {
                    print(c.next().toJson());
                    println(c.hasNext() ? "," : "");
                    count++;
                }
                println("]");
                logger.info("Served {} agents (format=json)", count);
            } else {
                int listed = 0;
                printHtmlHeader("Agent List - Nanopub Registry");
                println("<h1>Agent List</h1>");
                println("<p><a href=\"" + base() + "/\">&lt; Home</a></p>");
                println("<h3>Formats</h3>");
                println("<p>");
                println("<a href=\"agents.json\">.json</a> |");
                println("<a href=\"agents.json.txt\">.json.txt</a>");
                println("</p>");
                println("<h3>Agents</h3>");
                println("<ol>");
                while (c.hasNext()) {
                    Document d = c.next();
                    if (d.get("agent").equals("$")) {
                        continue;
                    }
                    String a = d.getString("agent");
                    int accountCount = d.getInteger("accountCount");
                    String name = d.getString("name");
                    String nameSuffix = (name != null && !name.isBlank()) ? " (" + name + ")" : "";
                    println("<li><a href=\"" + base() + "/agent?id=" + URLEncoder.encode(a, "UTF-8") + "\">" + Utils.getAgentLabel(a) + "</a>" + nameSuffix + ", " + accountCount + " account" + (accountCount == 1 ? "" : "s") + ", " + "ratio " + df8.format(d.get("totalRatio")) + ", " + "avg. path count " + df1.format(d.get("avgPathCount")) + "</li>");
                    listed++;
                }
                println("</ol>");
                printHtmlFooter();
                logger.info("Listed {} agents (format=html)", listed);
            }
        } else if (req.equals("/nanopubs")) {
            if (TYPE_JELLY.equals(format)) {
                // Return all nanopubs after counter X (-1 by default)
                long afterCounter;
                try {
                    afterCounter = Long.parseLong(getParam("afterCounter", "-1"));
                } catch (NumberFormatException ex) {
                    logger.warn("Invalid afterCounter parameter for {}: {}", getFullRequest(), getParam("afterCounter", ""), ex);
                    context.response().setStatusCode(400).setStatusMessage("Invalid afterCounter parameter.");
                    return;
                }
                logger.info("Streaming nanopubs.jelly afterCounter={}", afterCounter);
                try (JellyStream result = reader.nanopubsAfterCounter(afterCounter)) {
                    BufferOutputStream outputStream = new BufferOutputStream();
                    result.stream().writeToByteStream(outputStream);
                    flush();
                    context.response().write(outputStream.getBuffer());
                }
                logger.info("Finished streaming nanopubs.jelly for {}", getFullRequest());
            } else {
                // Return nanopubs as streamed JSON or HTML
                String sortParam = getParam("sort", "date");

                if (TYPE_JSON.equals(format)) {
                    CloseableIterator<String> ids;
                    if ("id".equals(sortParam)) {
                        ids = reader.nanopubIdsByIdAsc(getParam("after", ""));
                    } else {
                        // sort=date (default): latest first, using indexed counter field
                        ids = reader.nanopubIdsByCounterDesc();
                    }
                    int count = 0;
                    try (CloseableIterator<String> c = ids) {
                        println("[");
                        boolean first = true;
                        while (c.hasNext()) {
                            if (!first) {
                                println(",");
                            }
                            first = false;
                            print(gson.toJson(c.next()));
                            count++;
                        }
                        println("\n]");
                    }
                    logger.info("Served {} nanopub ids (format=json, sort={})", count, sortParam);
                } else {
                    printHtmlHeader("Nanopubs - Nanopub Registry");
                    println("<h1>Nanopubs</h1>");
                    println("<p><a href=\"" + base() + "/\">&lt; Home</a></p>");
                    println("<h3>All Nanopub IDs (JSON, latest first)</h3>");
                    println("<p>");
                    println("<a href=\"nanopubs.json\">.json</a> |");
                    println("<a href=\"nanopubs.json.txt\">.json.txt</a>");
                    println("</p>");
                    println("<h3>All Nanopub IDs (JSON, sorted by artifact code)</h3>");
                    println("<p>");
                    println("<a href=\"nanopubs.json?sort=id\">.json</a> |");
                    println("<a href=\"nanopubs.json.txt?sort=id\">.json.txt</a>");
                    println("</p>");
                    println("<h3>All Nanopubs (Jelly)</h3>");
                    println("<p><a href=\"nanopubs.jelly\">.jelly</a></p>");
                    println("<h3>Latest Nanopubs (max. 1000)</h3>");
                    println("<ol>");
                    int listed = 0;
                    for (String npId : reader.latestNanopubIds(1000)) {
                        println("<li><a href=\"" + base() + "/np/" + npId + "\"><code>" + getLabel(npId) + "</code></a></li>");
                        listed++;
                    }
                    println("</ol>");
                    printHtmlFooter();
                    logger.info("Listed {} latest nanopubs (format=html)", listed);
                }
            }
        } else if (req.equals("/pubkeys")) {
            Iterator<String> c = reader.pubkeys().iterator();
            if (TYPE_JSON.equals(format)) {
                int count = 0;
                println("[");
                while (c.hasNext()) {
                    print(gson.toJson(c.next()));
                    println(c.hasNext() ? "," : "");
                    count++;
                }
                println("]");
                logger.info("Served {} pubkeys (format=json)", count);
            } else {
                int listed = 0;
                printHtmlHeader("Pubkey List - Nanopub Registry");
                println("<h1>Pubkey List</h1>");
                println("<p><a href=\"" + base() + "/\">&lt; Home</a></p>");
                println("<h3>Formats</h3>");
                println("<p>");
                println("<a href=\"pubkeys.json\">.json</a> |");
                println("<a href=\"pubkeys.json.txt\">.json.txt</a>");
                println("</p>");
                println("<h3>Pubkeys</h3>");
                java.util.Map<String, Long> counts = reader.pubkeyNanopubCounts();
                println("<ol>");
                while (c.hasNext()) {
                    String pubkey = c.next();
                    if (!pubkey.equals("$")) {
                        println("<li>");
                        print("<a href=\"" + base() + "/list/" + pubkey + "\"><code>" + getLabel(pubkey) + "</code></a>");
                        Long count = counts.get(pubkey);
                        if (count != null) {
                            print(" (" + count + " nanopub" + (count == 1 ? "" : "s") + ")");
                        }
                        println("");
                        println("</li>");
                        listed++;
                    }
                }
                println("</ol>");
                printHtmlFooter();
                logger.info("Listed {} pubkeys (format=html)", listed);
            }
        } else {
            logger.warn("Invalid list request path: {}", getFullRequest());
            context.response().setStatusCode(400).setStatusMessage("Invalid request: " + getFullRequest());
        }
    }

    private void respondAgentNotFound(String agentId) {
        logger.info("Agent not found: {}", Utils.getAgentLabel(agentId));
        getContext().response().setStatusCode(404).setStatusMessage("Not found: " + getFullRequest());
    }

    private static String getLabel(Object obj) {
        if (obj == null) {
            return null;
        }
        if (obj.toString().length() < 10) {
            return obj.toString();
        }
        return obj.toString().substring(0, 10);
    }

}
