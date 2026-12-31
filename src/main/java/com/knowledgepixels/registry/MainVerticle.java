package com.knowledgepixels.registry;

import com.knowledgepixels.registry.store.MongoRegistryStore;
import com.knowledgepixels.registry.store.RegistryStores;
import com.knowledgepixels.registry.store.SparqlRegistryStore;
import com.mongodb.client.ClientSession;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import io.vertx.core.AbstractVerticle;
import io.vertx.core.Handler;
import io.vertx.core.Promise;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import io.vertx.micrometer.PrometheusScrapingHandler;
import io.vertx.micrometer.backends.BackendRegistries;
import net.trustyuri.TrustyUriUtils;
import org.eclipse.rdf4j.rio.RDFFormat;
import org.eclipse.rdf4j.rio.Rio;
import org.nanopub.MalformedNanopubException;
import org.nanopub.Nanopub;
import org.nanopub.NanopubImpl;
import org.nanopub.extra.server.NanopubServerUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.knowledgepixels.registry.RegistryDB.has;

public class MainVerticle extends AbstractVerticle {

    private static final Logger logger = LoggerFactory.getLogger(MainVerticle.class);

    /**
     * The folder of registry files this directory serves, if it serves one.
     */
    private volatile StoreFolder storeFolder;
    private volatile StoreCopies storeCopies;

