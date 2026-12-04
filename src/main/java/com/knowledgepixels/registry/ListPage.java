package com.knowledgepixels.registry;

import com.google.gson.Gson;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoCursor;
import io.vertx.ext.web.RoutingContext;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.nanopub.jelly.NanopubStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URLEncoder;
import java.util.List;

import static com.knowledgepixels.registry.RegistryDB.collection;
import static com.knowledgepixels.registry.RegistryDB.unhash;
import static com.knowledgepixels.registry.Utils.*;
import static com.mongodb.client.model.Aggregates.*;
import static com.mongodb.client.model.Filters.gt;
import static com.mongodb.client.model.Indexes.ascending;
import static com.mongodb.client.model.Indexes.descending;
import static com.mongodb.client.model.Projections.exclude;
import static com.mongodb.client.model.Projections.include;

public class ListPage extends Page {

    private static final Gson gson = new Gson();
    private static final Logger logger = LoggerFactory.getLogger(ListPage.class);

    public static void show(RoutingContext context) {
        ListPage page;
        logger.info("Received list request: {}", context.request().path());
        try (ClientSession s = RegistryDB.getClient().startSession()) {
            // No transaction here: the nanopubs.jelly endpoint streams large result sets
            // that would exceed MongoDB's transaction timeout.
            page = new ListPage(s, context);
            page.show();
        } catch (IOException ex) {
            logger.warn("Failed to show list for request {}: {} ({})", context.request().path(), ex.getMessage(), ex.getClass().getSimpleName(), ex);
        } finally {
            logger.debug("Ending response for list request: {}", context.request().path());
            context.response().end();
        }
    }

