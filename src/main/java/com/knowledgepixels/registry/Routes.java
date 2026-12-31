package com.knowledgepixels.registry;

import com.knowledgepixels.registry.store.RegistryReader;
import com.knowledgepixels.registry.store.RegistryStore;
import com.knowledgepixels.registry.store.RegistryStores;
import io.vertx.core.Handler;
import io.vertx.core.MultiMap;
import io.vertx.core.Vertx;
import io.vertx.core.WorkerExecutor;
import io.vertx.core.http.HttpMethod;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

/**
 * The routes of the read API. A registry serves it at the root. A directory of stores (see
 * {@link ReadOnlyMode}) serves it once per store, under {@code /r/<name>/}, and at the root
 * only what {@link DirectoryPage} answers. The file of a store is served by
 * {@link StoreFilePage}.
 * <p>
 * A read request waits for its store, so it is not served on the event loop, which is the one
 * thread that takes in every request: while that thread waits, nothing is answered. On
 * 23 December 2026 full listings of a large store, of minutes each, kept a directory from
 * answering anything for half an hour. Read requests are served by threads of their own
 * instead, and {@link ReadLoad} keeps one store, or the listings of a registry, from holding
 * all of them.
 */
public final class Routes {

    private Routes() {
    }

    private static final Logger logger = LoggerFactory.getLogger(Routes.class);

    /**
     * How long a thread may serve one request before Vert.x warns that it is blocked. A full
     * listing of a large store takes minutes, and is no fault.
     */
    private static final long MAX_SERVE_MINUTES = 60;

    private static final String THREAD_NAME = "registry-read";

    private static volatile ReadLoad load = new ReadLoad(0, 0);

    private static Vertx executorOf;
    private static WorkerExecutor executor;

    /**
     * The read requests that are being served, and the limits on them.
     */
    static ReadLoad load() {
        return load;
    }

    /**
     * What a page of this registry may load: its stylesheet, and nothing else. No script runs
     * on a page, whatever markup got into it, no form is sent and no base URL is set. The
     * pages have no scripts, images or inline styles of their own.
     */
    static final String CONTENT_SECURITY_POLICY = "default-src 'none'; style-src 'self'; base-uri 'none'; form-action 'none'";

    /**
     * Has every answer carry the headers that keep a browser from running what is not a page
     * of this registry: none is taken for another type than the one it is sent as, and the
     * HTML ones come with {@link #CONTENT_SECURITY_POLICY}. Every answer also names its status
     * headers for pages of other origins ({@link #exposeStatusHeaders}). Registered before any
     * other route, and for all methods.
     */
    static void registerSecurityHeaders(Router router) {
        router.route().handler(c -> {
            c.response().putHeader("X-Content-Type-Options", "nosniff");
            // Decided when the headers are sent, as only then the type is known. Only for
            // HTML: on other types the policy does nothing but get in the way of a browser's
            // own viewers.
            c.addHeadersEndHandler(v -> {
                String contentType = c.response().headers().get("Content-Type");
                if (contentType != null && contentType.toLowerCase().startsWith(Utils.TYPE_HTML)) {
                    c.response().putHeader("Content-Security-Policy", CONTENT_SECURITY_POLICY);
                }
                exposeStatusHeaders(c.response().headers());
            });
            c.next();
        });
    }

    /**
     * The start of the name of every header in which a registry reports about itself.
     */
    static final String STATUS_HEADER_PREFIX = "Nanopub-Registry-";

    private static final String EXPOSE_HEADERS = "Access-Control-Expose-Headers";

    /**
     * Names the status headers of an answer in {@code Access-Control-Expose-Headers}. A
     * browser lets a page of another origin read a response header only if it is named
     * there, so without this a client that runs in a browser cannot see the status of the
     * registry it talks to. Names that are listed already are kept.
     *
     * @param headers the headers of the answer, as they are about to be sent
     */
    static void exposeStatusHeaders(MultiMap headers) {
        Set<String> exposed = new LinkedHashSet<>();
        for (String listed : headers.getAll(EXPOSE_HEADERS)) {
            for (String name : listed.split(",")) {
                if (!name.isBlank()) {
                    exposed.add(name.trim());
                }
            }
        }
        // In the order of their names, so that the list is the same on every answer.
        Set<String> status = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (String name : headers.names()) {
            if (name.regionMatches(true, 0, STATUS_HEADER_PREFIX, 0, STATUS_HEADER_PREFIX.length())) {
                status.add(name);
            }
        }
        exposed.addAll(status);
        if (!exposed.isEmpty()) {
            headers.set(EXPOSE_HEADERS, String.join(", ", exposed));
        }
    }

    /**
     * Registers the read API of a registry at the root.
     */
    static void registerRegistry(Router router) {
        registerSecurityHeaders(router);
        load = ReadLoad.fromEnvironment(false);
        register(router, "");
    }