    @Override
    public void start(Promise<Void> startPromise) {
        HttpServer server = vertx.createHttpServer(serverOptions());
        Router router = Router.router(vertx);
        server.requestHandler(router);

        server.listen(9292).onComplete(ar -> {
            if (ar.succeeded()) {
                logger.info("HTTP server started and listening on port 9292");
                // This has to be answered, or the deployment never completes: Vert.x 5's
                // launcher gives a verticle a deployment timeout (120s by default) and shuts
                // the JVM down once it expires, which under a restart policy is a loop that
                // no trust-state cycle is ever given the time to finish. Vert.x 4's launcher
                // did not time a deployment out, which is why a pending promise went unnoticed.
                //
                // The database initialization below deliberately does not gate this: it takes
                // minutes to hours on a fresh registry, and the server is meant to serve its
                // status pages meanwhile (that is what ServerStatus.launching is for).
                startPromise.complete();
            } else {
                logger.error("Failed to start HTTP server on port 9292", ar.cause());
                startPromise.fail(ar.cause());
            }
        });

        // A directory of stores serves the read API once per store, under /r/<name>/, and at
        // the root only its own info and single nanopubs. Any other registry serves it at the
        // root.
        boolean directory = ReadOnlyMode.isDirectory();
        if (directory) {
            Routes.registerDirectory(router);
        } else {
            Routes.registerRegistry(router);
        }

        // Metrics
        final var metricsHttpServer = vertx.createHttpServer();
        final var metricsRouter = Router.router(vertx);
        metricsHttpServer.requestHandler(metricsRouter).listen(9293).onComplete(ar -> {
            if (ar.succeeded()) {
                logger.info("Metrics HTTP server started and listening on port 9293");
            } else {
                logger.error("Failed to start metrics HTTP server on port 9293", ar.cause());
            }
        });

        final var metricsRegistry = (PrometheusMeterRegistry) BackendRegistries.getDefaultNow();
        if (metricsRegistry == null) {
            logger.warn("PrometheusMeterRegistry not available (metrics will not be exposed)");
        } else {
            logger.debug("PrometheusMeterRegistry retrieved for metrics exposure");
        }
        final var collector = new MetricsCollector(metricsRegistry, directory);
        metricsRouter.route("/metrics").handler(PrometheusScrapingHandler.create(metricsRegistry));

        final long maxPostBytes = maxPostBytes();
        Handler<RoutingContext> postHandler = c -> {
            logger.info("Received POST {}", c.request().path());
            if (ReadOnlyMode.isEnabled()) {
                respondReadOnly(c);
                return;
            }
            if (!RegistryStores.get().isReady()) {
                // Before the body is read: there is no database yet to put it in.
                Routes.notReady(c);
                return;
            }
            readBody(c, maxPostBytes, bh -> {
                String contentType = c.request().getHeader("Content-Type");
                int bodySize = bh.length();
                logger.debug("POST content-type={} body-size={} for {}", contentType, bodySize, c.request().remoteAddress());

                AtomicReference<String> npUri = new AtomicReference<>();
                vertx.<Void>executeBlocking(() -> {
                    Nanopub np;
                    try {
                        np = new NanopubImpl(bh.toString(), Rio.getParserFormatForMIMEType(contentType).orElse(RDFFormat.TRIG));
                    } catch (MalformedNanopubException ex) {
                        logger.warn("Malformed nanopub received on {}: {}", c.request().path(), ex.getMessage(), ex);
                        throw new NanopubRejectedException(NanopubRejectedException.BAD_REQUEST,
                                "body is not a well-formed nanopublication: " + ex.getMessage());
                    } catch (Exception ex) {
                        logger.warn("Failed to parse nanopub on {}: {}", c.request().path(), ex.getMessage(), ex);
                        throw new NanopubRejectedException(NanopubRejectedException.BAD_REQUEST,
                                "body could not be read as "
                                        + (contentType == null ? "RDF" : contentType) + ": " + ex.getMessage());
                    }
                    npUri.set(np.getUri().stringValue());
                    try (ClientSession s = RegistryDB.getClient().startSession()) {
                        String ac = TrustyUriUtils.getArtifactCode(np.getUri().toString());
                        if (has(s, Collection.NANOPUBS.toString(), ac)) {
                            logger.info("POST: known nanopub {}", ac);
                        } else {
                            logger.info("POST: new nanopub {}", ac);

                            // Check if this nanopub's types are covered by this registry
                            if (!CoverageFilter.isCovered(s, np)) {
                                throw new NanopubRejectedException(NanopubRejectedException.FORBIDDEN,
                                        Utils.getInvalidatedNanopubIds(np).isEmpty()
                                                ? "none of its types are covered by this registry"
                                                : "none of its types are covered by this registry, and this registry holds no nanopublication "
                                                + "of the same key that it invalidates");
                            }

                            // Protected nanopubs are only accepted on local/private instances:
                            if (!Utils.isLocalInstance() && NanopubServerUtils.isProtectedNanopub(np)) {
                                throw new NanopubRejectedException(NanopubRejectedException.FORBIDDEN,
                                        "it is protected and cannot be published to this registry");
                            }

                            // The artifact code has to verify against the content. A valid
                            // signature does not cover this, as it is computed with the artifact
                            // code normalized out (see RegistryDB.hasValidTrustyArtifactCode).
                            if (!RegistryDB.hasValidTrustyArtifactCode(np)) {
                                throw new NanopubRejectedException(NanopubRejectedException.UNPROCESSABLE_CONTENT,
                                        "artifact code does not verify against the content");
                            }

                            // Verify signature once, pass through to avoid redundant verification:
                            String pubkey = RegistryDB.getPubkey(np);
                            if (pubkey == null) {
                                throw new NanopubRejectedException(NanopubRejectedException.UNPROCESSABLE_CONTENT,
                                        "no valid public key / signature found");
                            }

                            // Check agent/quota restrictions
                            PublishPolicy.check(s, np, Utils.getHash(pubkey));

                            // Noted before storing, since the trigger only fires on nanopubs
                            // this registry does not have yet:
                            TrustUpdateTrigger.noteIncoming(s, np);

                            // Load to nanopub store. This reports the reason it refused,
                            // which the publisher cannot get out of our log:
                            RegistryDB.loadNanopubOrReject(s, np, pubkey, null);
                            // Load to lists, if applicable:
                            NanopubLoader.simpleLoad(s, np, pubkey);
                        }
                    }
                    return null;
                }).onComplete(ar -> {
                    if (ar.succeeded()) {
                        c.response().setStatusCode(201).end();
                        logger.info("POST {} processed successfully (201)", c.request().path());
                    } else {
                        Throwable cause = ar.cause();
                        logger.warn("POST {} processing failed: {}", c.request().path(), cause == null ? "unknown error" : cause.getMessage(), cause);
                        respondRejected(c, cause, npUri.get());
                    }
                });
            });
        };
        if (!directory) {
            router.route(HttpMethod.POST, "/").handler(postHandler);
            router.route(HttpMethod.POST, "/np/").handler(postHandler);
        }

        // INIT
        vertx.executeBlocking(() -> {
            CoverageFilter.init();
            AgentFilter.init();
            if (ReadOnlyMode.isDirectory()) {
                // Several static registry files, each behind a SPARQL endpoint of its own.
                java.util.Map<String, com.knowledgepixels.registry.store.RegistryStore> stores = new java.util.LinkedHashMap<>();
                ReadOnlyMode.storeUrls().forEach((name, url) -> {
                    logger.info("Read-only mode: serving store {} from {}", name, url);
                    stores.put(name, SparqlRegistryStore.forEndpoint(url));
                });
                RegistryStores.setNamed(stores);
                java.util.List<java.nio.file.Path> storeDirs = new java.util.ArrayList<>(StoreFolder.configuredDirs());
                java.nio.file.Path copyDir = StoreCopies.configuredCopyDir();
                if (copyDir != null) {
                    try {
                        java.nio.file.Files.createDirectories(copyDir);
                    } catch (java.io.IOException ex) {
                        // Left out, as a folder that cannot be read would keep the others from being served.
                        logger.error("The folder for copies {} cannot be created ({}); neither serving nor making copies", copyDir, ex.toString());
                        storeDirs.remove(copyDir);
                        copyDir = null;
                    }
                }
                if (storeDirs.isEmpty()) {
                    StoreIndex.buildMissing();
                } else {
                    // The registry files in a folder, each served by a rete process of its own
                    // that is started and stopped here as the files come and go.
                    logger.info("Read-only mode: serving the registry files in {}", storeDirs);
                    StoreFolder.ReteLauncher launcher = new StoreFolder.ReteLauncher();
                    storeFolder = new StoreFolder(storeDirs, launcher, stores);
                    storeFolder.scan();
                    java.util.List<String> sources = StoreCopies.configuredSources();
                    if (!sources.isEmpty() && copyDir == null) {
                        logger.warn("{} is set, but there is no folder for copies ({}): not copying from other directories", StoreCopies.SOURCES_ENV, StoreCopies.COPY_DIR_ENV);
                    } else if (!sources.isEmpty()) {
                        // The files of other directories, copied into a folder of this one.
                        logger.info("Read-only mode: copying the registry files of {} into {}", sources, copyDir);
                        storeCopies = new StoreCopies(sources, copyDir, storeFolder, launcher, StoreCopies.budgetBytes(), StoreCopies.minFreeBytes());
                        storeCopies.start(StoreCopies.intervalMs());
                    }
                }
            } else if (ReadOnlyMode.isEnabled()) {
                // A static registry file behind a SPARQL endpoint: nothing to initialize, no
                // tasks to run. Task is never referenced on this path, so it is not even loaded.
                logger.info("Read-only mode: serving from {}", ReadOnlyMode.sparqlUrl());
                RegistryStores.set(SparqlRegistryStore.forEndpoint(ReadOnlyMode.sparqlUrl()));
            } else {
                logger.info("Starting DB initialization...");
                // On the thread that goes on to run the tasks, and not on this worker: if
                // the database is away, the initialization keeps trying for as long as it
                // takes.
                new Thread(() -> {
                    RegistryDB.initUntilDone();
                    RegistryStores.set(new MongoRegistryStore());
                    logger.info("DB initialization finished");
                    Task.runTasks();
                }).start();
                return Boolean.TRUE;
            }

            return null;
        }).onComplete(res -> {
            if (res.failed()) {
                logger.error("Initialization failed: {}", res.cause().getMessage(), res.cause());
            } else if (res.result() == null) {
                // With a database, this is said once the database is there.
                logger.info("DB initialization finished");
            }
        });

        // Periodic metrics update
        vertx.setPeriodic(1000, id -> collector.updateMetrics());

        if (directory) {
            // A store whose endpoint was not up yet when its index was to be built gets it
            // once it is; until then it is asked for every nanopub.
            vertx.setPeriodic(StoreFolder.configuredDirs().isEmpty() ? 60_000 : StoreFolder.scanIntervalMs(), id -> vertx.executeBlocking(() -> {
                StoreFolder folder = storeFolder;
                if (folder == null) {
                    StoreIndex.buildMissing();
                } else {
                    folder.scan();
                }
                return null;
            }));
        }

        // SHUTDOWN
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                logger.info("Gracefully shutting down...");
                if (storeCopies != null) {
                    storeCopies.close();
                }
                if (storeFolder != null) {
                    storeFolder.close();
                }
                RegistryStores.closeAll();
                vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
                logger.info("Graceful shutdown completed");
            } catch (Exception ex) {
                logger.error("Graceful shutdown failed", ex);
            }
        }));

        logger.info("Route registration completed");

    }

    /**
     * The seconds a connection may stay open without a byte moving in either direction, before
     * it is closed: REGISTRY_HTTP_IDLE_TIMEOUT, 15 minutes by default; 0 for no limit. Without
     * one, a client that opens connections and sends nothing holds them for good.
     * <p>
     * Not a limit on how long a request or a download takes, only on how long nothing moves,
     * which includes the time a request waits for its store before the first byte of the
     * answer. A store may be silent for five minutes before a query is given up
     * ({@code SparqlRegistryStore.SILENT_ENDPOINT_MS}), and a page waits a minute for a client
     * that has stopped reading ({@link Page#CLIENT_STALLED_MS}): the default is three times
     * the longer of these. The file of a store is sent in pieces of 1 MB (Vert.x), and a
     * piece counts as moved when it has been sent in full, so the default cuts off a download
     * slower than about 1.2 kB/s.
     */
    static int idleTimeoutSeconds() {
        return Math.max(0, Integer.parseInt(Utils.getEnv("REGISTRY_HTTP_IDLE_TIMEOUT", "900")));
    }

    /**
     * The options of the HTTP server that serves the registry.
     */
    static HttpServerOptions serverOptions() {
        return new HttpServerOptions().setIdleTimeout(idleTimeoutSeconds()).setIdleTimeoutUnit(TimeUnit.SECONDS);
    }

    /**
     * The largest body of a POST that is read, in bytes: REGISTRY_MAX_POST_BYTES, 5 MB by
     * default. A nanopublication is at most {@link RegistryDB#MAX_NANOPUB_BYTES} as it is
     * stored; the default leaves room for the formats that take more bytes for the same
     * content (TriX, JSON-LD, N-Quads, TriG without prefixes).
     */
    static long maxPostBytes() {
        return Long.parseLong(Utils.getEnv("REGISTRY_MAX_POST_BYTES", "5000000"));
    }

    /**
     * Reads the body of a request and hands it on once it is complete, unless it is larger
     * than a limit: then the request is answered with {@code 413} and nothing is handed on.
     * A body that declares its length is refused before any of it is read, and one that does
     * not, as soon as more than the limit has arrived. No more than the limit is ever kept
     * in memory; before this, a body was kept whole, whatever its size.
     * <p>
     * What still arrives of a refused body is read and dropped, as most clients only read the
     * answer after they have sent all of the body, and get a broken connection instead of the
     * answer if it is closed on them. That goes on for as many bytes again as the limit, after
     * which the connection is closed.
     *
     * @param c        the request
     * @param maxBytes the largest body that is read, in bytes
     * @param handler  what the body is handed on to
     */
    static void readBody(RoutingContext c, long maxBytes, Handler<Buffer> handler) {
        HttpServerRequest request = c.request();
        Buffer body = Buffer.buffer();
        // Only touched on the event loop, which calls the handlers of a request one at a time.
        long[] arrived = {0};
        boolean[] refused = {false};
        long declared = -1;
        try {
            String contentLength = request.getHeader("Content-Length");
            declared = contentLength == null ? -1 : Long.parseLong(contentLength.trim());
        } catch (NumberFormatException ex) {
            // Not a length: the body is measured as it arrives.
        }
        if (declared > maxBytes) {
            refused[0] = true;
            respondBodyTooLarge(c, maxBytes);
        }
        request.handler(chunk -> {
            arrived[0] += chunk.length();
            if (refused[0]) {
                if (arrived[0] > 2 * maxBytes) {
                    request.connection().close();
                }
            } else if (arrived[0] > maxBytes) {
                refused[0] = true;
                respondBodyTooLarge(c, maxBytes);
            } else {
                body.appendBuffer(chunk);
            }
        });
        request.endHandler(v -> {
            if (refused[0]) {
                // As announced with the answer.
                request.connection().close();
            } else {
                handler.handle(body);
            }
        });
    }

    /**
     * Answers a request whose body is larger than this registry reads.
     */
    static void respondBodyTooLarge(RoutingContext c, long maxBytes) {
        logger.warn("Refusing {} {} from {}: body larger than {} bytes",
                c.request().method(), c.request().path(), c.request().remoteAddress(), maxBytes);
        c.response().setStatusCode(413)
                .putHeader("Content-Type", "text/plain; charset=utf-8")
                .putHeader("Connection", "close")
                .end("Request rejected: its body is larger than the " + maxBytes + " bytes this registry reads for a nanopublication.\n");
    }

    /**
     * Answers a POST on a read-only registry: {@code 405}, which a publishing client takes
     * as "this registry does not publish, try the next one" (nanopub-java moves on to the
     * next registry on 405), with the reason in the body.
     */
    static void respondReadOnly(RoutingContext c) {
        c.response().setStatusCode(405)
                .putHeader("Allow", "GET, HEAD")
                .putHeader("Content-Type", "text/plain; charset=utf-8")
                .end("This registry is read-only (a static snapshot) and does not accept nanopublications; publish to another registry.\n");
    }

    /**
     * Answers a refused POST with the reason in the <em>body</em>, and a status saying what kind
     * of refusal it is (see {@link NanopubRejectedException}).
     * <p>
     * The reason phrase is kept as a summary for HTTP/1.1 clients that show it, but it cannot be
     * the only copy: HTTP/2 has no reason phrases, so anything in front of this registry speaking
     * h2 to the client would drop it and leave the publisher with a bare status.
     */
    static void respondRejected(RoutingContext c, Throwable cause, String nanopubUri) {
        int statusCode = 400;
        String reason = "unknown error";
        long retryAfterSeconds = 0;
        if (cause instanceof NanopubRejectedException rejected) {
            statusCode = rejected.getStatusCode();
            reason = rejected.getMessage();
            retryAfterSeconds = rejected.getRetryAfterSeconds();
        } else if (cause != null && cause.getMessage() != null) {
            reason = cause.getMessage();
        }
        String detail = nanopubUri == null
                ? "Nanopub rejected: " + reason
                : "Nanopub " + nanopubUri + " rejected: " + reason;
        c.response().setStatusCode(statusCode)
                .setStatusMessage(toReasonPhrase(detail))
                .putHeader("Content-Type", "text/plain; charset=utf-8");
        if (retryAfterSeconds > 0) {
            // Without this a 429 leaves the client to guess, and nanopub-java backs off on its
            // own schedule rather than on the one the window actually runs to.
            c.response().putHeader("Retry-After", String.valueOf(retryAfterSeconds));
        }
        c.response().end(detail + "\n");
    }

    /**
     * Makes a message safe and sensible to put on the status line: no control characters (a stray
     * CR or LF would split the response, and a parser error quotes the offending input), and short
     * enough not to strain a client's header limits. The body carries the message in full.
     */
    static String toReasonPhrase(String message) {
        String phrase = message.replaceAll("[\\p{Cntrl}]", " ").replaceAll("\\s+", " ").trim();
        return phrase.length() > 200 ? phrase.substring(0, 197) + "..." : phrase;
    }

}
