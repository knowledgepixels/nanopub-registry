package com.knowledgepixels.registry;

import com.knowledgepixels.registry.store.MongoRegistryReader;
import com.knowledgepixels.registry.store.RegistryReader;
import com.mongodb.client.ClientSession;
import org.bson.Document;
import org.eclipse.rdf4j.model.IRI;
import org.nanopub.Nanopub;
import org.nanopub.NanopubUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;


/**
 * Controls which pubkeys are allowed to publish nanopubs and what their quotas are.
 * Configured via REGISTRY_COVERAGE_AGENTS env var.
 * <p>
 * Format: whitespace-separated entries, each being either:
 * - "viaSetting" — include all agents approved by the trust network (with computed quotas)
 * - "pubkeyHash:quota" — include a specific pubkey with an explicit quota
 * <p>
 * Example: viaSetting abc123...def456:5000 789xyz...abc012:10000
 * <p>
 * When unset, defaults to viaSetting (all trusted agents, no restrictions).
 * <p>
 * The quotas of approved accounts can also be set by nanopublication, by the pubkeys named in
 * REGISTRY_QUOTA_AUTHORITIES (whitespace-separated pubkey hashes); see {@link QuotaGrant}.
 */
public final class AgentFilter {

    private static final Logger logger = LoggerFactory.getLogger(AgentFilter.class);

    private static volatile boolean viaSetting = true;
    private static volatile boolean enforceQuota = false;
    private static volatile Map<String, Integer> explicitPubkeys = Collections.emptyMap();
    private static volatile Set<String> quotaAuthorities = Collections.emptySet();
    private static volatile String configuredAgents = "viaSetting";

    private AgentFilter() {
    }

    /**
     * Initializes the agent filter from the REGISTRY_COVERAGE_AGENTS and
     * REGISTRY_QUOTA_AUTHORITIES env vars.
     */
    public static void init() {
        initQuotaAuthorities();
        String config = Utils.getEnv("REGISTRY_COVERAGE_AGENTS", "viaSetting");
        logger.debug("Initializing AgentFilter from REGISTRY_COVERAGE_AGENTS='{}'", config);

        boolean via = false;
        Map<String, Integer> pubkeys = new HashMap<>();

        for (String entry : config.trim().split("\\s+")) {
            if (entry.isEmpty()) {
                continue;
            }
            if ("viaSetting".equals(entry)) {
                via = true;
            } else if (entry.contains(":")) {
                String[] parts = entry.split(":", 2);
                String pubkeyHash = parts[0];
                int quota;
                try {
                    quota = Integer.parseInt(parts[1]);
                } catch (NumberFormatException e) {
                    logger.error("Failed to parse quota in REGISTRY_COVERAGE_AGENTS entry '{}': '{}' is not a valid integer", entry, parts[1]);
                    throw new IllegalArgumentException("Invalid quota in REGISTRY_COVERAGE_AGENTS: " + entry);
                }
                pubkeys.put(pubkeyHash, quota);
            } else {
                logger.error("Unrecognized entry in REGISTRY_COVERAGE_AGENTS: '{}'", entry);
                throw new IllegalArgumentException("Invalid entry in REGISTRY_COVERAGE_AGENTS: " + entry + " (expected 'viaSetting' or 'pubkeyHash:quota')");
            }
        }

        viaSetting = via;
        enforceQuota = "true".equals(System.getenv("REGISTRY_ENFORCE_QUOTA"));
        explicitPubkeys = Collections.unmodifiableMap(pubkeys);
        configuredAgents = String.join(" ", config.trim().split("\\s+"));

        if (via && pubkeys.isEmpty()) {
            logger.info("Agent filter: viaSetting (all trusted agents)");
        } else if (via) {
            logger.info("Agent filter: viaSetting + {} explicit pubkeys", pubkeys.size());
        } else {
            logger.info("Agent filter: {} explicit pubkeys only", pubkeys.size());
        }
        logger.info("Quota enforcement (REGISTRY_ENFORCE_QUOTA): {}", enforceQuota);

        boolean trustCalculationOff = "false".equals(Utils.getEnv("REGISTRY_ENABLE_TRUST_CALCULATION", null));
        if (via && trustCalculationOff) {
            logger.warn("viaSetting is enabled but trust calculation is disabled — " +
                        "no agents will be discovered via the trust network; only explicit pubkeys will work");
        }
        if (!quotaAuthorities.isEmpty() && trustCalculationOff) {
            logger.warn("REGISTRY_QUOTA_AUTHORITIES is set but trust calculation is disabled — " +
                        "quota grants apply to accounts the trust network approves, so none will be applied");
        }
    }

