package com.knowledgepixels.registry;

import com.knowledgepixels.registry.store.RegistryReader;
import com.knowledgepixels.registry.store.RegistryStore;
import com.knowledgepixels.registry.store.RegistryStores;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

public final class MetricsCollector {

    private final Logger logger = LoggerFactory.getLogger(MetricsCollector.class);
    /**
     * The gauges of one store: of the one store of a registry, without a tag, or of a store
     * of a directory, tagged with its name.
     */
    private final class Gauges {

        private final AtomicInteger loadCounter = new AtomicInteger(0);
        private final AtomicInteger nanopubCount = new AtomicInteger(0);
        private final AtomicInteger trustStateCounter = new AtomicInteger(0);
        private final AtomicInteger agentCount = new AtomicInteger(0);
        private final AtomicInteger accountCount = new AtomicInteger(0);
        private final Map<ServerStatus, AtomicInteger> statusStates = new ConcurrentHashMap<>();

        Gauges(MeterRegistry meterRegistry, String storeName) {
            Tags tags = storeName == null ? Tags.empty() : Tags.of("store", storeName);
            // Numeric metrics
            Gauge.builder("registry.load.counter", loadCounter, AtomicInteger::get).tags(tags).register(meterRegistry);
            Gauge.builder("registry.nanopub.count", nanopubCount, AtomicInteger::get).tags(tags).register(meterRegistry);
            Gauge.builder("registry.trust.state.counter", trustStateCounter, AtomicInteger::get).tags(tags).register(meterRegistry);
            Gauge.builder("registry.agent.count", agentCount, AtomicInteger::get).tags(tags).register(meterRegistry);
            Gauge.builder("registry.account.count", accountCount, AtomicInteger::get).tags(tags).register(meterRegistry);

            // Status label metrics
            for (final var status : ServerStatus.values()) {
                AtomicInteger stateGauge = new AtomicInteger(0);
                statusStates.put(status, stateGauge);
                Gauge.builder("registry.server.status", stateGauge, AtomicInteger::get)
                        .description("Server status (1 if current)")
                        .tags(tags.and("status", status.name()))
                        .register(meterRegistry);
            }
        }

        void update(RegistryStore store) {
            try (final RegistryReader reader = store.reader()) {
                // Update numeric metrics
                Optional.ofNullable(reader.maxCounter()).map(Long::intValue).ifPresent(loadCounter::set);
                nanopubCount.set((int) reader.nanopubCount());

                extractIntegerValueFromField(reader, "trustStateCounter")
                        .ifPresent(trustStateCounter::set);

                agentCount.set((int) reader.agentCount());
                accountCount.set((int) reader.accountCount());

                // Update status gauge
                final var currentStatus = extractStringValueFromField(reader, "status")
                        .map(ServerStatus::valueOf)
                        .orElse(null);
                for (final var status : ServerStatus.values()) {
                    statusStates.get(status).set(status.equals(currentStatus) ? 1 : 0);
                }
            } catch (Exception e) {
                logger.error("Error updating metrics: {}", e.getMessage());
            }
        }

    }

    private final Gauges gauges;
    private final Map<String, Gauges> storeGauges = new java.util.LinkedHashMap<>();

    public MetricsCollector(MeterRegistry meterRegistry) {
        this(meterRegistry, java.util.Set.of());
    }

    /**
     * @param storeNames the names of the stores of a directory; empty for a registry that
     *                   serves from one store
     */
    public MetricsCollector(MeterRegistry meterRegistry, java.util.Set<String> storeNames) {
        if (storeNames.isEmpty()) {
            gauges = new Gauges(meterRegistry, null);
        } else {
            gauges = null;
            for (String name : storeNames) {
                storeGauges.put(name, new Gauges(meterRegistry, name));
            }
        }
    }

    public void updateMetrics() {
        if (gauges != null) {
            gauges.update(RegistryStores.get());
        }
        storeGauges.forEach((name, g) -> {
            RegistryStore store = RegistryStores.named().get(name);
            if (store != null) {
                g.update(store);
            }
        });
    }

    private Optional<Integer> extractIntegerValueFromField(RegistryReader reader, String fieldName) {
        return Optional
                .ofNullable(reader.serverInfoValue(fieldName))
                .filter(Number.class::isInstance)
                .map(Number.class::cast)
                .map(Number::intValue);
    }

    private Optional<String> extractStringValueFromField(RegistryReader reader, String fieldName) {
        return Optional
                .ofNullable(reader.serverInfoValue(fieldName))
                .filter(String.class::isInstance)
                .map(String.class::cast);
    }

}
