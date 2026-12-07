package com.knowledgepixels.registry;

import com.knowledgepixels.registry.store.RegistryReader;
import com.knowledgepixels.registry.store.RegistryStore;
import com.knowledgepixels.registry.store.RegistryStores;
import io.vertx.core.Handler;
import io.vertx.core.http.HttpMethod;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The routes of the read API. A registry serves it at the root. A directory of stores (see
 * {@link ReadOnlyMode}) serves it once per store, under {@code /r/<name>/}, and at the root
 * only what {@link DirectoryPage} answers. The file of a store is served by
 * {@link StoreFilePage}.
 */
public final class Routes {

    private Routes() {
    }

    private static final Logger logger = LoggerFactory.getLogger(Routes.class);

    /**
     * Registers the read API of a registry under a prefix: empty for a registry at the root,
     * {@code /r/:store} for the stores of a directory.
     */
    static void registerRegistry(Router router, String prefix) {
        router.route(HttpMethod.GET, prefix + "/agent*").handler(inStore(ListPage::show));
        router.route(HttpMethod.GET, prefix + "/nanopubs*").handler(inStore(ListPage::show));
        router.route(HttpMethod.GET, prefix + "/list*").handler(inStore(ListPage::show));
        router.route(HttpMethod.GET, prefix + "/pubkeys*").handler(inStore(ListPage::show));
        router.route(HttpMethod.GET, prefix + "/np/").handler(inStore(Routes::toMainPage));
        router.route(HttpMethod.GET, prefix + "/np/*").handler(inStore(NanopubPage::show));
        router.route(HttpMethod.GET, prefix + "/get/").handler(inStore(Routes::toMainPage));
        router.route(HttpMethod.GET, prefix + "/get/*").handler(inStore(c -> NanopubPage.show(c, true)));
        router.route(HttpMethod.GET, prefix + "/debug/*").handler(inStore(c -> {
            if (ReadOnlyMode.isEnabled()) {
                // nothing to debug: no tasks, no peers, no trust computation
                c.response().setStatusCode(404).end();
                return;
            }
            DebugPage.show(c);
        }));
        router.route(HttpMethod.GET, prefix + "/trust-state*").handler(inStore(TrustStatePage::show));
        router.route(HttpMethod.GET, prefix + "/style.css").handler(inStore(c -> ResourcePage.show(c, "style.css", "text/css")));
        router.route(HttpMethod.GET, prefix + "/*").handler(inStore(MainPage::show));
        router.route(HttpMethod.HEAD, prefix + "/*").handler(inStore(MainPage::show));
    }

    /**
     * Registers what a directory of stores serves: the read API of each store under
     * {@code /r/<name>/}, and at the root its info, single nanopubs and the stylesheet. A
     * POST anywhere is answered as on any read-only registry, and anything else is not found.
     */
    static void registerDirectory(Router router) {
        // The file of a store, before the routes of the stores: a name with a dot in it is
        // no store's.
        router.routeWithRegex(HttpMethod.GET, StoreFilePage.ROUTE).handler(StoreFilePage::show);
        router.routeWithRegex(HttpMethod.HEAD, StoreFilePage.ROUTE).handler(StoreFilePage::show);
        router.routeWithRegex(HttpMethod.OPTIONS, StoreFilePage.ROUTE).handler(StoreFilePage::preflight);
        registerRegistry(router, "/r/:store");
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

        router.route(HttpMethod.GET, "/np/*").handler(DirectoryPage::lookup);
        router.route(HttpMethod.GET, "/style.css").handler(DirectoryPage::style);
        router.route(HttpMethod.GET, "/*").handler(DirectoryPage::show);
        router.route(HttpMethod.HEAD, "/*").handler(DirectoryPage::show);
    }

    private static void toMainPage(RoutingContext c) {
        c.response().putHeader("Location", RegistryStores.basePath(c) + "/").setStatusCode(307).end();
    }

    /**
     * Has a request that names a store of a directory served from that store: not found if
     * there is none of that name, unavailable if its endpoint does not answer. A request
     * that names none is for the one store of a registry at the root, and passed on as it is.
     */
    private static Handler<RoutingContext> inStore(Handler<RoutingContext> handler) {
        return c -> {
            logger.debug("Routing {} {}", c.request().method(), c.request().path());
            String name = c.pathParam("store");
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
        };
    }

}