    /**
     * Registers the read API of a registry under a prefix: empty for a registry at the root,
     * {@code /r/:store} for the stores of a directory.
     */
    private static void register(Router router, String prefix) {
        router.route(HttpMethod.GET, prefix + "/agent*").handler(inStore(c -> isAgentListing(c.request().path()), ListPage::show));
        router.route(HttpMethod.GET, prefix + "/nanopubs*").handler(inStore(true, ListPage::show));
        router.route(HttpMethod.GET, prefix + "/list*").handler(inStore(true, ListPage::show));
        router.route(HttpMethod.GET, prefix + "/pubkeys*").handler(inStore(true, ListPage::show));
        router.route(HttpMethod.GET, prefix + "/np/").handler(inStore(false, Routes::toMainPage));
        router.route(HttpMethod.GET, prefix + "/np/*").handler(inStore(false, NanopubPage::show));
        router.route(HttpMethod.GET, prefix + "/get/").handler(inStore(false, Routes::toMainPage));
        router.route(HttpMethod.GET, prefix + "/get/*").handler(inStore(false, c -> NanopubPage.show(c, true)));
        // Counted as listings: each of these pages reads a whole collection.
        router.route(HttpMethod.GET, prefix + "/debug/*").handler(inStore(true, c -> {
            if (ReadOnlyMode.isEnabled()) {
                // nothing to debug: no tasks, no peers, no trust computation
                c.response().setStatusCode(404).end();
                return;
            }
            DebugPage.show(c);
        }));
        router.route(HttpMethod.GET, prefix + "/trust-state*").handler(inStore(false, TrustStatePage::show));
        router.route(HttpMethod.GET, prefix + "/style.css").handler(inStore(false, c -> ResourcePage.show(c, "style.css", "text/css")));
        router.route(HttpMethod.GET, prefix + "/*").handler(inStore(false, MainPage::show));
        router.route(HttpMethod.HEAD, prefix + "/*").handler(inStore(false, MainPage::show));
    }

    /**
     * Registers what a directory of stores serves: the read API of each store under
     * {@code /r/<name>/}, and at the root its info, single nanopubs and the stylesheet. A
     * POST anywhere is answered as on any read-only registry, and anything else is not found.
     */
    static void registerDirectory(Router router) {
        registerSecurityHeaders(router);
        // The file of a store, before the routes of the stores: a name with a dot in it is
        // no store's.
        router.routeWithRegex(HttpMethod.GET, StoreFilePage.ROUTE).handler(StoreFilePage::show);
        router.routeWithRegex(HttpMethod.HEAD, StoreFilePage.ROUTE).handler(StoreFilePage::show);
        router.routeWithRegex(HttpMethod.OPTIONS, StoreFilePage.ROUTE).handler(StoreFilePage::preflight);
        load = ReadLoad.fromEnvironment(true);
        register(router, "/r/:store");
        // A store's URL ends in a slash, as a registry's does: its pages link to each other
        // relative to it. Registered after the routes above, and only for the path without
        // the slash, which a route without a wildcard would match as well.
        router.route(HttpMethod.GET, "/r/:store").handler(c -> {
            if (c.request().path().endsWith("/")) {
                c.next();
            } else {
                c.response().putHeader("Location", c.request().path() + "/").setStatusCode(308).end();
            }
        });
        router.route(HttpMethod.POST, "/*").handler(MainVerticle::respondReadOnly);

        // These two ask the stores as well: which of them holds a nanopub, and what each says
        // about itself.
        router.route(HttpMethod.GET, "/np/*").handler(offEventLoop(DirectoryPage::lookup));
        router.route(HttpMethod.GET, "/style.css").handler(DirectoryPage::style);
        router.route(HttpMethod.GET, "/*").handler(offEventLoop(DirectoryPage::show));
        router.route(HttpMethod.HEAD, "/*").handler(offEventLoop(DirectoryPage::show));
    }

    private static void toMainPage(RoutingContext c) {
        c.response().putHeader("Location", RegistryStores.basePath(c) + "/").setStatusCode(307).end();
    }

    /**
     * Has a request that names a store of a directory served from that store: not found if
     * there is none of that name, unavailable if its endpoint does not answer or if the store
     * is serving as many requests as it may. A request that names none is for the one store of
     * a registry at the root.
     *
     * @param listing whether the request is for a listing, which a store serves fewer of at a
     *                time than it serves requests
     */
    private static Handler<RoutingContext> inStore(boolean listing, Handler<RoutingContext> handler) {
        return inStore(c -> listing, handler);
    }

    /**
     * As {@link #inStore(boolean, Handler)}, for a route that serves listings and other
     * requests alike.
     *
     * @param listing tells whether a request is for a listing
     */
    private static Handler<RoutingContext> inStore(Predicate<RoutingContext> listing, Handler<RoutingContext> handler) {
        return offEventLoop(c -> {
            logger.debug("Routing {} {}", c.request().method(), c.request().path());
            String name = c.pathParam("store");
            if (name != null && RegistryStores.named().get(name) == null) {
                DirectoryPage.notFound(c, "This directory has no store of that name.");
                return;
            }
            serve(c, name, listing.test(c), handler);
        });
    }