    /**
     * Reads the pubkeys whose quota grants this registry applies (see {@link QuotaGrant}):
     * REGISTRY_QUOTA_AUTHORITIES, whitespace-separated pubkey hashes. Unset means no grants
     * are applied.
     */
    private static void initQuotaAuthorities() {
        String config = Utils.getEnv("REGISTRY_QUOTA_AUTHORITIES", "");
        Set<String> authorities = new HashSet<>();
        for (String entry : config.trim().split("\\s+")) {
            if (entry.isEmpty()) {
                continue;
            }
            if (!QuotaGrant.PUBKEY_HASH_PATTERN.matcher(entry).matches()) {
                logger.error("Unrecognized entry in REGISTRY_QUOTA_AUTHORITIES: '{}'", entry);
                throw new IllegalArgumentException("Invalid entry in REGISTRY_QUOTA_AUTHORITIES: " + entry + " (expected a pubkey hash)");
            }
            authorities.add(entry);
        }
        quotaAuthorities = Collections.unmodifiableSet(authorities);
        if (!authorities.isEmpty()) {
            logger.info("Quota authorities (REGISTRY_QUOTA_AUTHORITIES): {}", authorities.size());
        }
    }

    /**
     * Returns the coverage agents this registry runs with, as it reports them on its main
     * page, in its info JSON and in the {@code Nanopub-Registry-Coverage-Agents} header: the
     * entries of REGISTRY_COVERAGE_AGENTS separated by single spaces. This is the
     * configuration in effect, read when the filter was initialized, so it cannot differ
     * from what the registry does. It used to be a copy stored in the database at first
     * launch, which kept showing entries long after they had been removed.
     */
    public static String getConfiguredAgents() {
        return configuredAgents;
    }

    /**
     * Returns the pubkey hashes whose quota grants this registry applies.
     */
    public static Set<String> getQuotaAuthorities() {
        return quotaAuthorities;
    }

    /**
     * Returns true if quotas are enforced (REGISTRY_ENFORCE_QUOTA=true), rather than only
     * computed and published.
     */
    public static boolean isQuotaEnforced() {
        return enforceQuota;
    }

    /**
     * Returns true if the trust network (viaSetting) is used for agent approval.
     */
    public static boolean usesViaSetting() {
        return viaSetting;
    }

    /**
     * Returns the explicitly configured pubkeys with their quotas.
     */
    public static Map<String, Integer> getExplicitPubkeys() {
        return explicitPubkeys;
    }

    /**
     * The account statuses a quota is read from: an account that is loaded, one that is
     * approved and still being loaded, and one that is loaded as far as its quota allows.
     * <p>
     * {@link EntryStatus#capped} belongs here even though such an account can take nothing
     * more: leaving it out would make {@link #getQuota} answer -1 for it, which reads as
     * "no such agent" rather than "this agent is full", and would tell a publisher their
     * pubkey is not authorized when in fact it is approved and has spent its quota.
     * <p>
     * Read through {@link RegistryReader#quotaBearingAccount}, whose implementations use this
     * list.
     */
    public static final List<String> QUOTA_BEARING_STATUSES = List.of(
            EntryStatus.loaded.getValue(), EntryStatus.toLoad.getValue(), EntryStatus.capped.getValue());

    /**
     * Returns the quota explicitly configured for a pubkey, if there is one.
     *
     * @param pubkeyHash the pubkey hash
     * @return the configured quota, or null if this pubkey is not configured explicitly
     */
    public static Integer getExplicitQuota(String pubkeyHash) {
        return explicitPubkeys.get(pubkeyHash);
    }

    /**
     * Returns the quota for a given pubkey, checking explicit config first,
     * then the accounts collection for trust-computed quotas.
     * Returns -1 if the pubkey is not allowed.
     */
    public static int getQuota(ClientSession session, String pubkeyHash) {
        return getQuota(MongoRegistryReader.of(session), pubkeyHash);
    }

    /**
     * Same as {@link #getQuota(ClientSession, String)}, reading through a store reader.
     */
    public static int getQuota(RegistryReader reader, String pubkeyHash) {
        // Explicit pubkeys take precedence
        if (explicitPubkeys.containsKey(pubkeyHash)) {
            int quota = explicitPubkeys.get(pubkeyHash);
            logger.trace("Pubkey {}: quota={} (explicit config)", pubkeyHash, quota);
            return quota;
        }

        // Check trust network if enabled
        if (viaSetting) {
            Document account = reader.quotaBearingAccount(pubkeyHash);
            if (account != null && account.get("quota") != null) {
                int quota = account.getInteger("quota");
                logger.trace("Pubkey {}: quota={} (account status={})", pubkeyHash, quota, account.getString("status"));
                return quota;
            }
        }

        logger.trace("Pubkey {}: no quota found (not allowed)", pubkeyHash);
        return -1; // not allowed
    }

