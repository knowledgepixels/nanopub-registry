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
        private final java.util.List<io.micrometer.core.instrument.Meter> meters = new java.util.ArrayList<>();

        Gauges(MeterRegistry meterRegistry, String storeName) {
            Tags tags = storeName == null ? Tags.empty() : Tags.of("store", storeName);
            // Numeric metrics
            meters.add(Gauge.builder("registry.load.counter", loadCounter, AtomicInteger::get).tags(tags).register(meterRegistry));
            meters.add(Gauge.builder("registry.nanopub.count", nanopubCount, AtomicInteger::get).tags(tags).register(meterRegistry));
            meters.add(Gauge.builder("registry.trust.state.counter", trustStateCounter, AtomicInteger::get).tags(tags).register(meterRegistry));
            meters.add(Gauge.builder("registry.agent.count", agentCount, AtomicInteger::get).tags(tags).register(meterRegistry));
            meters.add(Gauge.builder("registry.account.count", accountCount, AtomicInteger::get).tags(tags).register(meterRegistry));

            // Status label metrics
            for (final var status : ServerStatus.values()) {
                AtomicInteger stateGauge = new AtomicInteger(0);
                statusStates.put(status, stateGauge);
                meters.add(Gauge.builder("registry.server.status", stateGauge, AtomicInteger::get)
                        .description("Server status (1 if current)")
                        .tags(tags.and("status", status.name()))
                        .register(meterRegistry));
            }
        }

        void remove(MeterRegistry meterRegistry) {
            meters.forEach(meterRegistry::remove);
        }

        void update(RegistryStore store) {
            try {
                if (!store.isReady()) {
                    // Nothing to read the numbers from yet, and nothing gone wrong.
                    return;
                }
            } catch (Exception e) {
                logger.error("Error updating metrics: {}", e.getMessage());
                return;
            }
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

    private final MeterRegistry meterRegistry;
    private final Gauges gauges;
    private final Map<String, Gauges> storeGauges = new java.util.LinkedHashMap<>();

    public MetricsCollector(MeterRegistry meterRegistry) {
        this(meterRegistry, false);
    }

    /**
     * @param directory whether this registry is a directory of stores, each of which gets a
     *                  set of gauges of its own, tagged with its name, for as long as it is
     *                  served
     */
    public MetricsCollector(MeterRegistry meterRegistry, boolean directory) {
        this.meterRegistry = meterRegistry;
        gauges = directory ? null : new Gauges(meterRegistry, null);
    }

    public void updateMetrics() {
        if (gauges != null) {
            gauges.update(RegistryStores.get());
            return;
        }
        Map<String, RegistryStore> stores = RegistryStores.named();
        storeGauges.entrySet().removeIf(g -> {
            if (stores.containsKey(g.getKey())) {
                return false;
            }
            g.getValue().remove(meterRegistry);
            return true;
        });
        stores.forEach((name, store) -> storeGauges.computeIfAbsent(name, n -> new Gauges(meterRegistry, n)).update(store));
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
