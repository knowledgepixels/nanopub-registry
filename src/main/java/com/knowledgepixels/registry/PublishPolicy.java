package com.knowledgepixels.registry;

import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoCursor;
import net.trustyuri.TrustyUriUtils;
import org.bson.Document;
import org.nanopub.Nanopub;
import org.nanopub.extra.security.KeyDeclaration;
import org.nanopub.extra.setting.IntroNanopub;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Calendar;

import static com.knowledgepixels.registry.RegistryDB.collection;

/**
 * Decides whether this registry accepts a POSTed nanopublication from a given pubkey.
 *
 * <p>
 * With quota enforcement on, an approved pubkey publishes up to its quota and no further.
 * An unapproved one is not simply turned away, because that would make the trust network
 * impossible to enter: an agent becomes approved by having their introduction endorsed, and
 * an introduction no registry accepts cannot be endorsed. Two ways in are therefore kept
 * open, in this order:
 *
 * <ol>
 *   <li><em>An introduction an approved agent has already endorsed</em> is accepted in all
 *       situations, without touching any budget. The endorsement names the one artifact code
 *       it approves of, so this grants exactly one specific nanopublication — nothing a
 *       flooder can reuse.</li>
 *   <li><em>Anything else from an unapproved pubkey</em> is accepted while the registry's
 *       shared {@link UnapprovedPublishBudget} has room in the current window. This is the
 *       ordinary path: a new agent publishes a few nanopublications before anyone has
 *       approved them, and the trust network catches up. It is open to what is new only: a
 *       nanopublication that this registry does not hold yet needs a creation time within
 *       {@code REGISTRY_UNAPPROVED_SYNC_MAX_AGE} seconds, as the other registries take
 *       nothing else of an unapproved pubkey from this one (see {@link #admitFromPeer},
 *       issue #291).</li>
 * </ol>
 *
 * <p>
 * Under a flood the budget runs out and path 2 closes until the window resets, which leaves
 * path 1: create the introduction, pass its URI to someone already approved, have them
 * endorse it, then publish. That detour is the cost of a storm, and it is the reason path 1
 * does not depend on the budget.
 */
public final class PublishPolicy {

    private static final Logger logger = LoggerFactory.getLogger(PublishPolicy.class);

    /**
     * The pubkey recorded on the endorsements that come from the setting nanopublication
     * itself, rather than from an agent this registry has loaded.
     */
    private static final String SETTING_PUBKEY = "$";

    private PublishPolicy() {
    }

    /**
     * Checks whether a nanopublication may be published here, and throws the refusal if not.
     *
     * @param mongoSession the MongoDB client session
     * @param np           the nanopublication being published
     * @param pubkeyHash   the hash of the pubkey it is signed with, already verified
     * @throws NanopubRejectedException if this registry does not accept it
     */
    public static void check(ClientSession mongoSession, Nanopub np, String pubkeyHash) {
        // False exactly when enforcement is on and this pubkey has no quota, so with
        // enforcement off both branches below fall through and nothing is refused.
        if (!AgentFilter.isAllowed(mongoSession, pubkeyHash)) {
            if (isEndorsedIntro(mongoSession, np, pubkeyHash)) {
                logger.info("Accepting introduction {} from unapproved pubkey {}: an approved agent has endorsed it",
                        np.getUri(), pubkeyHash);
                return;
            }
            String notApproved = "pubkey " + pubkeyHash + " is not approved on this registry";
            String theWayIn = "have an approved agent endorse an introduction for this pubkey";
            // What the peers would not take from here is not accepted here either: it would
            // stay on this registry alone, and its publisher would not be told (issue #291).
            // Before the allowance, which a refusal must not spend. One that is held already
            // is in the network as far as it gets, and stores nothing new. An instance without
            // an allowance refuses below, whatever the age.
            if (UnapprovedPublishBudget.isOffered() && !isRecent(np) && !isHeld(mongoSession, np)) {
                Calendar created = creationTime(np);
                String itsAge = created == null ? "this one has none"
                        : "this one was created at " + created.toInstant();
                throw new NanopubRejectedException(NanopubRejectedException.FORBIDDEN,
                        notApproved + ", where a nanopublication is only accepted with a creation time"
                                + " (dct:created) within the last " + unapprovedMaxAgeSeconds() + " seconds, and "
                                + itsAge + "; either publish it with a current creation time or " + theWayIn);
            }
            UnapprovedPublishBudget.Decision decision = UnapprovedPublishBudget.tryConsume(mongoSession);
            if (!decision.granted()) {
                if (decision.retryAfterSeconds() > 0) {
                    // The allowance is spent for this window only, so the same nanopublication
                    // offered later gets in: ask for patience rather than send the client away.
                    throw new NanopubRejectedException(NanopubRejectedException.TOO_MANY_REQUESTS,
                            notApproved + " and the shared allowance for unapproved publishing is spent"
                                    + " for now; either retry later or " + theWayIn,
                            decision.retryAfterSeconds());
                }
                // No allowance at all on this instance, so waiting would not help.
                throw new NanopubRejectedException(NanopubRejectedException.FORBIDDEN,
                        notApproved + ", which takes nothing from unapproved pubkeys; " + theWayIn);
            }
            logger.info("Accepting {} from unapproved pubkey {} out of the shared allowance",
                    np.getUri(), pubkeyHash);
            return;
        }
        if (AgentFilter.isOverQuotaFor(mongoSession, pubkeyHash, np)) {
            // A lifetime cap on this registry, not a rate limit, so 403 (try another
            // registry) rather than 429 (come back later). Introductions and endorsements
            // have a margin beyond it (issue #260).
            throw new NanopubRejectedException(NanopubRejectedException.FORBIDDEN,
                    "quota exceeded for pubkey " + pubkeyHash);
        }
    }