    /**
     * Returns true if the full load attends to an account of the given pubkey once the trust
     * calculation has approved it, as opposed to passing it over as not covered.
     * <p>
     * This is {@link #isAllowed} for an account that is about to be released as approved,
     * answered before the release, when the accounts collection does not hold it yet: such
     * an account carries a quota, so it is covered whenever the trust network is.
     */
    public static boolean loadsApprovedAccount(String pubkeyHash) {
        return !enforceQuota || viaSetting || explicitPubkeys.containsKey(pubkeyHash);
    }

    /**
     * Returns true if the given pubkey is allowed to publish (has a quota >= 0).
     * Always returns true if quota enforcement is disabled.
     */
    public static boolean isAllowed(ClientSession session, String pubkeyHash) {
        return isAllowed(MongoRegistryReader.of(session), pubkeyHash);
    }

    public static boolean isAllowed(RegistryReader reader, String pubkeyHash) {
        if (!enforceQuota) {
            return true;
        }
        boolean allowed = getQuota(reader, pubkeyHash) >= 0;
        if (!allowed) {
            logger.debug("Pubkey {}: not allowed (no quota entry found)", pubkeyHash);
        }
        return allowed;
    }

    /**
     * Returns true if the given pubkey has exceeded its quota.
     * Always returns false if quota enforcement is disabled.
     */
    public static boolean isOverQuota(ClientSession session, String pubkeyHash) {
        return isOverQuota(MongoRegistryReader.of(session), pubkeyHash);
    }

    public static boolean isOverQuota(RegistryReader reader, String pubkeyHash) {
        if (!enforceQuota) {
            return false;
        }
        int quota = getQuota(reader, pubkeyHash);
        if (quota < 0) {
            logger.debug("Pubkey {}: treated as over quota (not allowed at all)", pubkeyHash);
            return true; // not allowed at all
        }

        long currentCount = getPublishedCount(reader, pubkeyHash);

        boolean over = currentCount >= quota;
        if (over) {
            logger.debug("Pubkey {}: over quota ({} / {})", pubkeyHash, currentCount, quota);
        } else {
            logger.trace("Pubkey {}: under quota ({} / {})", pubkeyHash, currentCount, quota);
        }
        return over;
    }

    /**
     * The types of the nanopubs that maintain an agent's standing rather than add content:
     * introductions and endorsements. An account that has reached its quota still gets these
     * in, up to {@link #maintenanceMargin}: an agent that cannot declare a new key or endorse
     * anyone any more would drop out of the trust network as it is now, not just stop
     * publishing (issue #260). The grants of a quota authority count as well (see
     * {@link #isMaintenance}).
     */
    private static final Set<String> MAINTENANCE_TYPES = Set.of(NanopubLoader.INTRO_TYPE, NanopubLoader.ENDORSE_TYPE);

    /**
     * The room an account has beyond its quota for maintenance nanopubs (see
     * {@link #isMaintenance}): REGISTRY_QUOTA_MAINTENANCE_MARGIN percent of the quota, 1 by
     * default. The need for these nanopubs does not grow with the quota, so the margin is kept
     * small; it is rounded up, so that a small quota set by the operator or granted still
     * leaves room for one. A quota of 0, which shuts an account off, leaves no margin.
     *
     * @param quota the account's quota
     * @return how many maintenance nanopubs it may hold beyond it
     */
    static long maintenanceMargin(int quota) {
        long percent = Long.parseLong(Utils.getEnv("REGISTRY_QUOTA_MAINTENANCE_MARGIN", "1"));
        return Math.max(0, Math.ceilDiv((long) quota * percent, 100));
    }

