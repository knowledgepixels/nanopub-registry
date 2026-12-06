package com.knowledgepixels.registry;

import com.google.gson.Gson;
import com.knowledgepixels.registry.store.MongoRegistryReader;
import com.knowledgepixels.registry.store.RegistryReader;
import com.mongodb.client.ClientSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Serializable;
import java.util.List;
import java.util.Map;

@SuppressWarnings("unused")
public class RegistryInfo implements Serializable {

    private static final long serialVersionUID = 1L;

    private static final Logger logger = LoggerFactory.getLogger(RegistryInfo.class);

    private String registryVersion;
    private Long setupId;
    private Long trustStateCounter;
    private String lastTrustStateUpdate;
    private String trustStateHash;
    private String trustNetworkHash;
    private String status;
    private String coverageTypes;
    private String coverageAgents;
    private List<String> quotaAuthorities;
    private String currentSetting;
    private String originalSetting;
    private Long agentCount;
    private Long accountCount;
    private Long nanopubCount;
    private Long loadCounter;
    private Boolean isTestInstance;
    private Boolean isLocalInstance;
    private Boolean optionalLoadEnabled;
    private Boolean trustCalculationEnabled;
    private Boolean isReadOnly;
    private String storeChecksum;

    private static final Gson gson = new Gson();

    /**
     * Assembles the info from a MongoDB session (the write path and older callers).
     */
    public static RegistryInfo getLocal(ClientSession mongoSession) {
        return getLocal(MongoRegistryReader.of(mongoSession));
    }

    public static RegistryInfo getLocal(RegistryReader reader) {
        logger.debug("Assembling RegistryInfo snapshot");

        RegistryInfo ri = new RegistryInfo();
        Map<String, Object> si = reader.serverInfo();
        logger.debug("Loaded {} entries from {} collection: {}", si.size(), Collection.SERVER_INFO, si.keySet());

        ri.registryVersion = Utils.getVersion();
        ri.setupId = (Long) si.get("setupId");
        ri.trustStateCounter = (Long) si.get("trustStateCounter");
        ri.lastTrustStateUpdate = (String) si.get("lastTrustStateUpdate");
        ri.trustStateHash = (String) si.get("trustStateHash");
        ri.trustNetworkHash = (String) si.get("trustNetworkHash");
        ri.loadCounter = reader.maxCounter();
        if (ri.loadCounter == null) {
            logger.debug("No max 'counter' value found in {} (collection may be empty)", Collection.NANOPUBS);
        }

        ri.status = (String) si.get("status");
        if (ri.status == null) {
            logger.warn("Server status is missing from {} ('status' key not set)", Collection.SERVER_INFO);
        }

        // The configuration in effect, like the quota authorities below. These two used to be
        // read from a copy that LOAD_CONFIG stored at first launch, which went stale as soon
        // as the configuration changed.
        ri.coverageTypes = coverageTypes(si);
        ri.coverageAgents = coverageAgents(si);
        logger.debug("Coverage settings resolved: coverageTypes={}, coverageAgents={}", ri.coverageTypes, ri.coverageAgents);
        // Whose grants this registry applies decides the quotas it publishes, so what is
        // shown here has to be what is in effect.
        ri.quotaAuthorities = quotaAuthorities();

        ri.currentSetting = (String) reader.settingValue("current");
        ri.originalSetting = (String) reader.settingValue("original");
        if (ri.currentSetting == null || ri.originalSetting == null) {
            logger.debug("Setting lookup incomplete: currentSetting={}, originalSetting={}", ri.currentSetting, ri.originalSetting);
        }

        ri.trustCalculationEnabled = !"false".equals(Utils.getEnv("REGISTRY_ENABLE_TRUST_CALCULATION", null));
        if (!"false".equals(Utils.getEnv("REGISTRY_ENABLE_TRUST_CALCULATION", null))) {
            ri.agentCount = reader.agentCount();
            logger.debug("Trust calculation enabled; agentCount={}", ri.agentCount);
        } else {
            logger.debug("Trust calculation disabled (REGISTRY_ENABLE_TRUST_CALCULATION=false); skipping agentCount");
        }

        ri.accountCount = reader.accountCount();
        // Not an exact count: that scans the whole nanopubs collection, and this runs on every
        // status poll, which at a few requests per second saturated Mongo (issue #211). This is
        // the same figure the Nanopub-Registry-Nanopub-Count header and the metrics report.
        ri.nanopubCount = reader.nanopubCount();
        logger.debug("Counts: accountCount={}, nanopubCount={}", ri.accountCount, ri.nanopubCount);

        ri.isTestInstance = si.get("testInstance") != null && (Boolean) si.get("testInstance");
        ri.isLocalInstance = Utils.isLocalInstance();
        ri.optionalLoadEnabled = !"false".equals(Utils.getEnv("REGISTRY_ENABLE_OPTIONAL_LOAD", null));
        ri.isReadOnly = ReadOnlyMode.isEnabled();
        // Left out of the JSON where there is none (a live registry).
        ri.storeChecksum = reader.storeChecksum();

        logger.info("RegistryInfo snapshot ready: version={}, status={}, setupId={}, isTestInstance={}, isLocalInstance={}, optionalLoadEnabled={}, trustCalculationEnabled={}", ri.registryVersion, ri.status, ri.setupId, ri.isTestInstance, ri.isLocalInstance, ri.optionalLoadEnabled, ri.trustCalculationEnabled);

        return ri;
    }

    /**
     * The covered types to report: the configuration in effect, or on a read-only registry the
     * coverage its registry file was built with, which is what decides what it serves.
     */
    static String coverageTypes(Map<String, Object> serverInfo) {
        if (ReadOnlyMode.isEnabled()) {
            return serverInfo.get("coverageTypes") != null ? serverInfo.get("coverageTypes").toString() : "all";
        }
        return CoverageFilter.getConfiguredTypes();
    }

    /**
     * The covered agents to report, from the same source as {@link #coverageTypes}.
     */
    static String coverageAgents(Map<String, Object> serverInfo) {
        if (ReadOnlyMode.isEnabled()) {
            return serverInfo.get("coverageAgents") != null ? serverInfo.get("coverageAgents").toString() : "viaSetting";
        }
        return AgentFilter.getConfiguredAgents();
    }

    /**
     * The pubkey hashes whose quota grants this registry applies, sorted. A read-only registry
     * computes no quotas, so it applies none.
     */
    static List<String> quotaAuthorities() {
        if (ReadOnlyMode.isEnabled()) {
            return List.of();
        }
        return AgentFilter.getQuotaAuthorities().stream().sorted().toList();
    }

    public String asJson() {
        String json = gson.toJson(this);
        logger.debug("Serialized RegistryInfo to JSON ({} chars)", json.length());
        return json;
    }

}
