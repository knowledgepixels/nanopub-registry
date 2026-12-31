package com.knowledgepixels.registry;

import com.knowledgepixels.registry.store.RegistryReader;
import com.knowledgepixels.registry.store.RegistryStores;
import io.vertx.core.Context;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.ext.web.RoutingContext;
import org.apache.commons.lang.StringEscapeUtils;
import org.nanopub.jelly.NanopubStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.text.DecimalFormat;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.locks.LockSupport;

public abstract class Page {

    private static final Logger logger = LoggerFactory.getLogger(Page.class);

    // Of the page and not shared: pages are written by several threads, and a DecimalFormat
    // is for one thread at a time.
    protected final DecimalFormat df8 = new DecimalFormat("0.00000000");
    protected final DecimalFormat df1 = new DecimalFormat("0.0");

    /**
     * How long a client may go without reading anything of a response that is being written
     * for it, before the request is given up.
     */
    static final long CLIENT_STALLED_MS = 60_000;

    /**
     * A response that is not written any further: its client has closed the connection, or
     * has stopped reading.
     */
    static final class ClientGone extends RuntimeException {

        ClientGone(String message) {
            super(message, null, false, false);
        }
    }

    private RoutingContext context;
    protected final RegistryReader reader;
    private final String basePath;
    protected Map<String, Object> serverInfo;

    private String presentationFormat;
    private String extension;
    private String requestString;

    /**
     * Constructor for the Page class.
     *
     * @param reader  The store reader serving this request.
     * @param context The routing context.
     */
    public Page(RegistryReader reader, RoutingContext context) {
        this.reader = reader;
        this.context = context;
        context.response().setChunked(true);

        // Fetch all serverInfo key-value pairs in one query instead of separate getValue calls
        serverInfo = reader.serverInfo();
        context.response().putHeader("Nanopub-Registry-Version", Utils.getVersion());
        context.response().putHeader("Nanopub-Registry-Status", serverInfo.get("status") + "");
        context.response().putHeader("Nanopub-Registry-Setup-Id", serverInfo.get("setupId") + "");
        context.response().putHeader("Nanopub-Registry-Trust-State-Counter", serverInfo.get("trustStateCounter") + "");
        context.response().putHeader("Nanopub-Registry-Last-Trust-State-Update", serverInfo.get("lastTrustStateUpdate") + "");
        context.response().putHeader("Nanopub-Registry-Trust-State-Hash", serverInfo.get("trustStateHash") + "");
        // Sent only if there is one: a registry on an older version does not send this header
        // either, and whoever compares registries falls back to the trust state hash by its
        // absence (issue #223).
        Object trustNetworkHash = serverInfo.get("trustNetworkHash");
        if (trustNetworkHash != null) {
            context.response().putHeader("Nanopub-Registry-Trust-Network-Hash", trustNetworkHash.toString());
        }
        Long maxCounter = reader.maxCounter();
        context.response().putHeader("Nanopub-Registry-Load-Counter", maxCounter + "");
        context.response().putHeader("Nanopub-Registry-Nanopub-Count", reader.nanopubCount() + "");
        context.response().putHeader("Nanopub-Registry-Test-Instance", String.valueOf(serverInfo.get("testInstance") != null && (Boolean) serverInfo.get("testInstance")));
        // The configuration in effect, not a copy stored at first launch, which goes stale.
        context.response().putHeader("Nanopub-Registry-Coverage-Types", RegistryInfo.coverageTypes(serverInfo));
        context.response().putHeader("Nanopub-Registry-Coverage-Agents", RegistryInfo.coverageAgents(serverInfo));
        context.response().putHeader("Nanopub-Registry-Read-Only", String.valueOf(ReadOnlyMode.isEnabled()));
        // What a store that cannot change holds, in one value: whoever has looked at it once
        // need not look again while this stays the same. A live registry sends none.
        String storeChecksum = reader.storeChecksum();
        if (storeChecksum != null) {
            context.response().putHeader("Nanopub-Registry-Store-Checksum", storeChecksum);
        }

        basePath = RegistryStores.basePath(context);
        String path = context.request().path();
        if (!basePath.isEmpty() && path.startsWith(basePath + "/")) {
            // A store of a directory, served under /r/<name>/: what follows is a request to
            // that store, as it would be at the root of a registry that serves one store.
            path = path.substring(basePath.length());
        }
        String r = path.substring(1);
        if (r.endsWith(".txt")) {
            presentationFormat = "text/plain";
            r = r.replaceFirst("\\.txt$", "");
        } else if (r.endsWith(".html")) {
            presentationFormat = "text/html";
            r = r.replaceFirst("\\.html$", "");
//		} else if (r.endsWith(".gz")) {
//			presentationFormat = "application/x-gzip";
//			r = r.replaceFirst("\\.gz$", "");
        }
        if (r.matches(".*\\.[a-z]{1,10}")) {
            extension = r.replaceFirst("^.*\\.([a-z]{1,10})$", "$1");
            requestString = r.replaceFirst("^(.*)\\.[a-z]{1,10}$", "$1");
        } else {
            requestString = r;
        }

        logger.debug("Initialized Page for path={} requestString={} extension={} presentationFormat={}",
                context.request().path(), requestString, extension, presentationFormat);
        if (serverInfo.get("setupId") == null || serverInfo.get("status") == null) {
            logger.warn("Server info incomplete for request {}: setupId={} status={}", getFullRequest(), serverInfo.get("setupId"), serverInfo.get("status"));
        }
    }