    /**
     * Whether a nanopub maintains its agent's standing rather than adding content: an
     * introduction, an endorsement, or a quota grant by a pubkey whose grants this registry
     * applies. An authority that could not issue grants any more would leave the accounts that
     * depend on them at their computed quotas.
     *
     * <p>
     * Retractions and new versions are not among them. They count against the quota like any
     * other nanopub.
     *
     * @param np         the nanopub
     * @param pubkeyHash the hash of the pubkey it is signed with
     * @return true if it is a maintenance nanopub
     */
    public static boolean isMaintenance(Nanopub np, String pubkeyHash) {
        for (IRI type : NanopubUtils.getTypes(np)) {
            String t = type.stringValue();
            if (MAINTENANCE_TYPES.contains(t)) {
                return true;
            }
            if (QuotaGrant.QUOTA_GRANT.stringValue().equals(t) && quotaAuthorities.contains(pubkeyHash)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a pubkey's list of the given type holds maintenance nanopubs (see
     * {@link #isMaintenance}): the list of its introductions, of its endorsements, or, for a
     * quota authority, of its grants.
     *
     * @param typeHash   the type hash of the list
     * @param pubkeyHash the pubkey of the list
     * @return true if it is a list of maintenance nanopubs
     */
    public static boolean isMaintenanceList(String typeHash, String pubkeyHash) {
        return NanopubLoader.INTRO_TYPE_HASH.equals(typeHash) || NanopubLoader.ENDORSE_TYPE_HASH.equals(typeHash)
                || (QuotaGrant.QUOTA_GRANT_TYPE_HASH.equals(typeHash) && quotaAuthorities.contains(pubkeyHash));
    }

    /**
     * Returns true if the given pubkey has no room left for the given nanopub: it is not
     * allowed at all, or it has reached its quota and the nanopub is not a maintenance one
     * that fits in the margin beyond it (see {@link #isMaintenance}). Always returns false if
     * quota enforcement is disabled.
     *
     * @param session    the MongoDB client session
     * @param pubkeyHash the pubkey hash
     * @param np         the nanopub to take
     * @return true if it does not fit
     */
    public static boolean isOverQuotaFor(ClientSession session, String pubkeyHash, Nanopub np) {
        if (!enforceQuota) {
            return false;
        }
        int quota = getQuota(session, pubkeyHash);
        if (quota < 0) {
            return true;
        }
        long count = getPublishedCount(session, pubkeyHash);
        if (count < quota) {
            return false;
        }
        if (isMaintenance(np, pubkeyHash) && count < quota + maintenanceMargin(quota)) {
            logger.debug("Pubkey {}: over quota ({} / {}), taking maintenance nanopub {} out of the margin",
                    pubkeyHash, count, quota, np.getUri());
            return false;
        }
        return true;
    }

    /**
     * Returns how many nanopubs this registry holds for a pubkey, which is what a quota is
     * spent on. Counted from the position reached in the pubkey's unrestricted ("$") list.
     *
     * @param session    the MongoDB client session
     * @param pubkeyHash the pubkey hash
     * @return the number of nanopubs held for this pubkey
     */
    public static long getPublishedCount(ClientSession session, String pubkeyHash) {
        return getPublishedCount(MongoRegistryReader.of(session), pubkeyHash);
    }

    public static long getPublishedCount(RegistryReader reader, String pubkeyHash) {
        return getListSize(reader, pubkeyHash, "$");
    }

    /**
     * How many nanopubs a list of a pubkey holds here.
     *
     * @param reader     the registry reader
     * @param pubkeyHash the pubkey hash
     * @param typeHash   the type hash of the list, "$" for the list of all its nanopubs
     * @return the number of entries, 0 if this registry has no such list
     */
    public static long getListSize(RegistryReader reader, String pubkeyHash, String typeHash) {
        Document listDoc = reader.getList(pubkeyHash, typeHash);
        return (listDoc != null && listDoc.get("maxPosition") != null)
                ? listDoc.getLong("maxPosition") + 1 : 0;
    }

    /**
     * How many more nanopubs the quota of a pubkey takes: its quota less what it holds.
     *
     * @param session    the MongoDB client session
     * @param pubkeyHash the pubkey hash
     * @return the room left, 0 if there is none or the pubkey is not allowed at all, and
     * {@link Long#MAX_VALUE} without quota enforcement
     */
    public static long getRoom(ClientSession session, String pubkeyHash) {
        if (!enforceQuota) {
            return Long.MAX_VALUE;
        }
        RegistryReader reader = MongoRegistryReader.of(session);
        return Math.max(0, getQuota(reader, pubkeyHash) - getPublishedCount(reader, pubkeyHash));
    }

    /**
     * Whether a list of a pubkey, as a peer or a store holds it, seems to fit into the room
     * the pubkey's quota has left, going by the sizes: the entries the source has more than
     * this registry's list of the same type. A list that does not fit is left out as a whole,
     * so that the quota is not filled up with a part of it, which has the checksum of no
     * list anywhere and leaves no room for what the pubkey publishes next (issue #287).
     *
     * <p>
     * It is an estimate: the source's list may lack entries that this registry's has, and so
     * hold more new ones than the difference in size. The quota itself is still checked for
     * every nanopub. Always true without quota enforcement, and for a list of maintenance
     * nanopubs (see {@link #isMaintenanceList}), which have a margin beyond the quota.
     *
     * @param session    the MongoDB client session
     * @param pubkeyHash the pubkey hash
     * @param typeHash   the type hash of the list, "$" for the list of all its nanopubs
     * @param sourceSize the number of entries the source's list has
     * @return true if the list is to be loaded
     */
    public static boolean seemsToFit(ClientSession session, String pubkeyHash, String typeHash, long sourceSize) {
        if (!enforceQuota || isMaintenanceList(typeHash, pubkeyHash)) {
            return true;
        }
        long lacking = Math.max(0, sourceSize - getListSize(MongoRegistryReader.of(session), pubkeyHash, typeHash));
        return lacking <= getRoom(session, pubkeyHash);
    }

}