    /**
     * What becomes of a nanopublication this registry gets from a peer rather than through a
     * POST (see {@link #admitFromPeer}).
     */
    public enum PeerAdmission {
        /**
         * Taken, as it would be without quota enforcement.
         */
        TAKE,
        /**
         * Not taken. It stays on the peers, and is loaded from there if its pubkey is approved
         * (or gets the quota for it) later.
         */
        SKIP,
        /**
         * Not taken because its pubkey, an approved one, has reached its quota. Its account is
         * then loaded as far as its quota allows, which is what {@code capped} says.
         */
        OVER_QUOTA
    }

    /**
     * How old a nanopublication of an unapproved pubkey may be, by its {@code dct:created},
     * for this registry to take it, from a peer or in a POST, in seconds. The setting is named
     * after the peer sync, where it was introduced (issue #221).
     */
    static long unapprovedMaxAgeSeconds() {
        return Long.parseLong(Utils.getEnv("REGISTRY_UNAPPROVED_SYNC_MAX_AGE", "86400"));
    }

    /**
     * Decides whether a nanopublication that a peer serves, in peer sync or from the legacy
     * servers, is taken here (issue #221).
     *
     * <p>
     * Without quota enforcement everything is taken. With it, the nanopublication is judged
     * as a POST would be, so that a registry that does not enforce quotas cannot pass on what
     * this one would refuse:
     *
     * <ol>
     *   <li>An approved pubkey's nanopublication is taken until the pubkey has reached its
     *       quota, and an introduction or endorsement up to a margin beyond it (see
     *       {@link AgentFilter#isOverQuotaFor}).</li>
     *   <li>An introduction an approved agent has endorsed is taken in all situations.</li>
     *   <li>Anything else from an unapproved pubkey is taken out of the shared allowance for
     *       unapproved publishing (see {@link UnapprovedPublishBudget}), and only if it is
     *       recent: created within {@code REGISTRY_UNAPPROVED_SYNC_MAX_AGE} seconds (default one
     *       day). The allowance is there for what newcomers publish before anyone has approved
     *       them, which is new. What a peer passes on in bulk, when it is first synced from, or
     *       after a while without contact, is mostly older, and would spend the allowance that
     *       newcomers publishing here need.</li>
     * </ol>
     *
     * <p>
     * A nanopublication this registry holds already is not judged again: taking it stores
     * nothing new, so it spends neither a quota nor the allowance, which every peer passing on
     * the same nanopublication would otherwise do again.
     *
     * @param mongoSession the MongoDB client session
     * @param np           the nanopublication a peer serves
     * @param pubkeyHash   the hash of the pubkey it is signed with, already verified
     * @return what becomes of it
     */
    public static PeerAdmission admitFromPeer(ClientSession mongoSession, Nanopub np, String pubkeyHash) {
        if (!AgentFilter.isQuotaEnforced()) {
            return PeerAdmission.TAKE;
        }
        boolean held = isHeld(mongoSession, np);
        if (AgentFilter.isAllowed(mongoSession, pubkeyHash)) {
            if (!AgentFilter.isOverQuotaFor(mongoSession, pubkeyHash, np)) {
                return PeerAdmission.TAKE;
            }
            // Held already, it is on the lists it belongs on, or was kept off them by this very
            // check before: either way nothing is missing because of it.
            return held ? PeerAdmission.SKIP : PeerAdmission.OVER_QUOTA;
        }
        if (held) {
            return PeerAdmission.TAKE;
        }
        if (isEndorsedIntro(mongoSession, np, pubkeyHash)) {
            logger.info("Taking introduction {} of unapproved pubkey {} from a peer: an approved agent has endorsed it",
                    np.getUri(), pubkeyHash);
            return PeerAdmission.TAKE;
        }
        if (!isRecent(np)) {
            logger.debug("Not taking {} of unapproved pubkey {} from a peer: not created within the last {}s",
                    np.getUri(), pubkeyHash, unapprovedMaxAgeSeconds());
            return PeerAdmission.SKIP;
        }
        if (!UnapprovedPublishBudget.tryConsume(mongoSession).granted()) {
            logger.debug("Not taking {} of unapproved pubkey {} from a peer: the shared allowance is spent",
                    np.getUri(), pubkeyHash);
            return PeerAdmission.SKIP;
        }
        logger.info("Taking {} of unapproved pubkey {} from a peer out of the shared allowance", np.getUri(), pubkeyHash);
        return PeerAdmission.TAKE;
    }