    /**
     * The path this request's registry is served under, to put in front of the links to its
     * pages: empty for a registry at the root, {@code /r/<name>} for a store of a directory.
     */
    protected String base() {
        return basePath;
    }

    /**
     * Get the routing context.
     *
     * @return The routing context.
     */
    public RoutingContext getContext() {
        return context;
    }

    /**
     * Print a line to the response.
     *
     * @param s The string to print.
     */
    public void println(String s) {
        print(s + "\n");
    }

    /**
     * Print a string to the response.
     *
     * @param s The string to print.
     */
    public void print(String s) {
        if (context.request().method() == HttpMethod.HEAD) {
            logger.debug("Suppressing response body for HEAD request: {}", context.request().path());
            return;
        }
        pending.append(s);
        if (pending.length() >= WRITE_CHARS) {
            flush();
        }
    }

    /**
     * The characters that are printed before they are written to the response in one piece.
     */
    static final int WRITE_CHARS = 32 * 1024;

    /**
     * What has been printed and not written to the response yet. A listing is printed as
     * millions of short strings, and each write to the response is a message to the event
     * loop, of which Vert.x takes 16 before the response counts as full: written one by one,
     * a listing is held back every few hundred bytes.
     */
    private final StringBuilder pending = new StringBuilder();

    /**
     * Writes to the response what has been printed so far. To be called before anything is
     * written to the response directly, and at the end, which {@link #end} does.
     *
     * @throws ClientGone if the client has closed the connection, or stopped reading
     */
    public void flush() {
        if (pending.isEmpty()) {
            return;
        }
        HttpServerResponse response = context.response();
        if (response.closed()) {
            throw new ClientGone("the client has closed the connection");
        }
        String out = pending.toString();
        pending.setLength(0);
        response.write(out);
        // In characters, of which each is a byte at least.
        pace().wrote(out.length());
        waitForClient(response);
    }

    /**
     * How fast the client of this page has to read it.
     */
    private ClientPace pace;

    private ClientPace pace() {
        if (pace == null) {
            pace = ClientPace.fromEnvironment();
        }
        return pace;
    }

    /**
     * Sets how fast the client of this page has to read it, in place of what the environment
     * sets.
     */
    void setPace(ClientPace pace) {
        this.pace = pace;
    }

    /**
     * Ends the response of a page, after writing what the page has printed and not written
     * yet.
     *
     * @param page the page, or null if it could not be made
     */
    static void end(Page page, RoutingContext context) {
        if (page != null && page.abandoned) {
            // Not ended: an end would tell the client that it has all of it.
            return;
        }
        try {
            if (page != null) {
                page.flush();
            }
        } finally {
            if (page == null || !page.abandoned) {
                context.response().end();
            }
        }
    }

    /**
     * Whether the response was given up after a part of it was written.
     */
    private boolean abandoned;

    /**
     * Gives the response up after a part of it was written: the connection is closed and the
     * response is not ended, so that the client does not take the part for the whole.
     */
    private ClientGone abandon(String why) {
        abandoned = true;
        context.request().connection().close();
        return new ClientGone(why);
    }

    /**
     * The bytes written to the response through {@link #bytes()}.
     */
    private long bytesWritten;