    private ListPage(ClientSession mongoSession, RoutingContext context) {
        super(mongoSession, context);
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
                        Document match = collection("listEntries").find(mongoSession,
                                new Document("pubkey", pubkey).append("type", type).append("checksum", checksum)).first();
                        if (match != null) {
                            long matchPos = match.getLong("position");
                            if (matchPos > afterPosition) {
                                afterPosition = matchPos;
                            }
                        }
                    }
                }

                // Build pipeline with optional position filter
                Document matchFilter = new Document("pubkey", pubkey).append("type", type);
                if (afterPosition >= 0) {
                    matchFilter.append("position", new Document("$gt", afterPosition));
                }
                List<Bson> pipeline = List.of(match(matchFilter), sort(ascending("position")),
                        lookup("nanopubs", "np", "_id", "nanopub"), project(new Document("jelly", "$nanopub.jelly")), unwind("$jelly"));
                try (var result = collection("listEntries").aggregate(mongoSession, pipeline).cursor()) {
                    logger.info("Streaming Jelly nanopubs for pubkey={} type={} afterPosition={}", getLabel(pubkey), getLabel(type), afterPosition);
                    NanopubStream npStream = NanopubStream.fromMongoCursor(result);
                    BufferOutputStream outputStream = new BufferOutputStream();
                    npStream.writeToByteStream(outputStream);
                    context.response().write(outputStream.getBuffer());
                    logger.info("Finished streaming Jelly nanopubs for pubkey={} type={}", getLabel(pubkey), getLabel(type));
                }
            } else {
                try (MongoCursor<Document> c = collection("listEntries").find(mongoSession, new Document("pubkey", pubkey).append("type", type)).projection(exclude("_id")).sort(ascending("position")).cursor()) {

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
                        println("<p><a href=\"/list/" + pubkey + "\">&lt; Pubkey</a></p>");
                        println("<h3>Formats</h3>");
                        println("<p>");
                        println("<a href=\"/list/" + pubkey + "/" + type + ".json\">.json</a> |");
                        println("<a href=\"/list/" + pubkey + "/" + type + ".json.txt\">.json.txt</a>");
                        println("</p>");
                        println("<h3>Pubkey Hash</h3>");
                        println("<p><code>" + pubkey + "</code></p>");
                        println("<h3>Type Hash</h3>");
                        println("<p><code>" + type + "</code></p>");
                        println("<h3>Entries</h3>");
                        println("<ol>");
                        while (c.hasNext()) {
                            Document d = c.next();
                            println("<li><a href=\"/np/" + d.getString("np") + "\"><code>" + getLabel(d.getString("np")) + "</code></a></li>");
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
            try (MongoCursor<Document> c = collection("lists").find(mongoSession, new Document("pubkey", pubkey)).projection(exclude("_id")).cursor()) {
                if (TYPE_JSON.equals(format)) {
                    int count = 0;
                    println("[");
                    while (c.hasNext()) {
                        Document list = c.next();
                        // For peers to tell whether their list holds the same nanopubs (issue #266).
                        String checksum = RegistryDB.getListChecksum(mongoSession, pubkey, list.getString("type"));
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
                    println("<p><a href=\"/list\">&lt; Current Trust State</a></p>");
                    println("<h3>Formats</h3>");
                    println("<p>");
                    println("<a href=\"/list/" + pubkey + ".json\">.json</a> |");
                    println("<a href=\"/list/" + pubkey + ".json.txt\">.json.txt</a>");
                    println("</p>");
                    println("<h3>Pubkey Hash</h3>");
                    println("<p><code>" + pubkey + "</code></p>");
                    println("<h3>Entry Lists</h3>");
                    println("<ol>");
                    while (c.hasNext()) {
                        Document d = c.next();
                        String type = d.getString("type");
                        println("<li>");
                        println("<a href=\"/list/" + pubkey + "/" + type + "\"><code>" + getLabel(type) + "</code></a> ");
                        if (type.equals("$")) {
                            println("(all types)");
                        } else {
                            String typeUri = unhash(type);
                            println("(type " + (typeUri != null ? typeUri : type) + ")");
                        }
                        println("</li>");
                        listed++;
                    }
                    println("</ol>");
                    printHtmlFooter();
                    logger.info("Listed {} entry lists for pubkey={} (format=html)", listed, getLabel(pubkey));
                }
            }
        } else if (req.equals("/list")) {
            try (var c = collection(Collection.ACCOUNTS.toString()).find(mongoSession).sort(ascending("pubkey")).projection(exclude("_id")).cursor()) {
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
                    println("<p><a href=\"/\">&lt; Home</a></p>");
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
                            println("<a href=\"/list/" + pubkey + "\"><code>" + getLabel(pubkey) + "</code></a>");
                            String a = d.getString("agent");
                            if (a != null && !a.isBlank()) {
                                print(" by <a href=\"/agent?id=" + URLEncoder.encode(a, "UTF-8") + "\">" + Utils.getAgentLabel(a) + "</a>");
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
                            Document dollarList = RegistryDB.getOne(mongoSession, "lists",
                                    new Document("pubkey", pubkey).append("type", "$"));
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
            }
        } else if (req.equals("/agent") && context.request().getParam("id") != null) {
            String agentId = context.request().getParam("id");
            logger.info("Serving agent detail for id={} format={}", Utils.getAgentLabel(agentId), format);
            // An agent this registry does not know is not an error on our side: the agents are
            // rebuilt with every trust calculation, and a registry that is still loading has
            // none yet, while clients keep asking for the ones they know from elsewhere.
            if (TYPE_JSON.equals(format)) {
                AgentInfo agentInfo = AgentInfo.get(mongoSession, agentId);
                if (agentInfo == null) {
                    respondAgentNotFound(agentId);
                    return;
                }
                print(agentInfo.asJson());
            } else {
                Document agentDoc = RegistryDB.getOne(mongoSession, Collection.AGENTS.toString(), new Document("agent", agentId));
                if (agentDoc == null) {
                    respondAgentNotFound(agentId);
                    return;
                }
                String agentName = agentDoc.getString("name");
                String headingSuffix = (agentName != null && !agentName.isBlank()) ? " (" + agentName + ")" : "";
                printHtmlHeader("Agent " + Utils.getAgentLabel(agentId) + headingSuffix + " - Nanopub Registry");
                println("<h1>Agent " + Utils.getAgentLabel(agentId) + headingSuffix + "</h1>");
                println("<p><a href=\"/agents\">&lt; Agent List</a></p>");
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
            try (MongoCursor<Document> c = collection(Collection.ACCOUNTS.toString()).find(mongoSession, new Document("agent", agentId)).projection(exclude("_id")).cursor()) {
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
                    Document agentDoc = RegistryDB.getOne(mongoSession, Collection.AGENTS.toString(), new Document("agent", agentId));
                    String agentName = (agentDoc != null) ? agentDoc.getString("name") : null;
                    String headingSuffix = (agentName != null && !agentName.isBlank()) ? " (" + agentName + ")" : "";
                    printHtmlHeader("Accounts of Agent " + Utils.getAgentLabel(agentId) + headingSuffix + " - Nanopub Registry");
                    println("<h1>Accounts of Agent " + Utils.getAgentLabel(agentId) + headingSuffix + "</h1>");
                    println("<p><a href=\"/agent?id=" + URLEncoder.encode(agentId, "UTF-8") + "\">&lt; Agent</a></p>");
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
                        Document dollarList = RegistryDB.getOne(mongoSession, "lists",
                                new Document("pubkey", pubkey).append("type", "$"));
                        long npCount = (dollarList != null && dollarList.get("maxPosition") != null)
                                ? dollarList.getLong("maxPosition") + 1 : 0;
                        String accountName = d.getString("name");
                        String nameSuffix = (accountName != null && !accountName.isBlank()) ? " (" + accountName + ")" : "";
                        println("<li><a href=\"/list/" + pubkey + "\"><code>" + getLabel(pubkey) + "</code></a>" + nameSuffix + " (" + d.get("status") + "), " + "count " + npCount + ", " + "quota " + d.get("quota") + ", " + "ratio " + df8.format(d.get("ratio")) + ", " + "path count " + d.get("pathCount") + "</li>");
                        listed++;
                    }
                    println("</ul>");
                    printHtmlFooter();
                    logger.info("Listed {} accounts for agent id={} (format=html)", listed, Utils.getAgentLabel(agentId));
                }
            }
        } else if (req.equals("/agents")) {
            try (MongoCursor<Document> c = collection(Collection.AGENTS.toString()).find(mongoSession).sort(descending("totalRatio")).projection(exclude("_id")).cursor()) {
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
                    println("<p><a href=\"/\">&lt; Home</a></p>");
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
                        println("<li><a href=\"/agent?id=" + URLEncoder.encode(a, "UTF-8") + "\">" + Utils.getAgentLabel(a) + "</a>" + nameSuffix + ", " + accountCount + " account" + (accountCount == 1 ? "" : "s") + ", " + "ratio " + df8.format(d.get("totalRatio")) + ", " + "avg. path count " + df1.format(d.get("avgPathCount")) + "</li>");
                        listed++;
                    }
                    println("</ol>");
                    printHtmlFooter();
                    logger.info("Listed {} agents (format=html)", listed);
                }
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
                var pipeline = collection(Collection.NANOPUBS.toString()).find(mongoSession).filter(gt("counter", afterCounter)).sort(ascending("counter"))
                        .projection(include("jelly", "counter"));

                try (var result = pipeline.cursor()) {
                    NanopubStream npStream = NanopubStream.fromMongoCursorWithCounter(result);
                    BufferOutputStream outputStream = new BufferOutputStream();
                    npStream.writeToByteStream(outputStream);
                    context.response().write(outputStream.getBuffer());
                }
                logger.info("Finished streaming nanopubs.jelly for {}", getFullRequest());
            } else {
                // Return nanopubs as streamed JSON or HTML
                String sortParam = getParam("sort", "date");

                if (TYPE_JSON.equals(format)) {
                    Bson filter;
                    Bson sort;
                    if ("id".equals(sortParam)) {
                        String afterId = getParam("after", "");
                        filter = afterId.isEmpty() ? new Document() : gt("_id", afterId);
                        sort = ascending("_id");
                    } else {
                        // sort=date (default): latest first, using indexed counter field
                        filter = new Document();
                        sort = descending("counter");
                    }
                    int count = 0;
                    try (MongoCursor<Document> c = collection(Collection.NANOPUBS.toString()).find(mongoSession)
                            .filter(filter).sort(sort)
                            .projection(include("_id")).cursor()) {
                        println("[");
                        boolean first = true;
                        while (c.hasNext()) {
                            if (!first) {
                                println(",");
                            }
                            first = false;
                            print(gson.toJson(c.next().getString("_id")));
                            count++;
                        }
                        println("\n]");
                    }
                    logger.info("Served {} nanopub ids (format=json, sort={})", count, sortParam);
                } else {
                    printHtmlHeader("Nanopubs - Nanopub Registry");
                    println("<h1>Nanopubs</h1>");
                    println("<p><a href=\"/\">&lt; Home</a></p>");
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
                    try (MongoCursor<Document> c = collection(Collection.NANOPUBS.toString()).find(mongoSession)
                            .sort(descending("counter")).limit(1000).cursor()) {
                        while (c.hasNext()) {
                            String npId = c.next().getString("_id");
                            println("<li><a href=\"/np/" + npId + "\"><code>" + getLabel(npId) + "</code></a></li>");
                            listed++;
                        }
                    }
                    println("</ol>");
                    printHtmlFooter();
                    logger.info("Listed {} latest nanopubs (format=html)", listed);
                }
            }
        } else if (req.equals("/pubkeys")) {
            try (var c = collection("lists").distinct(mongoSession, "pubkey", String.class).cursor()) {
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
                    println("<p><a href=\"/\">&lt; Home</a></p>");
                    println("<h3>Formats</h3>");
                    println("<p>");
                    println("<a href=\"pubkeys.json\">.json</a> |");
                    println("<a href=\"pubkeys.json.txt\">.json.txt</a>");
                    println("</p>");
                    println("<h3>Pubkeys</h3>");
                    println("<ol>");
                    while (c.hasNext()) {
                        String pubkey = c.next();
                        if (!pubkey.equals("$")) {
                            println("<li>");
                            println("<a href=\"/list/" + pubkey + "\"><code>" + getLabel(pubkey) + "</code></a>");
                            println("</li>");
                            listed++;
                        }
                    }
                    println("</ol>");
                    printHtmlFooter();
                    logger.info("Listed {} pubkeys (format=html)", listed);
                }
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