    /**
     * Whether a request to a path under {@code agent} is for a listing: the agents, or the
     * accounts of one. Looking up one agent ({@code agent}, in any format) is none: it reads
     * one entry, and clients ask for it as they do for a single nanopub.
     *
     * @param path the path of the request
     */
    static boolean isAgentListing(String path) {
        String last = path.substring(path.lastIndexOf('/') + 1);
        int dot = last.indexOf('.');
        return !"agent".equals(dot < 0 ? last : last.substring(0, dot));
    }

    /**
     * Serves a request from a store, counted as one of the requests the store is serving:
     * refused if those are as many as it may serve at a time.
     *
     * @param name the name of the store, or null for the one store of a registry at the root
     */
    static void serve(RoutingContext c, String name, boolean listing, Handler<RoutingContext> handler) {
        if (name == null && !RegistryStores.get().isReady()) {
            notReady(c);
            return;
        }
        ReadLoad load = Routes.load;
        String counted = name == null ? ReadLoad.ROOT : name;
        if (!load.enter(counted, listing)) {
            refuse(c, name, listing);
            return;
        }
        try {
            if (name != null) {
                RegistryStore store = RegistryStores.named().get(name);
                if (store == null) {
                    DirectoryPage.notFound(c, "This directory has no store of that name.");
                    return;
                }
                // Asked before the page is built: a page that finds its store gone answers
                // with an empty body and a status that says all is well.
                try (RegistryReader reader = store.reader()) {
                    reader.serverInfo();
                } catch (RuntimeException ex) {
                    logger.warn("Store {} does not answer: {}", name, ex.getMessage());
                    c.response().setStatusCode(503).putHeader("Content-Type", "text/plain; charset=utf-8")
                            .end("The store '" + name + "' is not available at the moment.\n");
                    return;
                }
                c.put(RegistryStores.CONTEXT_STORE, name);
            }
            handler.handle(c);
        } finally {
            load.leave(counted, listing);
        }
    }

    /**
     * Answers a request that came before the store of this registry could be read from: in
     * the moment between the start of the server and the database client being there.
     */
    static void notReady(RoutingContext c) {
        c.response().setStatusCode(503)
                .putHeader("Retry-After", String.valueOf(RETRY_AFTER_SECONDS))
                .putHeader("Content-Type", "text/plain; charset=utf-8")
                .end("This registry is starting up. Try again in a few seconds.\n");
    }

    /**
     * The seconds after which a client that was refused is asked to try again.
     */
    static final int RETRY_AFTER_SECONDS = 5;

    private static final AtomicLong refused = new AtomicLong();
    private static final AtomicLong refusalLogged = new AtomicLong();

    /**
     * Answers a request that its store cannot take now.
     *
     * @param name the name of the store, or null for the one store of a registry at the root
     */
    static void refuse(RoutingContext c, String name, boolean listing) {
        // One line every ten seconds at most: there is a refusal for every request while a
        // store is at its limit.
        long count = refused.incrementAndGet();
        long now = System.currentTimeMillis();
        long last = refusalLogged.get();
        if (now - last >= 10_000 && refusalLogged.compareAndSet(last, now)) {
            logger.warn("Refusing {} {}: {} is serving as many {} as it may at a time ({} refused since the start)",
                    c.request().method(), c.request().path(), name == null ? "the registry" : "store " + name,
                    listing ? "listings" : "requests", count);
        }
        c.response().setStatusCode(503)
                .putHeader("Retry-After", String.valueOf(RETRY_AFTER_SECONDS))
                .putHeader("Content-Type", "text/plain; charset=utf-8")
                .end((name == null ? "This registry" : "The store '" + name + "'") + " is serving as many "
                        + (listing ? "listings" : "requests") + " as it may at a time. Try again in a few seconds.\n");
    }

    /**
     * Has a request served by one of the threads for read requests, and not on the event loop.
     * The requests are served side by side, in no order.
     */
    static Handler<RoutingContext> offEventLoop(Handler<RoutingContext> handler) {
        return c -> executor(c.vertx()).executeBlocking(() -> {
            try {
                handler.handle(c);
            } catch (Page.ClientGone ex) {
                // Nobody to answer any more, and nothing to report but that.
                logger.info("Stopped serving {}: {}", c.request().path(), ex.getMessage());
            }
            return null;
        }, false).onFailure(c::fail);
    }

    private static synchronized WorkerExecutor executor(Vertx vertx) {
        if (executorOf != vertx) {
            int threads = ReadLoad.threads();
            logger.info("Serving read requests with {} threads; a store may serve {} requests and {} listings at a time (0: no limit)",
                    threads, load.maxRequests(), load.maxListings());
            executor = vertx.createSharedWorkerExecutor(THREAD_NAME, threads, MAX_SERVE_MINUTES, TimeUnit.MINUTES);
            executorOf = vertx;
        }
        return executor;
    }

}