    /**
     * The response as a stream of bytes, for what is not printed. What is written to it goes
     * to the response in pieces of {@link #WRITE_CHARS} bytes, each of which waits for the
     * client as a printed piece does, and the rest when the stream is closed.
     */
    protected OutputStream bytes() {
        flush();
        return new OutputStream() {

            private final byte[] piece = new byte[WRITE_CHARS];
            private int filled;

            @Override
            public void write(int b) {
                piece[filled++] = (byte) b;
                if (filled == piece.length) {
                    send();
                }
            }

            @Override
            public void write(byte[] bytes, int offset, int length) {
                while (length > 0) {
                    int n = Math.min(length, piece.length - filled);
                    System.arraycopy(bytes, offset, piece, filled, n);
                    filled += n;
                    offset += n;
                    length -= n;
                    if (filled == piece.length) {
                        send();
                    }
                }
            }

            @Override
            public void flush() {
                // Pieces go out when they are full: a writer that flushes after every few
                // bytes would otherwise undo them.
            }

            @Override
            public void close() {
                send();
            }

            private void send() {
                if (filled == 0) {
                    return;
                }
                HttpServerResponse response = context.response();
                if (response.closed()) {
                    throw new ClientGone("the client has closed the connection");
                }
                response.write(Buffer.buffer(Arrays.copyOf(piece, filled)));
                bytesWritten += filled;
                pace().wrote(filled);
                filled = 0;
                waitForClient(response);
            }
        };
    }

    /**
     * Writes a stream of nanopubs to the response as Jelly, frame by frame as the store
     * delivers them. The stream is not built in memory first: all nanopubs of a store can be
     * gigabytes, and a client that has left would be served to the end.
     * <p>
     * A Jelly stream has no mark at its end, so one that breaks off reads as a shorter one.
     * If the store fails after a part was written, the response is therefore given up, and
     * the client sees a connection that broke.
     *
     * @throws ClientGone if the client has gone, or the response was given up
     */
    protected void writeJelly(NanopubStream stream) {
        long before = bytesWritten;
        try (OutputStream out = bytes()) {
            stream.writeToByteStream(out);
        } catch (ClientGone ex) {
            throw ex;
        } catch (IOException | RuntimeException ex) {
            if (ex.getCause() instanceof ClientGone gone) {
                throw gone;
            }
            if (bytesWritten == before) {
                throw ex instanceof RuntimeException r ? r : new RuntimeException(ex);
            }
            logger.warn("Giving up the response to {} after {} bytes: {}", context.request().path(), bytesWritten - before, ex.toString());
            throw abandon("the store failed after " + (bytesWritten - before) + " bytes were written");
        }
    }

    /**
     * Holds the writing of a response back while its client is behind with reading it. A
     * page is written as fast as its store delivers, and what the client has not taken yet is
     * kept in memory: without this, a listing of 70 MB for a slow client is 70 MB of memory,
     * and a few of them are all there is. Not on the event loop, which must not wait.
     *
     * @throws ClientGone if the client closes the connection, reads nothing for
     *                    {@link #CLIENT_STALLED_MS}, or reads more slowly than it has to
     *                    ({@link ClientPace})
     */
    private void waitForClient(HttpServerResponse response) {
        if (!response.writeQueueFull() || Context.isOnEventLoopThread()) {
            return;
        }
        ClientPace pace = pace();
        long deadline = System.currentTimeMillis() + CLIENT_STALLED_MS;
        // Mostly the event loop has only not got to the last writes yet, which takes it
        // microseconds: the first looks are close together, the later ones are not.
        long pauseNanos = 50_000;
        long last = System.nanoTime();
        while (response.writeQueueFull()) {
            if (response.closed()) {
                throw new ClientGone("the client has closed the connection");
            }
            if (System.currentTimeMillis() > deadline) {
                throw abandon("the client has read nothing for " + CLIENT_STALLED_MS / 1000 + "s");
            }
            LockSupport.parkNanos(pauseNanos);
            long now = System.nanoTime();
            if (pace.waited(System.currentTimeMillis(), now - last)) {
                throw abandon("the client has read less than " + pace.minBytesPerSecond() + " bytes a second for "
                        + pace.windowMs() / 1000 + "s");
            }
            last = now;
            pauseNanos = Math.min(pauseNanos * 2, 5_000_000);
        }
    }

    /**
     * Set the response content type.
     *
     * @param contentType The content type.
     */
    public void setRespContentType(String contentType) {
        if (context.request().method() == HttpMethod.HEAD) {
            logger.debug("Suppressing Content-Type header for HEAD request: {}", context.request().path());
            return;
        }
        context.response().putHeader("Content-Type", contentType);
        logger.debug("Set Content-Type={} for request={}", contentType, context.request().path());
    }

