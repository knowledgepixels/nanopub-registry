package com.knowledgepixels.registry;

import com.knowledgepixels.registry.utils.FakeEnv;
import com.knowledgepixels.registry.utils.TestUtils;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.ext.web.Router;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a client can make the server hold: the body of a POST, which used to be kept in memory
 * whole, whatever its size, and a connection, which used to stay open for as long as the
 * client liked. Both over real connections on the loopback, written to byte by byte where it
 * matters what has been sent when.
 */
@Timeout(60)
class MainVerticleRequestLimitsTest {

    private static final int LIMIT = 10_000;

    private static Vertx vertx;
    private static HttpServer server;
    private static final List<Buffer> bodies = new CopyOnWriteArrayList<>();

    private final FakeEnv fakeEnv = TestUtils.setupFakeEnv();

    @BeforeAll
    static void setUp() throws Exception {
        vertx = Vertx.vertx();
        Router router = Router.router(vertx);
        Routes.registerSecurityHeaders(router);
        router.route(HttpMethod.POST, "/*").handler(c -> MainVerticle.readBody(c, LIMIT, body -> {
            bodies.add(body);
            c.response().setStatusCode(201).end("read " + body.length() + "\n");
        }));
        // An answer that takes longer than the idle timeout below, with bytes moving all the
        // time: a slow download.
        router.route(HttpMethod.GET, "/slow").handler(c -> {
            c.response().setChunked(true);
            int[] sent = {0};
            vertx.setPeriodic(250, id -> {
                if (++sent[0] > 12) {
                    vertx.cancelTimer(id);
                    c.response().end("done\n");
                } else {
                    c.response().write("piece " + sent[0] + "\n");
                }
            });
        });
        fakeEnvFor("REGISTRY_HTTP_IDLE_TIMEOUT", "1");
        try {
            server = vertx.createHttpServer(MainVerticle.serverOptions()).requestHandler(router)
                    .listen(0).toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        } finally {
            TestUtils.setupFakeEnv().reset();
        }
    }

    private static void fakeEnvFor(String name, String value) {
        TestUtils.setupFakeEnv().addVariable(name, value).build();
    }

