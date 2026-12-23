package com.knowledgepixels.registry;

import com.knowledgepixels.registry.store.RegistryReader;
import com.knowledgepixels.registry.store.RegistryStores;
import io.vertx.ext.web.RoutingContext;
import org.apache.commons.io.IOUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;

public class ResourcePage extends Page {

    private static final Logger logger = LoggerFactory.getLogger(ResourcePage.class);

    public static void show(RoutingContext context, String resourceName, String resourceType) {
        ResourcePage page = null;
        try (RegistryReader r = RegistryStores.forRequest(context).snapshotReader()) {
            page = new ResourcePage(r, context, resourceName, resourceType);
            page.show();
        } catch (IOException ex) {
            logger.warn("Failed to show resource {} (type={}): {} ({})", resourceName, resourceType, ex.getMessage(), ex.getClass().getSimpleName(), ex);
        } finally {
            logger.debug("Ending response for resource {} (type={})", resourceName, resourceType);
            end(page, context);
            // TODO Clean-up here?
        }
    }

    private final String resourceName;
    private final String resourceType;

    public ResourcePage(RegistryReader reader, RoutingContext context, String resourceName, String resourceType) {
        super(reader, context);
        this.resourceName = resourceName;
        this.resourceType = resourceType;
    }

    @Override
    public void show() throws IOException {
        setRespContentType(resourceType);
        logger.debug("Preparing to serve resource {} (type={})", resourceName, resourceType);
        try (InputStream in = MainVerticle.class.getResourceAsStream(resourceName);
             BufferOutputStream out = new BufferOutputStream()) {
            IOUtils.copy(Objects.requireNonNull(in), out);
            flush();
            getContext().response().write(out.getBuffer());
            logger.info("Served resource {} (type={})", resourceName, resourceType);
        }
    }

}