    /**
     * Show the page.
     *
     * @throws IOException If an I/O error occurs while showing the page.
     */
    protected abstract void show() throws IOException;

    /**
     * Print the HTML header.
     *
     * @param title The title of the page, as text: it is escaped here.
     */
    public void printHtmlHeader(String title) {
        println("<!DOCTYPE HTML>");
        println("<html><head>");
        println("<title>" + escapeHtml(title) + "</title>");
        println("<meta charset=\"utf-8\"/>");
        println("<link rel=\"stylesheet\" href=\"" + base() + "/style.css\" type=\"text/css\" media=\"screen\" title=\"Stylesheet\" />");
        println("</head><body>");
    }

    /**
     * Print the HTML footer.
     */
    public void printHtmlFooter() {
        println("</body></html>");
    }

    /**
     * Escape HTML special characters in a value, for element content and for attribute values
     * in double quotes. Everything a page prints that is not fixed text goes through this:
     * names, IRIs and hashes come from nanopubs, peers, request parameters or a store file,
     * and are text, not markup.
     *
     * @param value The value to escape.
     * @return The escaped text, or null for null.
     */
    public String escapeHtml(Object value) {
        return value == null ? null : StringEscapeUtils.escapeHtml(value.toString());
    }

    /**
     * Whether an IRI can be the target of a link: an http(s) one. Any other scheme is not
     * linked to, as an IRI from a nanopub or a request can be a {@code javascript:} one.
     */
    static boolean isLinkable(String iri) {
        return iri != null && iri.matches("(?i)https?://[^\\s\\p{Cntrl}]+");
    }

    /**
     * An IRI as a link to itself if it is an http(s) one, and as text otherwise.
     *
     * @param iri  The IRI.
     * @param html What the link shows, as HTML.
     */
    protected String linkTo(String iri, String html) {
        if (!isLinkable(iri)) {
            return html;
        }
        return "<a href=\"" + escapeHtml(iri) + "\">" + html + "</a>";
    }

    /**
     * The content type a response of the given format is sent with: the format, or the one a
     * {@code .txt} or {@code .html} at the end of the path asks for. Only a page that is HTML
     * is sent as HTML. Anything else that is asked for with {@code .html} is sent as plain
     * text: a nanopub or a list in any format holds text of whoever published it, which a
     * browser would run as markup.
     *
     * @param format The format of what is written.
     */
    protected String contentTypeFor(String format) {
        if (presentationFormat == null) {
            return format;
        }
        if (Utils.TYPE_HTML.equals(presentationFormat) && !Utils.TYPE_HTML.equals(format)) {
            return "text/plain";
        }
        return presentationFormat;
    }

    /**
     * Set the canonical link for this page.
     *
     * @param url The canonical URL.
     */
    public void setCanonicalLink(String url) {
        context.response().putHeader("Link", "<" + url + ">; rel=\"canonical\"");
    }

    /**
     * Get the presentation format requested, if any.
     *
     * @return The presentation format.
     */
    public String getPresentationFormat() {
        return presentationFormat;
    }

    /**
     * Get the extension requested, if any.
     *
     * @return The extension.
     */
    public String getExtension() {
        return extension;
    }

    /**
     * Get the request string with the leading slash and without extension.
     *
     * @return The request string.
     */
    public String getRequestString() {
        return "/" + requestString;
    }

    /**
     * Get the full request path.
     *
     * @return The full request path.
     */
    public String getFullRequest() {
        return context.request().path();
    }

    /**
     * Get a parameter from the request.
     *
     * @param name         The name of the parameter.
     * @param defaultValue The default value of the parameter.
     * @return The value of the parameter.
     */
    public String getParam(String name, String defaultValue) {
        String value = context.request().getParam(name);
        if (value == null) {
            value = defaultValue;
        }
        return value;
    }

    /**
     * Check whether the request is empty.
     *
     * @return True if the request is empty, false otherwise.
     */
    public boolean isEmpty() {
        return requestString.isEmpty();
    }

    /**
     * Check whether the request contains an artifact code.
     *
     * @return True if the request contains an artifact code, false otherwise.
     */
    public boolean hasArtifactCode() {
        return requestString.matches("RA[A-Za-z0-9\\-_]{43}");
    }

    /**
     * Get the artifact code from the request, if present.
     *
     * @return The artifact code, or null if not present.
     */
    public String getArtifactCode() {
        if (hasArtifactCode()) {
            return requestString;
        }
        return null;
    }

}