    /**
     * Whether a nanopublication was created within {@link #unapprovedMaxAgeSeconds}.
     * One without a creation time, or with one that cannot be read, is not recent. One from
     * the future is, as far as this goes; loading refuses it if it is more than a minute ahead.
     */
    static boolean isRecent(Nanopub np) {
        Calendar created = creationTime(np);
        if (created == null) {
            return false;
        }
        return created.getTimeInMillis() >= System.currentTimeMillis() - unapprovedMaxAgeSeconds() * 1000;
    }

    /**
     * The creation time of a nanopublication, or null if it has none or one that cannot be read.
     */
    private static Calendar creationTime(Nanopub np) {
        try {
            return np.getCreationTime();
        } catch (Exception ex) {
            return null;
        }
    }

    /**
     * Whether this registry holds a nanopublication already.
     */
    private static boolean isHeld(ClientSession mongoSession, Nanopub np) {
        String artifactCode = TrustyUriUtils.getArtifactCode(np.getUri().stringValue());
        return artifactCode != null && RegistryDB.has(mongoSession, Collection.NANOPUBS.toString(), artifactCode);
    }

    /**
     * Whether this nanopublication is an introduction for the pubkey it is signed with, which
     * an approved agent has already endorsed.
     *
     * <p>
     * Both halves matter. The nanopublication has to declare the signing pubkey, so that an
     * endorsement of someone's introduction cannot be spent by a third party. And the
     * endorsement has to come from a pubkey that currently has a quota, which is what being
     * approved amounts to.
     *
     * <p>
     * The status of the endorsement row is deliberately not looked at. A row is marked
     * {@code discarded} when the nanopublication it endorses could not be resolved to an
     * agent introduction — which is precisely the state of an endorsement published ahead of
     * the introduction it is for, the case this path exists to serve.
     */
    static boolean isEndorsedIntro(ClientSession mongoSession, Nanopub np, String pubkeyHash) {
        String artifactCode = TrustyUriUtils.getArtifactCode(np.getUri().stringValue());
        if (artifactCode == null) {
            return false;
        }
        IntroNanopub intro = new IntroNanopub(np);
        if (intro.getUser() == null) {
            logger.debug("Nanopub {} is not an agent introduction; no endorsement can apply to it", np.getUri());
            return false;
        }
        boolean declaresSigningKey = false;
        for (KeyDeclaration kd : intro.getKeyDeclarations()) {
            // A declaration without a key hashes to nothing; Utils.getHash would throw on it.
            if (kd.getPublicKeyString() == null) {
                continue;
            }
            if (pubkeyHash.equals(Utils.getHash(kd.getPublicKeyString()))) {
                declaresSigningKey = true;
                break;
            }
        }
        if (!declaresSigningKey) {
            logger.debug("Introduction {} does not declare the pubkey {} it is signed with", np.getUri(), pubkeyHash);
            return false;
        }
        try (MongoCursor<Document> endorsements = collection("endorsements")
                .find(mongoSession, new Document("endorsedNanopub", artifactCode)).cursor()) {
            while (endorsements.hasNext()) {
                String endorser = endorsements.next().getString("pubkey");
                if (endorser == null) {
                    continue;
                }
                if (SETTING_PUBKEY.equals(endorser)) {
                    // Endorsed by this registry's own setting, which is where trust is rooted.
                    return true;
                }
                if (AgentFilter.getQuota(mongoSession, endorser) >= 0) {
                    return true;
                }
                logger.debug("Introduction {} is endorsed by {}, which is not approved here", np.getUri(), endorser);
            }
        }
        return false;
    }

}