    @AfterAll
    static void tearDown() throws Exception {
        server.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    @AfterEach
    void reset() {
        bodies.clear();
        fakeEnv.reset();
    }

    private static Socket connect() throws IOException {
        Socket socket = new Socket(InetAddress.getLoopbackAddress(), server.actualPort());
        socket.setSoTimeout(20_000);
        return socket;
    }

    private static void send(Socket socket, String text) throws IOException {
        OutputStream out = socket.getOutputStream();
        out.write(text.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    /**
     * Reads an answer up to the end of its headers, and the body as far as it has arrived
     * with them.
     */
    private static String readHead(Socket socket) throws IOException {
        InputStream in = socket.getInputStream();
        ByteArrayOutputStream read = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            read.write(b);
            if (read.toString(StandardCharsets.ISO_8859_1).contains("\r\n\r\n")) {
                break;
            }
        }
        return read.toString(StandardCharsets.ISO_8859_1);
    }

    /**
     * Reads until the server closes the connection, and gives what came. A connection the
     * server has closed with bytes of the client unread shows as a reset, which is a close as
     * well.
     */
    private static String readToClose(Socket socket) throws IOException {
        ByteArrayOutputStream read = new ByteArrayOutputStream();
        try {
            socket.getInputStream().transferTo(read);
        } catch (SocketException reset) {
            // closed
        }
        return read.toString(StandardCharsets.ISO_8859_1);
    }

    // --- the body of a POST -------------------------------------------------------

    @Test
    void aBodyWithinTheLimitIsHandedOn() throws Exception {
        try (Socket socket = connect()) {
            String body = "x".repeat(LIMIT);
            send(socket, "POST / HTTP/1.1\r\nHost: localhost\r\nContent-Length: " + LIMIT + "\r\n\r\n" + body);

            assertTrue(readHead(socket).startsWith("HTTP/1.1 201 "));
            assertEquals(1, bodies.size());
            assertEquals(body, bodies.getFirst().toString());
        }
    }

    /**
     * The length a request declares is enough to refuse it: the answer is there before any
     * of the body has been sent.
     */
    @Test
    void aBodyDeclaredLargerThanTheLimitIsRefusedBeforeItIsRead() throws Exception {
        try (Socket socket = connect()) {
            send(socket, "POST / HTTP/1.1\r\nHost: localhost\r\nContent-Length: " + (LIMIT + 1) + "\r\n\r\n");

            String head = readHead(socket);
            assertTrue(head.startsWith("HTTP/1.1 413 "), head);
            assertTrue(head.toLowerCase().contains("connection: close"), head);
            assertTrue(head.toLowerCase().contains("x-content-type-options: nosniff"), head);

            // A client that sends its body all the same still gets to the end of it, and the
            // connection is closed then.
            send(socket, "x".repeat(LIMIT + 1));
            assertTrue(readToClose(socket).contains("larger than the " + LIMIT + " bytes"));
            assertTrue(bodies.isEmpty(), "nothing is handed on");
        }
    }

    /**
     * A body sent in chunks declares no length. It is refused once more than the limit has
     * arrived, while the client is still sending.
     */
    @Test
    void aChunkedBodyIsRefusedOnceItIsLargerThanTheLimit() throws Exception {
        try (Socket socket = connect()) {
            send(socket, "POST / HTTP/1.1\r\nHost: localhost\r\nTransfer-Encoding: chunked\r\n\r\n");
            String chunk = Integer.toHexString(1000) + "\r\n" + "x".repeat(1000) + "\r\n";
            for (int i = 0; i < 11; i++) {
                send(socket, chunk);
            }

            // The body has not ended: the answer does not wait for that.
            assertTrue(readHead(socket).startsWith("HTTP/1.1 413 "));
            assertTrue(bodies.isEmpty(), "nothing is handed on");

            send(socket, "0\r\n\r\n");
            readToClose(socket);
        }
    }

    /**
     * A client that goes on sending after it has been refused is not read for good: after as
     * many bytes again as the limit, the connection is closed.
     */
    @Test
    void aRefusedBodyThatGoesOnIsCutOff() throws Exception {
        try (Socket socket = connect()) {
            send(socket, "POST / HTTP/1.1\r\nHost: localhost\r\nTransfer-Encoding: chunked\r\n\r\n");
            String chunk = Integer.toHexString(1000) + "\r\n" + "x".repeat(1000) + "\r\n";
            boolean closed = false;
            try {
                // Far more than the server takes; the write fails once it has closed.
                for (int i = 0; i < 20_000 && !closed; i++) {
                    send(socket, chunk);
                }
            } catch (IOException ex) {
                closed = true;
            }
            assertTrue(closed, "the server stopped reading");
            assertTrue(bodies.isEmpty(), "nothing is handed on");
        }
    }

    @Test
    void theLimitIsFiveMegabytesUnlessSet() {
        assertEquals(5_000_000, MainVerticle.maxPostBytes());
        assertTrue(MainVerticle.maxPostBytes() > 2L * RegistryDB.MAX_NANOPUB_BYTES, "well above the largest nanopub");

        fakeEnv.addVariable("REGISTRY_MAX_POST_BYTES", "1234").build();
        assertEquals(1234, MainVerticle.maxPostBytes());
    }

    // --- connections ----------------------------------------------------------------

    /**
     * A client that opens a connection and sends nothing, or a part of a request and no more,
     * is not kept: before, it held the connection for as long as it liked.
     */
    @Test
    void aConnectionOnWhichNothingMovesIsClosed() throws Exception {
        try (Socket silent = connect(); Socket halfARequest = connect()) {
            send(halfARequest, "POST / HTTP/1.1\r\nHost: localhost\r\nContent-Length: 100\r\n\r\nxxx");
            long start = System.currentTimeMillis();

            assertEquals("", readToClose(silent));
            assertEquals("", readToClose(halfARequest));

            long waited = System.currentTimeMillis() - start;
            assertTrue(waited >= 500 && waited < 10_000, "closed after the idle timeout of 1 s: " + waited + " ms");
        }
    }

    /**
     * The timeout is on how long nothing moves, and not on how long an answer takes: a
     * download that takes three times the timeout, with a piece every quarter of a second,
     * arrives whole.
     */
    @Test
    void aSlowDownloadOnWhichBytesMoveIsNotCutOff() throws Exception {
        try (Socket socket = connect()) {
            long start = System.currentTimeMillis();
            send(socket, "GET /slow HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n");

            String answer = readToClose(socket);

            assertTrue(System.currentTimeMillis() - start >= 2500, "longer than the idle timeout of 1 s");
            assertTrue(answer.startsWith("HTTP/1.1 200 "), answer);
            assertTrue(answer.contains("piece 12"), answer);
            assertTrue(answer.contains("done"), answer);
        }
    }

    @Test
    void theIdleTimeoutIsFifteenMinutesUnlessSet() {
        assertEquals(900, MainVerticle.idleTimeoutSeconds());
        assertEquals(900, MainVerticle.serverOptions().getIdleTimeout());
        assertEquals(TimeUnit.SECONDS, MainVerticle.serverOptions().getIdleTimeoutUnit());

        fakeEnv.addVariable("REGISTRY_HTTP_IDLE_TIMEOUT", "30").build();
        assertEquals(30, MainVerticle.serverOptions().getIdleTimeout());

        // No limit, as Vert.x has it by default.
        fakeEnv.addVariable("REGISTRY_HTTP_IDLE_TIMEOUT", "0").build();
        assertEquals(0, MainVerticle.serverOptions().getIdleTimeout());
        assertFalse(MainVerticle.idleTimeoutSeconds() < 0);
    }

}
