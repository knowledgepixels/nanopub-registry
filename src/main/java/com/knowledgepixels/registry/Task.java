package com.knowledgepixels.registry;

import java.io.Serializable;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Calendar;
import java.util.Comparator;
import java.util.Date;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import org.apache.commons.lang.Validate;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.model.Statement;
import org.nanopub.Nanopub;
import org.nanopub.SimpleTimestampPattern;
import org.nanopub.extra.index.IndexUtils;
import org.nanopub.extra.index.NanopubIndex;
import org.nanopub.extra.security.KeyDeclaration;
import org.nanopub.extra.setting.IntroNanopub;
import org.nanopub.extra.setting.NanopubSetting;
import org.nanopub.jelly.MaybeNanopub;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static com.knowledgepixels.registry.EntryStatus.aggregated;
import static com.knowledgepixels.registry.EntryStatus.approved;
import static com.knowledgepixels.registry.EntryStatus.capped;
import static com.knowledgepixels.registry.EntryStatus.contested;
import static com.knowledgepixels.registry.EntryStatus.discarded;
import static com.knowledgepixels.registry.EntryStatus.encountered;
import static com.knowledgepixels.registry.EntryStatus.expanded;
import static com.knowledgepixels.registry.EntryStatus.loaded;
import static com.knowledgepixels.registry.EntryStatus.loading;
import static com.knowledgepixels.registry.EntryStatus.processed;
import static com.knowledgepixels.registry.EntryStatus.retrieved;
import static com.knowledgepixels.registry.EntryStatus.seen;
import static com.knowledgepixels.registry.EntryStatus.skipped;
import static com.knowledgepixels.registry.EntryStatus.toLoad;
import static com.knowledgepixels.registry.EntryStatus.toRetrieve;
import static com.knowledgepixels.registry.EntryStatus.visited;
import static com.knowledgepixels.registry.NanopubLoader.ENDORSE_TYPE;
import static com.knowledgepixels.registry.NanopubLoader.ENDORSE_TYPE_HASH;
import static com.knowledgepixels.registry.NanopubLoader.INTRO_TYPE;
import static com.knowledgepixels.registry.NanopubLoader.INTRO_TYPE_HASH;
import static com.knowledgepixels.registry.RegistryDB.buildChecksumFallbacks;
import static com.knowledgepixels.registry.RegistryDB.collection;
import static com.knowledgepixels.registry.RegistryDB.dropLoadingCollections;
import static com.knowledgepixels.registry.RegistryDB.get;
import static com.knowledgepixels.registry.RegistryDB.getBootstrapSettingAcs;
import static com.knowledgepixels.registry.RegistryDB.getListChecksum;
import static com.knowledgepixels.registry.RegistryDB.getOne;
import static com.knowledgepixels.registry.RegistryDB.getValue;
import static com.knowledgepixels.registry.RegistryDB.has;
import static com.knowledgepixels.registry.RegistryDB.increaseStateCounter;
import static com.knowledgepixels.registry.RegistryDB.insert;
import static com.knowledgepixels.registry.RegistryDB.loadNanopub;
import static com.knowledgepixels.registry.RegistryDB.promoteLoadingCollections;
import static com.knowledgepixels.registry.RegistryDB.set;
import static com.knowledgepixels.registry.RegistryDB.setValue;
import static com.knowledgepixels.registry.ServerStatus.coreLoading;
import static com.knowledgepixels.registry.ServerStatus.coreReady;
import static com.knowledgepixels.registry.ServerStatus.launching;
import static com.knowledgepixels.registry.ServerStatus.ready;
import static com.knowledgepixels.registry.ServerStatus.updating;
import com.knowledgepixels.registry.db.DataRepair;
import com.knowledgepixels.registry.db.IndexInitializer;
import com.mongodb.client.ClientSession;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;
import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Filters.exists;
import static com.mongodb.client.model.Filters.in;
import static com.mongodb.client.model.Filters.or;
import com.mongodb.client.model.ReplaceOptions;
import com.mongodb.client.model.UpdateOptions;
import static com.mongodb.client.model.Sorts.ascending;
import static com.mongodb.client.model.Sorts.descending;
import static com.mongodb.client.model.Sorts.orderBy;

import net.trustyuri.TrustyUriUtils;

public enum Task implements Serializable {

    INIT_DB {
        public void run(ClientSession s, Document taskDoc) {
            logger.info("Running INIT_DB task: initializing a fresh database");
            setServerStatus(s, launching);

            increaseStateCounter(s);
            if (RegistryDB.isInitialized(s)) {
                logger.error("INIT_DB aborted: database is already initialized");
                throw new RuntimeException("DB already initialized");
            }

            long setupId = Math.abs(Utils.getRandom().nextLong());
            boolean testInstance = "true".equals(System.getenv("REGISTRY_TEST_INSTANCE"));
            logger.info("Initializing new database with setupId={} (testInstance={})", setupId, testInstance);

            setValue(s, Collection.SERVER_INFO.toString(), "setupId", setupId);
            setValue(s, Collection.SERVER_INFO.toString(), "testInstance", testInstance);
            // Nothing to repair in a database this version created itself.
            DataRepair.markUpToDate(s);

            logger.debug("INIT_DB complete; scheduling LOAD_CONFIG task");
            schedule(s, LOAD_CONFIG);
        }

    },
    LOAD_CONFIG {
        public void run(ClientSession s, Document taskDoc) {
            logger.info("Running LOAD_CONFIG task");
            ServerStatus status = getServerStatus(s);
            if (status != launching) {
                logger.error("LOAD_CONFIG aborted: expected server status '{}' but found '{}'", launching, status);
                throw new IllegalTaskStatusException("Illegal status for this task: " + status);
            }

            // The coverage settings are not stored: CoverageFilter and AgentFilter read them
            // from the environment at every start, and the pages report them from there. A
            // copy written here at first launch only ever showed what the configuration had
            // once been.
            logger.debug("LOAD_CONFIG complete; scheduling LOAD_SETTING task");
            schedule(s, LOAD_SETTING);
        }

    },
    LOAD_SETTING {
        public void run(ClientSession s, Document taskDoc) throws Exception {
            logger.info("Running LOAD_SETTING task");
            ServerStatus status = getServerStatus(s);
            if (status != launching) {
                logger.error("LOAD_SETTING aborted: expected server status '{}' but found '{}'", launching, status);
                throw new IllegalTaskStatusException("Illegal status for this task: " + status);
            }

            NanopubSetting settingNp = Utils.getSetting();
            String settingId = TrustyUriUtils.getArtifactCode(settingNp.getNanopub().getUri().stringValue());
            logger.info("Loading setting nanopub {}", settingId);
            // Stored on a session of its own, outside this task's transaction: loadNanopub takes a
            // duplicate key as "stored already" and carries on, but inside a transaction that
            // error aborts the transaction, and every retry would fail the same way (issue #238).
            // Storing it twice is harmless, so a retry of this task is unaffected.
            try (ClientSession loadSession = RegistryDB.getClient().startSession()) {
                loadNanopub(loadSession, settingNp.getNanopub());
            }
            setValue(s, Collection.SETTING.toString(), "original", settingId);
            setValue(s, Collection.SETTING.toString(), "current", settingId);

            List<Document> bootstrapServices = new ArrayList<>();
            for (IRI i : settingNp.getBootstrapServices()) {
                bootstrapServices.add(new Document("_id", i.stringValue()));
            }
            logger.info("Setting {} bootstrap service(s) from the setting nanopub: {}", bootstrapServices.size(), bootstrapServices);
            // potentially currently hardcoded in the nanopub lib
            setValue(s, Collection.SETTING.toString(), "bootstrap-services", bootstrapServices);

            boolean performFullLoad = !"false".equals(Utils.getEnv("REGISTRY_PERFORM_FULL_LOAD", null));
            if (performFullLoad) {
                logger.debug("REGISTRY_PERFORM_FULL_LOAD not disabled; scheduling LOAD_FULL task");
                schedule(s, LOAD_FULL);
            } else {
                logger.info("REGISTRY_PERFORM_FULL_LOAD=false; skipping LOAD_FULL task");
            }

            logger.debug("LOAD_SETTING complete; transitioning server status to '{}' and scheduling INIT_COLLECTIONS", coreLoading);
            setServerStatus(s, coreLoading);
            schedule(s, INIT_COLLECTIONS);
        }
    },
    INIT_COLLECTIONS {

        // DB read from: setting
        // DB write to:  nanopubs
        // This state is periodically executed
        /**
         * Prepares the ground for a trust state cycle: resets the loading
         * collections, creates their indexes, and fetches the agent intro
         * collection into the local nanopub store.
         *
         * <p>
         * Everything here is either a catalog operation or network I/O, so this
         * task cannot be transactional. It deliberately holds no derived
         * writes: those live in {@link #SEED_TRUST_STATE}, which runs
         * afterwards and, because the intro collection is local by then, needs
         * neither (issue #128).
         */
        public void run(ClientSession s, Document taskDoc) throws Exception {
            logger.info("Running INIT_COLLECTIONS task");
            ServerStatus status = getServerStatus(s);
            if (status != coreLoading && status != updating) {
                logger.error("INIT_COLLECTIONS aborted: expected server status 'coreLoading' or 'updating' but found '{}'", status);
                throw new IllegalTaskStatusException("Illegal status for this task: " + status);
            }

            // A cycle always builds its staging collections from scratch, so anything still there
            // is a half-built cycle left by an interrupted run and has to go before SEED_TRUST_STATE
            // starts inserting (issue #50). Done outside the transaction, as dropping a collection
            // is a DDL operation; it is idempotent, so a retry of this task is unaffected, and it
            // is what keeps such a retry from colliding with the fixed keys that task seeds under.
            dropLoadingCollections();

            IndexInitializer.initLoadingCollections(s);

            // Read through Utils rather than System.getenv so tests can reach this branch; the two
            // are equivalent in production, where the env reader delegates to System::getenv.
            boolean trustCalculation = !"false".equals(Utils.getEnv("REGISTRY_ENABLE_TRUST_CALCULATION", null));
            if (trustCalculation) {
                // Pull the agent intro collection into the nanopub store now, so that the seeding
                // below it resolves the index locally and stays off the network.
                String agentIntroCollectionUri = Utils.getSetting().getAgentIntroCollection().stringValue();
                logger.info("Retrieving base agent intro collection: {}", agentIntroCollectionUri);
                loadNanopub(s, NanopubLoader.retrieveNanopub(s, agentIntroCollectionUri));
                if (NanopubLoader.retrieveLocalNanopub(s, agentIntroCollectionUri) == null) {
                    // retrieveNanopub returns the nanopub even when loadNanopub declined to store
                    // it (size or triple count limits), which would send SEED_TRUST_STATE to the
                    // network from inside its transaction. Fail here instead, where retrying is free.
                    throw new RuntimeException("Agent intro collection could not be stored locally: " + agentIntroCollectionUri);
                }
            } else {
                logger.info("Trust calculation disabled (REGISTRY_ENABLE_TRUST_CALCULATION=false); not retrieving the agent intro collection");
            }

            // Pass the decision on rather than re-reading the environment, so that both halves of
            // the cycle are seeded from one observation of the flag.
            schedule(s, SEED_TRUST_STATE.with("trustCalculation", trustCalculation));
        }

        @Override
        public boolean runAsTransaction() {
            // Drops and indexes the _loading collections, which is DDL, and fetches the agent
            // intro collection over the network. Neither is permitted or bounded inside a
            // transaction; the writes that follow from them are in SEED_TRUST_STATE. See #128.
            return false;
        }

    },
    SEED_TRUST_STATE {

        // DB read from: nanopubs, setting (accounts and lists without trust calculation)
        // DB write to:  trustPaths, endorsements, accounts
        /**
         * Seeds the loading collections for a fresh cycle, from data that
         * {@link #INIT_COLLECTIONS} has already made local. Transactional: a
         * run that fails is rolled back and run again, rather than half-applied
         * (issues #128 and #238).
         */
        public void run(ClientSession s, Document taskDoc) throws Exception {
            logger.info("Running SEED_TRUST_STATE task");

            if (!taskDoc.getBoolean("trustCalculation", true)) {
                logger.info("Trust calculation disabled; seeding explicit pubkeys and skipping to FINALIZE_TRUST_STATE");
                for (Map.Entry<String, Integer> entry : AgentFilter.getExplicitPubkeys().entrySet()) {
                    String pubkeyHash = entry.getKey();
                    int quota = entry.getValue();
                    Document account = new Document("agent", "")
                            .append("pubkey", pubkeyHash)
                            .append("depth", 0)
                            .append("quota", quota);
                    if (!has(s, "accounts_loading", new Document("pubkey", pubkeyHash))) {
                        // Staged as DETERMINE_UPDATES stages an approved account, so that one
                        // LOAD_FULL has loaded stays 'loaded'. Seeded as 'toLoad' on every cycle,
                        // all of them were that again after every release, which replaces what
                        // LOAD_FULL made of them, and an account in 'toLoad' is left out of the
                        // published trust state: none was ever published (issue #241).
                        insert(s, "accounts_loading", stageApprovedAccount(s, account));
                        logger.debug("Seeded explicit pubkey as account: {} (quota={}, status={})", pubkeyHash, quota, account.getString("status"));
                    }
                }
                recordAccountsNewlyToLoad(s);
                scheduleUnlessQueued(s, FINALIZE_TRUST_STATE.asDocument());
                return;
            }

            // On a MongoDB that cannot run transactions, this task's writes are not rolled back
            // when it fails, and it is then run again (issue #238). Every write below therefore
            // copes with finding what an interrupted run wrote already: the root trust path is
            // written again unchanged, and the endorsements and the root account are only
            // inserted if they are missing.

            logger.debug("Inserting root trust path entry for base agent");
            // since this may take long, we start with postfix "_loading"
            // and only at completion it's changed to trustPath, endorsements, accounts
            collection("trustPaths_loading").replaceOne(s,
                    new Document("_id", "$"),
                    new Document("_id", "$")
                            .append("sorthash", "")
                            .append("agent", "$")
                            .append("pubkey", "$")
                            .append("depth", 0)
                            .append("ratio", 1.0d)
                            .append("type", "extended"),
                    new ReplaceOptions().upsert(true));

            String agentIntroCollectionUri = Utils.getSetting().getAgentIntroCollection().stringValue();
            // Strictly local: INIT_COLLECTIONS has already stored this and verified it is here, so
            // this must not fall back to the network the way retrieveNanopub would.
            Nanopub agentIndexNp = NanopubLoader.retrieveLocalNanopub(s, agentIntroCollectionUri);
            if (agentIndexNp == null) {
                throw new RuntimeException("Agent intro collection is not available locally: " + agentIntroCollectionUri);
            }
            NanopubIndex agentIndex = IndexUtils.castToIndex(agentIndexNp);
            String currentSetting = getValue(s, Collection.SETTING.toString(), "current").toString();
            for (IRI el : agentIndex.getElements()) {
                String declarationAc = TrustyUriUtils.getArtifactCode(el.stringValue());
                Validate.notNull(declarationAc);

                collection("endorsements_loading").updateOne(s,
                        new Document("agent", "$")
                                .append("pubkey", "$")
                                .append("endorsedNanopub", declarationAc)
                                .append("source", currentSetting),
                        new Document("$setOnInsert", new Document("status", toRetrieve.getValue())),
                        new UpdateOptions().upsert(true));

            }
            collection("accounts_loading").updateOne(s,
                    new Document("agent", "$").append("pubkey", "$"),
                    new Document("$setOnInsert", new Document("status", visited.getValue()).append("depth", 0)),
                    new UpdateOptions().upsert(true));

            logger.info("Starting iteration at depth 0");
            scheduleUnlessQueued(s, LOAD_DECLARATIONS.with("depth", 1));
        }

        // At the end of this task, the base agent is initialized:
        // ------------------------------------------------------------
        //
        //	      $$$$ ----endorses----> [intro]
        //	      base                (to-retrieve)
        //	      $$$$
        //	    (visited)
        //
        //	      [0] trust path
        //
        // ------------------------------------------------------------
        // Only one endorses-link to an introduction is shown here,
        // but there are typically several.
    },
    LOAD_DECLARATIONS {

        // In general, we have at this point accounts with
        // endorsement links to unvisited agent introductions:
        // ------------------------------------------------------------
        //
        //         o      ----endorses----> [intro]
        //    --> /#\  /o\___            (to-retrieve)
        //        / \  \_/^^^
        //         (visited)
        //
        //    ========[X] trust path
        //
        // ------------------------------------------------------------
        // DB read from: endorsements, trustEdges, accounts
        // DB write to:  endorsements, trustEdges, accounts
        public void run(ClientSession s, Document taskDoc) {

            int depth = taskDoc.getInteger("depth");
            logger.info("Running LOAD_DECLARATIONS task at depth {}", depth);
            Set<String> bootstrapSettings = getBootstrapSettingAcs(s);

            while (true) {
                Document d = getOne(s, "endorsements_loading",
                        new DbEntryWrapper(toRetrieve).getDocument());
                if (d == null) {
                    break;
                }

                IntroNanopub agentIntro;
                try {
                    agentIntro = getAgentIntro(s, d.getString("endorsedNanopub"));
                } catch (NanopubLoader.NanopubNotFoundException ex) {
                    // An endorsement of a nanopub that was never published, or has not arrived
                    // anywhere yet. Passed over for this cycle, like one of a nanopub that is
                    // no introduction; the next cycle stages the endorsements again. Failing
                    // here would have the task run again right away and fail the same way, with
                    // every other task waiting behind it.
                    logger.warn("Discarding endorsement {}: referenced nanopub {} is neither held here nor on a peer",
                            d.get("_id"), d.getString("endorsedNanopub"));
                    set(s, "endorsements_loading", d.append("status", discarded.getValue()));
                    continue;
                }
                if (agentIntro != null) {
                    String agentId = agentIntro.getUser().stringValue();
                    // foaf:name + dct:created of the intro nanopub. Same name applies to every
                    // KeyDeclaration in the intro, so resolve once outside the inner loop.
                    String introName = Utils.extractIntroName(agentIntro);
                    Calendar introCreatedCal = getIntroCreationTime(agentIntro.getNanopub());
                    Date introCreatedAt = (introCreatedCal == null) ? null : introCreatedCal.getTime();
                    // The authorizing introduction for this (agent, pubkey): it carries the
                    // KeyDeclaration for the pubkey. Recorded alongside the name and kept in sync
                    // with it (see introTakesPrecedence), so it reflects one authorizing intro —
                    // the name-winning one — not the complete set of intros for this account.
                    String introNp = agentIntro.getNanopub().getUri().stringValue();
                    // The key the introduction is signed with. A key it declares and is signed
                    // with is one the agent has shown to hold, which decides between several
                    // claimants of a key in ASSIGN_PUBKEYS.
                    String introSigningPubkey = signingPubkeyHash(agentIntro.getNanopub());

                    for (KeyDeclaration kd : agentIntro.getKeyDeclarations()) {
                        String sourceAgent = d.getString("agent");
                        Validate.notNull(sourceAgent);
                        String sourcePubkey = d.getString("pubkey");
                        Validate.notNull(sourcePubkey);
                        String sourceAc = d.getString("source");
                        Validate.notNull(sourceAc);
                        String agentPubkey = Utils.getHash(kd.getPublicKeyString());
                        Validate.notNull(agentPubkey);
                        Document trustEdge = new Document("fromAgent", sourceAgent)
                                .append("fromPubkey", sourcePubkey)
                                .append("toAgent", agentId)
                                .append("toPubkey", agentPubkey)
                                .append("source", sourceAc);
                        boolean invalidated;
                        Document storedEdge = collection("trustEdges").find(s, trustEdge).first();
                        if (storedEdge == null) {
                            invalidated = RegistryDB.isTrustEdgeSourceInvalidated(s, sourceAc, sourcePubkey);
                            if (invalidated) {
                                logger.info("Trust edge from {}/{} to {}/{} is invalidated by source {}", sourceAgent, sourcePubkey, agentId, agentPubkey, sourceAc);
                            }
                            insert(s, "trustEdges", trustEdge.append("invalidated", invalidated));
                        } else {
                            invalidated = storedEdge.getBoolean("invalidated", false);
                        }
                        // Counts only over an edge the trust calculation follows, as the
                        // account's trust paths do: an endorsement that was retracted shows
                        // nothing about the introduction it named.
                        boolean signedWithDeclaredKey = agentPubkey.equals(introSigningPubkey)
                                && isFollowedTrustEdge(invalidated, sourceAc, bootstrapSettings);

                        Document agent = new Document("agent", agentId).append("pubkey", agentPubkey);
                        Document existing = collection("accounts_loading").find(s, agent).first();
                        if (existing == null) {
                            agent.append("status", seen.getValue())
                                    .append("depth", depth)
                                    .append("name", introName)
                                    .append("nameCreatedAt", introCreatedAt)
                                    .append("introNanopub", introNp);
                            if (signedWithDeclaredKey) {
                                agent.append(INTRO_SIGNED_WITH_KEY, true);
                            }
                            insert(s, "accounts_loading", agent);
                        } else {
                            boolean changed = false;
                            if (introTakesPrecedence(introName, introCreatedAt, introNp, existing)) {
                                // Name, timestamp and introduction always come from the same one
                                // introduction, the one introTakesPrecedence ranks first.
                                existing.append("name", introName)
                                        .append("nameCreatedAt", introCreatedAt)
                                        .append("introNanopub", introNp);
                                changed = true;
                            }
                            if (signedWithDeclaredKey && !existing.getBoolean(INTRO_SIGNED_WITH_KEY, false)) {
                                // Any one such introduction is enough, whichever of the
                                // account's introductions gives it its name.
                                existing.append(INTRO_SIGNED_WITH_KEY, true);
                                changed = true;
                            }
                            if (changed) {
                                set(s, "accounts_loading", existing);
                            }
                        }
                    }

                    set(s, "endorsements_loading", d.append("status", retrieved.getValue()));
                } else {
                    logger.debug("Discarding endorsement {}: referenced nanopub {} is not a valid agent intro", d.get("_id"), d.getString("endorsedNanopub"));
                    set(s, "endorsements_loading", d.append("status", discarded.getValue()));
                }
            }
            logger.info("LOAD_DECLARATIONS at depth {} complete.", depth);
            schedule(s, EXPAND_TRUST_PATHS.with("depth", depth));
        }

        // At the end of this step, the key declarations in the agent
        // introductions are loaded and the corresponding trust edges
        // established:
        // ------------------------------------------------------------
        //
        //        o      ----endorses----> [intro]
        //   --> /#\  /o\___                o
        //       / \  \_/^^^ ---trusts---> /#\  /o\___
        //        (visited)                / \  \_/^^^
        //                                   (seen)
        //
        //   ========[X] trust path
        //
        // ------------------------------------------------------------
        // Only one trust edge per introduction is shown here, but
        // there can be several.
        @Override
        public boolean runAsTransaction() {
            // Retrieves an agent intro over the network for every pending endorsement, each with
            // up to ten retries, which would exceed MongoDB's transaction timeout. See #128.
            return false;
        }

    },
    EXPAND_TRUST_PATHS {

        // DB read from: accounts, trustPaths, trustEdges
        // DB write to:  accounts, trustPaths
        public void run(ClientSession s, Document taskDoc) {

            int depth = taskDoc.getInteger("depth");
            logger.info("Running EXPAND_TRUST_PATHS task at depth {}", depth);

            while (true) {
                Document d = getOne(s, "accounts_loading",
                        new Document("status", visited.getValue())
                                .append("depth", depth - 1)
                );
                if (d == null) {
                    break;
                }

                String agentId = d.getString("agent");
                Validate.notNull(agentId);
                String pubkeyHash = d.getString("pubkey");
                Validate.notNull(pubkeyHash);

                // This task's writes are not rolled back when it fails, and it is then run again
                // (issue #238). A run that got as far as marking this account's trust path as
                // 'primary' has handed out its ratio and inserted the child paths already. Doing
                // it again would expand the next of the account's paths, or, if it has no other,
                // move the account on to the next depth without ever expanding it. So only the
                // last step is left to do. Nothing else marks a path at this depth as 'primary'.
                if (has(s, "trustPaths_loading",
                        new Document("agent", agentId).append("pubkey", pubkeyHash).append("type", "primary").append("depth", depth - 1))) {
                    logger.info("Account {}/{} was expanded by an interrupted run; marking it as expanded", agentId, pubkeyHash);
                    set(s, "accounts_loading", d.append("status", expanded.getValue()));
                    continue;
                }

                Document trustPath = frontierTrustPath(s, agentId, pubkeyHash, depth - 1);

                if (trustPath == null) {
                    // Check it again in next iteration:
                    set(s, "accounts_loading", d.append("depth", depth));
                } else {
                    // Only first matching trust path is considered

                    Map<String, Document> newPaths = new HashMap<>();
                    Map<String, Set<String>> pubkeySets = new HashMap<>();
                    String currentSetting = getValue(s, Collection.SETTING.toString(), "current").toString();

                    try (MongoCursor<Document> edgeCursor = get(s, "trustEdges",
                            trustEdgeFilter(agentId, pubkeyHash, getBootstrapSettingAcs(s))
                    )) {
                        while (edgeCursor.hasNext()) {
                            Document e = edgeCursor.next();

                            String agent = e.getString("toAgent");
                            Validate.notNull(agent);
                            String pubkey = e.getString("toPubkey");
                            Validate.notNull(pubkey);
                            String pathId = trustPath.getString("_id") + " " + agent + "|" + pubkey;
                            newPaths.put(pathId,
                                    new Document("_id", pathId)
                                            .append("sorthash", Utils.getHash(currentSetting + " " + pathId))
                                            .append("agent", agent)
                                            .append("pubkey", pubkey)
                                            .append("depth", depth)
                                            .append("type", "extended")
                            );
                            if (!pubkeySets.containsKey(agent)) {
                                pubkeySets.put(agent, new HashSet<>());
                            }
                            pubkeySets.get(agent).add(pubkey);
                        }
                    }
                    for (String pathId : newPaths.keySet()) {
                        Document pd = newPaths.get(pathId);
                        // first divide by agents; then for each agent, divide by number of pubkeys:
                        double newRatio = (trustPath.getDouble("ratio") * (1 - SELF_SHARE)) / pubkeySets.size() / pubkeySets.get(pd.getString("agent")).size();
                        // Replaced, not inserted: an interrupted run may have inserted some of
                        // these already, and the parent's ratio they come from is still the same.
                        collection("trustPaths_loading").replaceOne(s, new Document("_id", pathId),
                                pd.append("ratio", newRatio), new ReplaceOptions().upsert(true));
                        // An account that LOAD_CORE skipped at an earlier depth, for a path below
                        // MIN_TRUST_PATH_RATIO or for having no path there, is considered again at
                        // this depth now that it has a path here: IDEBT's frontier at a depth takes
                        // every account its paths of that depth reach that has not been expanded
                        // (issue #124). Done before the parent's path is marked as expanded, so a
                        // run that is interrupted and run again has not left any out.
                        collection("accounts_loading").updateOne(s,
                                new Document("agent", pd.getString("agent"))
                                        .append("pubkey", pd.getString("pubkey"))
                                        .append("status", skipped.getValue()),
                                new Document("$set", new Document("status", seen.getValue()).append("depth", depth)));
                    }
                    // Retain only the self share of the ratio; the rest was distributed to the children
                    double retainedRatio = trustPath.getDouble("ratio") * SELF_SHARE;
                    set(s, "trustPaths_loading", trustPath.append("type", "primary").append("ratio", retainedRatio));
                    set(s, "accounts_loading", d.append("status", expanded.getValue()));
                }
            }
            logger.info("EXPAND_TRUST_PATHS at depth {} complete.", depth);
            scheduleUnlessQueued(s, LOAD_CORE.with("depth", depth).append("load-count", 0));
        }

        @Override
        public boolean runAsTransaction() {
            // Goes through every account of a depth, which takes seconds and grows with the
            // network, towards MongoDB's time limit for a transaction. A run that fails is
            // completed by the next one instead (see above, issue #238).
            return false;
        }

        // At the end of this step, trust paths are updated to include
        // the new accounts:
        // ------------------------------------------------------------
        //
        //         o      ----endorses----> [intro]
        //    --> /#\  /o\___                o
        //        / \  \_/^^^ ---trusts---> /#\  /o\___
        //        (expanded)                / \  \_/^^^
        //                                    (seen)
        //
        //    ========[X]=====================[X+1] trust path
        //
        // ------------------------------------------------------------
        // Only one trust path is shown here, but they branch out if
        // several trust edges are present.
    },
    LOAD_CORE {

        // From here on, we refocus on the head of the trust paths:
        // ------------------------------------------------------------
        //
        //         o
        //    --> /#\  /o\___
        //        / \  \_/^^^
        //          (seen)
        //
        //    ========[X] trust path
        //
        // ------------------------------------------------------------
        // DB read from: accounts, trustPaths, endorsements, lists, listEntries, nanopubs
        // DB write to:  accounts, endorsements, lists
        public void run(ClientSession s, Document taskDoc) {

            int depth = taskDoc.getInteger("depth");
            int loadCount = taskDoc.getInteger("load-count");

            Document agentAccount = getOne(s, "accounts_loading",
                    new Document("depth", depth).append("status", seen.getValue()));
            final String agentId;
            final String pubkeyHash;
            final Document trustPath;
            if (agentAccount != null) {
                agentId = agentAccount.getString("agent");
                Validate.notNull(agentId);
                pubkeyHash = agentAccount.getString("pubkey");
                Validate.notNull(pubkeyHash);
                trustPath = frontierTrustPath(s, agentId, pubkeyHash, depth);
            } else {
                agentId = null;
                pubkeyHash = null;
                trustPath = null;
            }

            if (agentAccount == null) {
                logger.info("LOAD_CORE at depth {} complete: {} account(s) processed", depth, loadCount);
                schedule(s, FINISH_ITERATION.with("depth", depth).append("load-count", loadCount));
            } else if (trustPath == null) {
                logger.debug("Account {}/{} has no trust path at depth {}; marking skipped", agentId, pubkeyHash, depth);
                // Account was seen but has no trust path at this depth (e.g. it was only reached
                // over an invalidated trust edge); skip it. Like an account skipped for a low
                // ratio, it is considered again if a later depth gives it a path (see
                // EXPAND_TRUST_PATHS).
                set(s, "accounts_loading", agentAccount.append("status", skipped.getValue()));
                schedule(s, LOAD_CORE.with("depth", depth).append("load-count", loadCount));
            } else if (trustPath.getDouble("ratio") < MIN_TRUST_PATH_RATIO) {
                logger.debug("Pubkey {}: trust path ratio {} below minimum {}; skipping core load, marking encountered", pubkeyHash, trustPath.getDouble("ratio"), MIN_TRUST_PATH_RATIO);
                // Tested on the account's best path at this depth (frontierTrustPath). A path at a
                // later depth can carry more ratio than this one, and the account is then
                // considered again (see EXPAND_TRUST_PATHS).
                set(s, "accounts_loading", agentAccount.append("status", skipped.getValue()));
                Document d = new Document("pubkey", pubkeyHash).append("type", INTRO_TYPE_HASH);
                if (!has(s, "lists", d)) {
                    insert(s, "lists", d.append("status", encountered.getValue()));
                }
                schedule(s, LOAD_CORE.with("depth", depth).append("load-count", loadCount + 1));
            } else {
                logger.info("Pubkey {}: loading core (intro + endorsements) at depth {}", pubkeyHash, depth);
                // TODO check intro limit
                Document introList = new Document()
                        .append("pubkey", pubkeyHash)
                        .append("type", INTRO_TYPE_HASH)
                        .append("status", loading.getValue());
                if (!has(s, "lists", new Document("pubkey", pubkeyHash).append("type", INTRO_TYPE_HASH))) {
                    insert(s, "lists", introList);
                }

                // The peer's lists only add to what this registry holds: fetched from where this
                // registry's own copy of a list ends, and loaded. The endorsements are read from
                // the registry's own list afterwards (see stageEndorsements), so that a peer that
                // lacks some of them, being behind or stale, delays new ones but removes none
                // (issue #265).
                String introChecksums = buildChecksumFallbacks(s, pubkeyHash, INTRO_TYPE_HASH);
                try (var stream = NanopubLoader.retrieveNanopubsFromPeers(INTRO_TYPE_HASH, pubkeyHash, introChecksums)) {
                    NanopubLoader.loadStreamInParallel(stream, np -> {
                        try (ClientSession ws = RegistryDB.getClient().startSession()) {
                            loadNanopub(ws, np, pubkeyHash, INTRO_TYPE);
                        }
                    });
                }

                // By pubkey and type, not with set(), which goes by the _id of the document: a list
                // that was there already, as encountered or left as loading by a run that failed,
                // has none in the document built here, and would keep its status.
                collection("lists").updateOne(s, new Document("pubkey", pubkeyHash).append("type", INTRO_TYPE_HASH),
                        new Document("$set", new Document("status", loaded.getValue())));
                logger.debug("Pubkey {}: intro list loaded", pubkeyHash);

                // TODO check endorsement limit
                Document endorseList = new Document()
                        .append("pubkey", pubkeyHash)
                        .append("type", ENDORSE_TYPE_HASH)
                        .append("status", loading.getValue());
                if (!has(s, "lists", new Document("pubkey", pubkeyHash).append("type", ENDORSE_TYPE_HASH))) {
                    insert(s, "lists", endorseList);
                }

                String endorseChecksums = buildChecksumFallbacks(s, pubkeyHash, ENDORSE_TYPE_HASH);
                try (var stream = NanopubLoader.retrieveNanopubsFromPeers(ENDORSE_TYPE_HASH, pubkeyHash, endorseChecksums)) {
                    NanopubLoader.loadStreamInParallel(stream, np -> {
                        try (ClientSession ws = RegistryDB.getClient().startSession()) {
                            loadNanopub(ws, np, pubkeyHash, ENDORSE_TYPE);
                        }
                    });
                }
                logger.debug("Pubkey {}: endorsement list loaded", pubkeyHash);

                stageEndorsements(s, agentId, pubkeyHash);

                collection("lists").updateOne(s, new Document("pubkey", pubkeyHash).append("type", ENDORSE_TYPE_HASH),
                        new Document("$set", new Document("status", loaded.getValue())));

                Document df = new Document("pubkey", pubkeyHash).append("type", "$");
                if (!has(s, "lists", df)) {
                    insert(s, "lists",
                            df.append("status", encountered.getValue()));
                }

                set(s, "accounts_loading", agentAccount.append("status", visited.getValue()));

                schedule(s, LOAD_CORE.with("depth", depth).append("load-count", loadCount + 1));
            }

        }

        // At the end of this step, we have added new endorsement
        // links to yet-to-retrieve agent introductions:
        // ------------------------------------------------------------
        //
        //         o      ----endorses----> [intro]
        //    --> /#\  /o\___            (to-retrieve)
        //        / \  \_/^^^
        //         (visited)
        //
        //    ========[X] trust path
        //
        // ------------------------------------------------------------
        // Only one endorsement is shown here, but there are typically
        // several.
        @Override
        public boolean runAsTransaction() {
            // Streams intros and endorsements from peers, and loads them through worker threads
            // that each open their own session. Neither can join a transaction. See #128.
            return false;
        }

    },
    FINISH_ITERATION {
        public void run(ClientSession s, Document taskDoc) {

            int depth = taskDoc.getInteger("depth");
            int loadCount = taskDoc.getInteger("load-count");

            if (loadCount == 0) {
                logger.info("No new cores loaded; finishing iteration");
                schedule(s, CALCULATE_TRUST_SCORES);
            } else if (depth == MAX_TRUST_PATH_DEPTH) {
                logger.info("Maximum depth reached: {}", depth);
                schedule(s, CALCULATE_TRUST_SCORES);
            } else {
                logger.info("Progressing iteration at depth {}", depth + 1);
                schedule(s, LOAD_DECLARATIONS.with("depth", depth + 1));
            }

        }

    },
    CALCULATE_TRUST_SCORES {

        // DB read from: accounts, trustPaths
        // DB write to:  accounts
        public void run(ClientSession s, Document taskDoc) {
            logger.info("Running CALCULATE_TRUST_SCORES task");

            // Each account is written once, with everything computed for it, and is then no
            // longer 'expanded'. The trust paths it is computed from are not written here. So a
            // run that follows a failed one picks up where that one stopped (issue #238).
            Map<QuotaGrant.Target, Integer> granted = QuotaGrant.readGranted(s);
            while (true) {
                Document d = getOne(s, "accounts_loading", new Document("status", expanded.getValue()));
                if (d == null) {
                    break;
                }

                List<Document> trustPaths = new ArrayList<>();
                try (MongoCursor<Document> cursor = collection("trustPaths_loading").find(s,
                        new Document("agent", d.get("agent").toString()).append("pubkey", d.get("pubkey").toString())
                ).cursor()) {
                    while (cursor.hasNext()) {
                        trustPaths.add(cursor.next());
                    }
                }
                // Ordered by depth, then by the ratio that actually counts (so the primary path
                // leads its depth group), then by sorthash to make the independent-path count
                // deterministic:
                trustPaths.sort(Comparator.comparingInt((Document p) -> p.getInteger("depth"))
                        .thenComparing(Comparator.comparingDouble(Task::effectiveRatio).reversed())
                        .thenComparing(p -> p.getString("sorthash")));
                double ratio = 0.0;
                Map<String, Boolean> seenPathElements = new HashMap<>();
                int pathCount = 0;
                for (Document trustPath : trustPaths) {
                    ratio += effectiveRatio(trustPath);
                    boolean independentPath = true;
                    String[] pathElements = trustPath.getString("_id").split(" ");
                    // Iterate over path elements, ignoring first (root) and last (this agent/pubkey):
                    for (int i = 1; i < pathElements.length - 1; i++) {
                        String p = pathElements[i];
                        if (seenPathElements.containsKey(p)) {
                            independentPath = false;
                            break;
                        }
                        seenPathElements.put(p, true);
                    }
                    if (independentPath) {
                        pathCount += 1;
                    }
                }
                double rawQuota = GLOBAL_QUOTA * ratio;
                int quota = (int) rawQuota;
                if (rawQuota < MIN_USER_QUOTA) {
                    quota = MIN_USER_QUOTA;
                } else if (rawQuota > MAX_USER_QUOTA) {
                    quota = MAX_USER_QUOTA;
                }
                // An explicitly configured quota wins over the computed one, as it does in
                // AgentFilter.getQuota. Applying it here too keeps the number this registry
                // enforces the same as the one it records, publishes and shows on its pages.
                // A granted quota (issue #220) sits in between: it overrides the computed one
                // but yields to the operator's own configuration. A grant names the account,
                // agent and pubkey, and is only ever applied here, to an account the trust
                // network reached: it sets a quota and approves nothing.
                String pubkeyHash = d.get("pubkey").toString();
                Integer explicitQuota = AgentFilter.getExplicitQuota(pubkeyHash);
                QuotaGrant.Target account = new QuotaGrant.Target(d.get("agent").toString(), pubkeyHash);
                Integer grantedQuota = granted.get(account);
                if (explicitQuota != null) {
                    quota = explicitQuota;
                } else if (grantedQuota != null) {
                    quota = grantedQuota;
                }
                d.append("status", processed.getValue())
                        .append("ratio", ratio)
                        .append("pathCount", pathCount)
                        .append("quota", quota);
                set(s, "accounts_loading", d);
            }
            // A grant waiting for its account to be approved is in order, and one with a
            // mistyped agent or key looks exactly the same: say which ones found no account.
            // Looked up rather than noted along the way, so that the accounts an earlier, failed
            // run processed count too.
            for (QuotaGrant.Target target : granted.keySet()) {
                if (!has(s, "accounts_loading", new Document("agent", target.agent())
                        .append("pubkey", target.pubkeyHash()).append("status", processed.getValue()))) {
                    logger.info("Quota grant for agent {} with pubkey {} applies to no account the trust network reaches",
                            target.agent(), target.pubkeyHash());
                }
            }
            logger.info("CALCULATE_TRUST_SCORES complete");
            scheduleUnlessQueued(s, AGGREGATE_AGENTS.asDocument());
        }

        @Override
        public boolean runAsTransaction() {
            // Goes through every account, which takes seconds and grows with the network,
            // towards MongoDB's time limit for a transaction. A run that fails is completed by
            // the next one instead (see above, issue #238).
            return false;
        }

    },
    AGGREGATE_AGENTS {

        // DB read from: accounts, agents
        // DB write to:  accounts, agents
        public void run(ClientSession s, Document taskDoc) {
            logger.info("Running AGGREGATE_AGENTS task");

            while (true) {
                Document a = getOne(s, "accounts_loading", new Document("status", processed.getValue()));
                if (a == null) {
                    break;
                }

                String agent = a.get("agent").toString();
                // The agent's accounts that a failed run has marked 'aggregated' already count as
                // well: marking them all is several writes, and a failed run can stop half-way.
                Document agentAccountsFilter = new Document("agent", agent).append("status",
                        new Document("$in", List.of(processed.getValue(), aggregated.getValue())));
                int count = 0;
                int pathCountSum = 0;
                double totalRatio = 0.0d;
                // Canonical-name resolution across the agent's approved keys: pick the
                // row with MAX(ratio); ties broken on lex-min name for determinism.
                // Per-(agent, pubkey) name was already chosen by LOAD_ENDORSEMENTS as
                // "latest declaring intro wins"; this layer just folds across keys.
                String chosenName = null;
                double chosenRatio = Double.NEGATIVE_INFINITY;
                try (MongoCursor<Document> agentAccounts = collection("accounts_loading").find(s, agentAccountsFilter).cursor()) {
                    while (agentAccounts.hasNext()) {
                        Document d = agentAccounts.next();
                        count++;
                        pathCountSum += d.getInteger("pathCount");
                        double r = d.getDouble("ratio");
                        totalRatio += r;
                        String n = d.getString("name");
                        if (n != null && (r > chosenRatio
                                || (r == chosenRatio && (chosenName == null || n.compareTo(chosenName) < 0)))) {
                            chosenName = n;
                            chosenRatio = r;
                        }
                    }
                }
                // The agent first and its accounts after, and replaced rather than inserted: a run
                // that follows a failed one then finds the accounts still to mark and writes the
                // agent again, instead of failing on it or leaving it out (issue #238).
                collection("agents_loading").replaceOne(s, new Document("agent", agent),
                        new Document("agent", agent)
                                .append("status", processed.getValue())
                                .append("accountCount", count)
                                .append("avgPathCount", (double) pathCountSum / count)
                                .append("totalRatio", totalRatio)
                                .append("name", chosenName),
                        new ReplaceOptions().upsert(true));
                collection("accounts_loading").updateMany(s,
                        new Document("agent", agent).append("status", processed.getValue()),
                        new Document("$set", new DbEntryWrapper(aggregated).getDocument()));
            }
            logger.info("AGGREGATE_AGENTS complete");
            scheduleUnlessQueued(s, ASSIGN_PUBKEYS.asDocument());

        }

        @Override
        public boolean runAsTransaction() {
            // Goes through every agent, which takes seconds and grows with the network, towards
            // MongoDB's time limit for a transaction. A run that fails is completed by the next
            // one instead (see above, issue #238).
            return false;
        }

    },
    ASSIGN_PUBKEYS {

        // DB read from: accounts
        // DB write to:  accounts
        public void run(ClientSession s, Document taskDoc) {
            logger.info("Running ASSIGN_PUBKEYS task");
            int approvedCount = 0;
            int contestedCount = 0;
            int decidedCount = 0;

            // A pubkey is approved if exactly one of the accounts that claim it has a trust path,
            // and contested if more than one has, as in IDEBT (A_k is the set of agents a trust
            // path reaches with key k). Accounts that claim it without a path, such as one reached
            // only over an invalidated edge, take no part and keep their status (issue #256).
            // One exception to IDEBT: if exactly one of several claimants with a path has an
            // endorsed introduction that is signed with the key, which only the holder of the key
            // can make, the key is that claimant's and only the others are contested. Without
            // it, any account with a trust path could take a key out of approval by declaring it
            // as its own. The key's holder is approved as it would be alone: not if its core was
            // never loaded, for a path below the minimum ratio. A key with a single claimant is
            // approved as before, whatever its introductions are signed with.
            // The decision depends on which accounts claim the pubkey and have a path, which this
            // task does not change, so a run that follows a failed one decides the same for the
            // pubkeys that one did not finish (issue #238).
            while (true) {
                Document a = getOne(s, "accounts_loading", new DbEntryWrapper(aggregated).getDocument());
                if (a == null) {
                    break;
                }

                String pubkeyHash = a.get("pubkey").toString();
                // The account at hand was expanded, so it has a path. Counted as such without a
                // lookup, it is always among the accounts updated below, which ends the loop.
                String agentId = a.get("agent").toString();
                List<String> claimants = new ArrayList<>(List.of(agentId));
                // The claimants whose own introduction is signed with the key.
                List<String> holders = new ArrayList<>();
                if (a.getBoolean(INTRO_SIGNED_WITH_KEY, false)) {
                    holders.add(agentId);
                }
                for (Document claimant : collection("accounts_loading").find(s,
                        new Document("pubkey", pubkeyHash).append("agent", new Document("$ne", agentId)))) {
                    String agent = claimant.getString("agent");
                    if (has(s, "trustPaths_loading", new Document("agent", agent).append("pubkey", pubkeyHash))) {
                        claimants.add(agent);
                        if (claimant.getBoolean(INTRO_SIGNED_WITH_KEY, false)) {
                            holders.add(agent);
                        }
                    }
                }
                Document claimantsFilter = new Document("pubkey", pubkeyHash).append("agent", new Document("$in", claimants));
                if (claimants.size() == 1) {
                    collection("accounts_loading").updateMany(s, claimantsFilter,
                            new Document("$set", new DbEntryWrapper(approved).getDocument()));
                    approvedCount++;
                } else if (holders.size() == 1) {
                    // The decision depends on the claimants and on what their introductions are
                    // signed with, none of which this task changes, so it comes out the same
                    // whichever claimant a run picks first, and in a run that follows a failed
                    // one. The others are written first: the account at hand may be the holder,
                    // and a run that fails in between must leave it to be picked again.
                    String holder = holders.getFirst();
                    logger.info("Pubkey {} is claimed by {} accounts with a trust path; it goes to {}, the one with an introduction signed with it",
                            pubkeyHash, claimants.size(), holder);
                    List<String> others = new ArrayList<>(claimants);
                    others.remove(holder);
                    collection("accounts_loading").updateMany(s,
                            new Document("pubkey", pubkeyHash).append("agent", new Document("$in", others)),
                            new Document("$set", new DbEntryWrapper(contested).getDocument()));
                    // Only a holder this task would approve alone: one that is 'aggregated', or
                    // 'approved' by a run that failed later. A holder that LOAD_CORE skipped
                    // keeps its status, as an account with a single claim and no more than
                    // that has.
                    long approvedNow = collection("accounts_loading").updateMany(s,
                            new Document("pubkey", pubkeyHash).append("agent", holder)
                                    .append("status", new Document("$in", List.of(aggregated.getValue(), approved.getValue()))),
                            new Document("$set", new DbEntryWrapper(approved).getDocument())).getMatchedCount();
                    if (approvedNow > 0) {
                        approvedCount++;
                    }
                    decidedCount++;
                } else {
                    // None of them has such an introduction, or more than one has: the key
                    // cannot be attributed to either.
                    logger.debug("Pubkey {} is claimed by {} accounts with a trust path, {} of them with an introduction signed with it; marking contested",
                            pubkeyHash, claimants.size(), holders.size());
                    collection("accounts_loading").updateMany(s, claimantsFilter, new Document("$set",
                            new DbEntryWrapper(contested).getDocument()));
                    contestedCount++;
                }
            }
            // The mark has done its work. It is not part of what a registry publishes about an
            // account, so it does not stay on the accounts that go live. Taken off only here, once
            // every pubkey is decided: a run that follows a failed one still finds it.
            collection("accounts_loading").updateMany(s,
                    new Document(INTRO_SIGNED_WITH_KEY, new Document("$exists", true)),
                    new Document("$unset", new Document(INTRO_SIGNED_WITH_KEY, "")));
            logger.info("ASSIGN_PUBKEYS complete: {} approved, {} contested, {} decided between several claimants",
                    approvedCount, contestedCount, decidedCount);
            scheduleUnlessQueued(s, DETERMINE_UPDATES.asDocument());

        }

        @Override
        public boolean runAsTransaction() {
            // Goes through every account, which takes seconds and grows with the network,
            // towards MongoDB's time limit for a transaction. A run that fails is completed by
            // the next one instead (see above, issue #238).
            return false;
        }

    },
    DETERMINE_UPDATES {

        // DB read from: accounts
        // DB write to:  accounts
        public void run(ClientSession s, Document taskDoc) {
            logger.info("Running DETERMINE_UPDATES task");

            // Each account is written once and is then no longer 'approved', so a run that
            // follows a failed one picks up where that one stopped (issue #238).
            // TODO Handle contested accounts properly:
            for (Document d : collection("accounts_loading").find(s,
                    new DbEntryWrapper(approved).getDocument())) {
                set(s, "accounts_loading", stageApprovedAccount(s, d));
            }

            recordAccountsNewlyToLoad(s);
            warnAboutQuotaAuthoritiesNotLoadedInFull(s);
            logger.info("DETERMINE_UPDATES complete");
            scheduleUnlessQueued(s, FINALIZE_TRUST_STATE.asDocument());

        }

        @Override
        public boolean runAsTransaction() {
            // Goes through every approved account, which takes seconds and grows with the
            // network, towards MongoDB's time limit for a transaction. A run that fails is
            // completed by the next one instead (see above, issue #238).
            return false;
        }

    },
    FINALIZE_TRUST_STATE {
        // The trust state hash used to be computed here, from the loading collections. It is now
        // taken in PUBLISH_TRUST_STATE, from the very data that is stored as the snapshot (issue
        // #223), which leaves this task with recording when the calculation finished. It stays a
        // step of its own because a document of it may sit in the queue across an upgrade.
        public void run(ClientSession s, Document taskDoc) {
            logger.info("Running FINALIZE_TRUST_STATE task");
            setValue(s, Collection.SERVER_INFO.toString(), "lastTrustStateUpdate", ZonedDateTime.now().toString());

            schedule(s, RELEASE_DATA);
        }

    },
    RELEASE_DATA {

        /**
         * Publishes the cycle's results by renaming the loading collections
         * over the live ones.
         *
         * <p>
         * Renaming is a catalog operation and cannot run inside a transaction,
         * which is the whole reason this task is separate: everything derived
         * from the renamed collections — the counter, the snapshot, the status
         * transition — is in {@link #PUBLISH_TRUST_STATE}, which runs
         * afterwards and so reads them through a snapshot that already includes
         * them (issue #128).
         */
        public void run(ClientSession s, Document taskDoc) {
            logger.info("Running RELEASE_DATA task (current status: {})", getServerStatus(s));

            // Renaming collections is run outside of a transaction, but is idempotent operation, so can safely be retried if task fails:
            logger.debug("Renaming loading collections into live collections");
            promoteLoadingCollections();

            // What gets published has to be the state this cycle computed. The runner picks the
            // task with the smallest 'not-before' across the trust cycle and the loading chain, so
            // without the line below a LOAD_FULL could run first and move an account on (to
            // 'loaded', or to 'skipped' on a registry that covers only some agents), and the
            // published content, and with it the trust state hash, would depend on that timing
            // (issue #223). This task was the one with the smallest value when it was picked, so
            // one below its own puts the successor ahead of everything queued.
            Long ownNotBefore = taskDoc.getLong("not-before");
            long notBefore = (ownNotBefore == null ? System.currentTimeMillis() : ownNotBefore) - 1;
            schedule(s, PUBLISH_TRUST_STATE.asDocument().append("not-before", notBefore));
        }

        @Override
        public boolean runAsTransaction() {
            // Renames the _loading collections into the live ones, which is DDL and cannot run
            // inside a transaction. See #128. Both the renames and the rescheduling below them are
            // idempotent, which is what PUBLISH_TRUST_STATE's own guard relies on: an interrupted
            // run of this task is re-executed and enqueues that successor a second time.
            return false;
        }

    },
    PUBLISH_TRUST_STATE {

        private static final int TRUST_STATE_SNAPSHOT_RETENTION = 100;

        /**
         * Records the newly released trust state: the trust network hash, and,
         * if what this registry publishes has changed, the trust state hash,
         * the counter, the debug row, the snapshot stored under that hash and
         * the retention pruning; then the server status transition. Every
         * write here is an ordinary document write on collections
         * {@link #RELEASE_DATA} has already renamed into place.
         *
         * <p>
         * The trust state hash is taken over the content of the snapshot
         * itself, so whatever is published is covered by it, and comparing it
         * with the recorded one is all it takes to tell whether there is
         * something new to publish (issue #223).
         *
         * <p>
         * The very first state of a fresh registry is held back: nothing is
         * recorded until a cycle finds the initial full load complete, so
         * consumers never see the near-empty bootstrap state (see below).
         * A changed state is also held back, for one cycle, when the cycle
         * has handed newly approved accounts to the loader and publishing
         * would add no account, so that such an account and the scores it
         * moves are published as one state. Capped accounts whose quota has
         * grown count as handed to the loader as well.
         */
        public void run(ClientSession s, Document taskDoc) {
            ServerStatus status = getServerStatus(s);
            logger.info("Running PUBLISH_TRUST_STATE task (current status: {})", status);

            // The trust network hash says which network this registry computed, whatever it then
            // publishes about it, so it is recorded on every cycle, also while the first trust
            // state is still held back. A registry without trust paths has none, and must not
            // keep showing the one from a time when it had.
            String trustNetworkHash = RegistryDB.calculateTrustNetworkHash(s);
            if (trustNetworkHash == null) {
                collection(Collection.SERVER_INFO.toString()).deleteOne(s, new Document("_id", "trustNetworkHash"));
            } else {
                setValue(s, Collection.SERVER_INFO.toString(), "trustNetworkHash", trustNetworkHash);
            }

            // Read once, and used for both the hash and the snapshot, so the hash is exactly that
            // of the content stored under it (issue #223).
            List<Document> snapshotAccounts = readPublishedAccounts(s);
            List<Document> snapshotEdges = readPublishedEdges(s, snapshotAccounts);
            String newTrustStateHash = RegistryDB.calculateTrustStateHash(snapshotAccounts, snapshotEdges);
            String storedTrustStateHash = (String) getValue(s, Collection.SERVER_INFO.toString(), "trustStateHash");  // null until the first publication
            logger.info("Computed trust state hash {} (published: {}); trust network hash {}", newTrustStateHash, storedTrustStateHash, trustNetworkHash);

            boolean changed = !newTrustStateHash.equals(storedTrustStateHash);
            boolean fullLoad = !"false".equals(Utils.getEnv("REGISTRY_PERFORM_FULL_LOAD", null));
            // Identifies the cycle this run belongs to; set by FINALIZE_TRUST_STATE.
            String cycle = (String) getValue(s, Collection.SERVER_INFO.toString(), "lastTrustStateUpdate");
            String heldBackAt = (String) getValue(s, Collection.SERVER_INFO.toString(), "trustStateHeldBackAt");
            if (storedTrustStateHash == null
                    && fullLoad
                    && has(s, Collection.ACCOUNTS.toString(), new DbEntryWrapper(toLoad).getDocument())) {
                // Bootstrap: nothing has ever been published and the just-released accounts are
                // still waiting for their initial full load, so the computed state is the
                // near-empty bootstrap one — every account still 'toLoad' is left out of what is
                // published (issue #119, readPublishedAccounts). Publishing it would
                // hand consumers a trust state containing essentially nobody, replaced as soon as
                // loading finishes without any change in the network. Hold off instead until a
                // cycle finds the initial load complete. Checked against the database rather than
                // the server status because the initial load can span several update cycles, and
                // because a re-run of the non-transactional RELEASE_DATA enqueues this task twice.
                // Once something has been published, 'toLoad' accounts are normal between-cycles
                // state (#119) and must not suppress publication.
                logger.info("Initial full load not complete yet; not publishing bootstrap trust state {}", newTrustStateHash);
            } else if (changed && fullLoad && awaitsNewlyApprovedAccounts(s, cycle, heldBackAt)
                    && addsNoAccount(s, storedTrustStateHash, snapshotAccounts)) {
                // A newly approved account is left out of what is published until it is loaded,
                // but the scores of the accounts next to it move in the cycle that approves it:
                // an endorser's share is divided among all it endorses. Publishing now would
                // make two trust states of one event, this one with the moved scores and the
                // next with the account, and consumers rebuild on each. So this cycle publishes
                // nothing and leaves the account to the loader; the next one publishes both
                // together (issue #223).
                //
                // Only if publishing now would add no account, though: one that has been loaded
                // in the meantime is not kept waiting because the next one has arrived, so
                // while accounts keep arriving, each is published in the cycle after its own,
                // as it would be without any of this. Never for two cycles in a row either. And
                // an account holds things back only in the cycle that hands it to the loader,
                // so one that takes long, or cannot be loaded at all, delays nothing after that.
                //
                // A capped account whose quota has grown is handed to the loader too. It stays
                // in what is published, as capped (issue #242), and holding back has the next
                // cycle publish its new quota together with the status the load ends in.
                logger.info("Accounts handed to the loader in this cycle are waiting to be loaded; holding trust state {} back for one cycle", newTrustStateHash);
                setValue(s, Collection.SERVER_INFO.toString(), "trustStateHeldBackAt", cycle);
            } else {
                if (heldBackAt != null) {
                    collection(Collection.SERVER_INFO.toString()).deleteOne(s, new Document("_id", "trustStateHeldBackAt"));
                }
                if (changed || !has(s, Collection.TRUST_STATE_SNAPSHOTS.toString(), new Document("_id", newTrustStateHash))) {
                    Long recordedCounter = (Long) getValue(s, Collection.SERVER_INFO.toString(), "trustStateCounter");
                    long trustStateCounter;
                    if (changed) {
                        logger.info("Trust state changed ({} -> {}); recording new state and snapshot", storedTrustStateHash, newTrustStateHash);
                        // The value increaseStateCounter gives it below.
                        trustStateCounter = recordedCounter == null ? 0L : recordedCounter + 1;
                    } else {
                        // The hash is recorded but there is no snapshot under it. The order of
                        // the writes below does not leave that behind, but an earlier version
                        // recorded the hash first and could. Consumers would be pointed at a
                        // snapshot that does not exist, so write it.
                        logger.warn("Trust state {} is recorded but has no snapshot; writing it", newTrustStateHash);
                        trustStateCounter = recordedCounter == null ? 0L : recordedCounter;
                    }
                    // Keyed on the counter, so a retry replaces this row instead of appending a
                    // duplicate. The trustStateCounter field is kept because DebugPage queries on it.
                    // The text lists the trust paths as they are when this trust state is
                    // published. The trust state hash names the state the row belongs to, but is
                    // taken over the snapshot, not over these paths; the trust network hash is
                    // the one taken over them (issue #245).
                    collection("debug_trustPaths").replaceOne(s,
                            new Document("_id", trustStateCounter),
                            new Document("_id", trustStateCounter)
                                    .append("trustStateTxt", DebugPage.getTrustPathsTxt(s))
                                    .append("trustStateHash", newTrustStateHash)
                                    .append("trustNetworkHash", trustNetworkHash)
                                    .append("trustStateCounter", trustStateCounter),
                            new ReplaceOptions().upsert(true));

                    // Structured hash-keyed snapshot for consumer mirroring (#107).
                    Document snapshot = new Document()
                            .append("_id", newTrustStateHash)
                            .append("trustStateCounter", trustStateCounter)
                            .append("createdAt", ZonedDateTime.now().toString())
                            .append("trustNetworkHash", trustNetworkHash)
                            .append("accounts", snapshotAccounts)
                            .append("edges", snapshotEdges);
                    collection(Collection.TRUST_STATE_SNAPSHOTS.toString()).replaceOne(
                            s,
                            new Document("_id", newTrustStateHash),
                            snapshot,
                            new ReplaceOptions().upsert(true));
                    logger.debug("Saved trust state snapshot {} with {} account(s) and {} edge(s)", newTrustStateHash, snapshotAccounts.size(), snapshotEdges.size());

                    if (changed) {
                        // Recorded only now that the snapshot is there: consumers fetch it as
                        // soon as they see the hash, and on a MongoDB that cannot run
                        // transactions this task's writes do not commit together. Comparing
                        // with the stored hash is also what makes a second run harmless: an
                        // interrupted RELEASE_DATA enqueues this task again, and that run then
                        // finds the state it computes already recorded and does not bump the
                        // counter again. A run that stops before this point is repeated in
                        // full and writes the same snapshot under the same counter.
                        increaseStateCounter(s);
                        setValue(s, Collection.SERVER_INFO.toString(), "trustStateHash", newTrustStateHash);
                    }

                    // Prune beyond retention: collect _ids of snapshots past the Nth most recent, delete them.
                    // trustStateCounter is monotonically increasing (see increaseStateCounter above), so ordering is well-defined.
                    List<Object> toPrune = new ArrayList<>();
                    try (MongoCursor<Document> stale = collection(Collection.TRUST_STATE_SNAPSHOTS.toString())
                            .find(s)
                            .sort(descending("trustStateCounter"))
                            .skip(TRUST_STATE_SNAPSHOT_RETENTION)
                            .projection(new Document("_id", 1))
                            .cursor()) {
                        while (stale.hasNext()) {
                            toPrune.add(stale.next().get("_id"));
                        }
                    }
                    if (!toPrune.isEmpty()) {
                        logger.info("Pruning {} trust state snapshot(s) beyond retention limit of {}", toPrune.size(), TRUST_STATE_SNAPSHOT_RETENTION);
                        collection(Collection.TRUST_STATE_SNAPSHOTS.toString()).deleteMany(
                                s, new Document("_id", new Document("$in", toPrune)));
                    }
                } else {
                    logger.info("Trust state unchanged ({}); skipping snapshot and pruning", newTrustStateHash);
                }
            }

            if (status == coreLoading) {
                logger.info("Server status transitioning coreLoading -> coreReady");
                setServerStatus(s, coreReady);
            } else {
                logger.info("Server status transitioning {} -> ready", status);
                setServerStatus(s, ready);
            }

            // Run the next update one interval after this cycle finishes (the delay is measured
            // from the end of the recompute, since this is the last task in the chain):
            logger.debug("PUBLISH_TRUST_STATE complete; scheduling next UPDATE in {}ms", UPDATE_INTERVAL_MS);
            scheduleUpdate(s);
        }

    },
    UPDATE {
        public void run(ClientSession s, Document taskDoc) {
            ServerStatus status = getServerStatus(s);
            if (status == ready || status == coreReady) {
                logger.info("Server status {} eligible for update; transitioning to updating and scheduling INIT_COLLECTIONS", status);
                setServerStatus(s, updating);
                schedule(s, INIT_COLLECTIONS);
            } else {
                logger.info("Postponing update; currently in status {}", status);
                // Re-scheduling also re-arms the floor, so an early trigger cannot pull an
                // update forward into a registry that is busy with something else.
                scheduleUpdate(s);
            }

        }

    },
    LOAD_FULL {
        public void run(ClientSession s, Document taskDoc) {
            logger.debug("LOAD_FULL invoked; taskDoc={}", taskDoc);

            if ("false".equals(Utils.getEnv("REGISTRY_PERFORM_FULL_LOAD", null))) {
                logger.info("REGISTRY_PERFORM_FULL_LOAD=false; skipping full load");
                return;
            }

            ServerStatus status = getServerStatus(s);
            logger.debug("Server status check for LOAD_FULL: status={}", status);
            if (status != coreReady && status != ready && status != updating) {
                long delay = 1000;
                logger.info("Server status={} is not eligible for full load (expected coreReady/ready/updating); deferring and retrying in {}ms", status, delay);
                schedule(s, LOAD_FULL.withDelay(delay));
                return;
            }

            Document a = getOne(s, Collection.ACCOUNTS.toString(), new DbEntryWrapper(toLoad).getDocument());
            if (a == null) {
                // Then the capped accounts whose quota has grown (see DETERMINE_UPDATES), which
                // are served already, as far as their earlier quota went.
                a = getOne(s, Collection.ACCOUNTS.toString(), resumingLoad());
            }
            if (a == null) {
                logger.info("No accounts left to load; full load pass complete");
                if (status == coreReady) {
                    logger.info("Server status transitioning coreReady -> ready; full load finished");
                    setServerStatus(s, ready);
                }
                // With nothing to load, see whether the lists of an account that is loaded
                // already still hold what the peers' lists hold (issue #271).
                compareNextLoadedAccount(s);
                // And whether a store among the peers' directories holds nanopubs of a pubkey
                // that this registry has not taken from it yet.
                StoreSync.next(s);
                long delay = 100;
                logger.info("Scheduling optional loading checks (RUN_OPTIONAL_LOAD) in {}ms", delay);
                schedule(s, RUN_OPTIONAL_LOAD.withDelay(delay));
            } else {
                final String ph = a.getString("pubkey");
                boolean quotaReached = false;
                // The peers that have not loaded this account themselves yet (see awaitPeersYetToLoad).
                List<String> yetToLoad = List.of();
                if (!ph.equals("$")) {
                    if (!AgentFilter.isAllowed(s, ph)) {
                        logger.info("Pubkey {} is not covered by the agent filter; marking account as skipped", ph);
                        recordLoadOutcome(s, a, skipped);
                        schedule(s, LOAD_FULL.withDelay(100));
                        return;
                    }
                    if (AgentFilter.isOverQuota(s, ph)) {
                        logger.info("Pubkey {} is already over quota; skipping load, marking account as capped", ph);
                        quotaReached = true;
                    } else {
                        long startTime = System.nanoTime();
                        AtomicLong totalLoaded = new AtomicLong(0);

                        // Load per covered type (or "$" if no restriction) with checksum skip-ahead,
                        // list by list from the shortest when the quota cannot take them all
                        // (see loadOrder). Each list from every peer whose copy holds other
                        // nanopubs than this registry's, so that a peer that lacks some, being
                        // behind or stale, leaves no gap that nothing fills later (issue #266).
                        // A peer that has not loaded the account itself holds nanopubs its
                        // lists do not show; those are taken when it has (see awaitPeersYetToLoad).
                        Map<String, Map<String, NanopubLoader.PeerList>> peerLists = NanopubLoader.retrieveListsFromPeers(ph);
                        yetToLoad = peersYetToLoad(peerLists);
                        for (String typeHash : loadOrder(s, ph, peerLists)) {
                            logger.debug("Pubkey {}: starting load for typeHash={}", ph, typeHash);
                            loadListFromPeers(s, ph, typeHash, peerLists, totalLoaded);
                            logger.debug("Pubkey {}: finished load for typeHash={}", ph, typeHash);
                        }
                        listStoredNanopubs(s, ph, totalLoaded);

                        double timeSeconds = (System.nanoTime() - startTime) * 1e-9;
                        logger.info("Pubkey {}: loaded {} nanopubs in {}s ({} np/s)",
                                ph, totalLoaded.get(), String.format("%.2f", timeSeconds),
                                String.format("%.2f", totalLoaded.get() / timeSeconds));

                        if (AgentFilter.isOverQuota(s, ph)) {
                            logger.info("Pubkey {} reached quota during this load; marking account as capped", ph);
                            quotaReached = true;
                        }
                    }
                } else {
                    logger.debug("Account pubkey is '$' (unrestricted); no per-pubkey quota/filter checks applied");
                }

                Document l = getOne(s, "lists", new Document().append("pubkey", ph).append("type", "$"));
                if (l != null) {
                    logger.debug("Pubkey {}: marking matching list entry as loaded", ph);
                    set(s, "lists", l.append("status", loaded.getValue()));
                }
                EntryStatus accountStatus = quotaReached ? capped : loaded;
                int effectiveQuota = AgentFilter.getQuota(s, ph);
                if (effectiveQuota >= 0) {
                    logger.debug("Pubkey {}: recording effective quota={}", ph, effectiveQuota);
                    a.append("quota", effectiveQuota);
                }
                logger.info("Pubkey {}: account load complete, status={}", ph, accountStatus);
                recordLoadOutcome(s, a, accountStatus);
                if (accountStatus == loaded) {
                    awaitPeersYetToLoad(s, ph, yetToLoad);
                }

                schedule(s, LOAD_FULL.withDelay(100));
            }
        }

        @Override
        public boolean runAsTransaction() {
            // TODO Make this a transaction once we connect to other Nanopub Registry instances:
            return false;
        }

    },
    RUN_OPTIONAL_LOAD {

        private static final int BATCH_SIZE = Integer.parseInt(
                Utils.getEnv("REGISTRY_OPTIONAL_LOAD_BATCH_SIZE", "100"));

        public void run(ClientSession s, Document taskDoc) {
            if ("false".equals(Utils.getEnv("REGISTRY_ENABLE_OPTIONAL_LOAD", null))) {
                schedule(s, CHECK_NEW.withDelay(500));
                return;
            }
            if (AgentFilter.isQuotaEnforced()) {
                // Optional loading takes whole lists of pubkeys that are not approved, which
                // under quota enforcement is what peer sync is kept from taking: only recent
                // nanopubs of such pubkeys, out of the shared allowance (issue #221). A list in
                // list order cannot be fetched by date, so there is no cheaper way to keep to
                // that than not loading it. What peer sync takes is put on the lists of its
                // pubkey when the pubkey is approved (see LOAD_FULL).
                logger.debug("Quota enforcement is on; optional loading is off");
                schedule(s, CHECK_NEW.withDelay(500));
                return;
            }

            AtomicLong totalLoaded = new AtomicLong(0);

            // The pubkeys whose loading failed in this run. They are passed over until the
            // next run: one pubkey that cannot be loaded must not fail the task, which would
            // be run again right away and fail the same way, with the tasks that sync with
            // the peers waiting behind it.
            List<String> failed = new ArrayList<>();

            // Phase 1: Process encountered intro lists (core loading)
            while (totalLoaded.get() < BATCH_SIZE) {
                Document di = getOne(s, "lists", new Document("type", INTRO_TYPE_HASH).append("status", encountered.getValue())
                        .append("pubkey", new Document("$nin", failed)));
                if (di == null) {
                    break;
                }

                final String pubkeyHash = di.getString("pubkey");
                if (!Utils.isPubkeyHash(pubkeyHash)) {
                    dropListOfNoPubkey(s, di);
                    continue;
                }
                logger.info("Optional core loading: {}", pubkeyHash);
                try {
                    String introChecksums = buildChecksumFallbacks(s, pubkeyHash, INTRO_TYPE_HASH);
                    try (var stream = NanopubLoader.retrieveNanopubsFromPeers(INTRO_TYPE_HASH, pubkeyHash, introChecksums)) {
                        NanopubLoader.loadStreamInParallel(stream, np -> {
                            try (ClientSession ws = RegistryDB.getClient().startSession()) {
                                loadNanopub(ws, np, pubkeyHash, INTRO_TYPE);
                                totalLoaded.incrementAndGet();
                            }
                        });
                    }
                    set(s, "lists", di.append("status", loaded.getValue()));

                    String endorseChecksums = buildChecksumFallbacks(s, pubkeyHash, ENDORSE_TYPE_HASH);
                    try (var stream = NanopubLoader.retrieveNanopubsFromPeers(ENDORSE_TYPE_HASH, pubkeyHash, endorseChecksums)) {
                        NanopubLoader.loadStreamInParallel(stream, np -> {
                            try (ClientSession ws = RegistryDB.getClient().startSession()) {
                                loadNanopub(ws, np, pubkeyHash, ENDORSE_TYPE);
                                totalLoaded.incrementAndGet();
                            }
                        });
                    }

                    Document de = new Document("pubkey", pubkeyHash).append("type", ENDORSE_TYPE_HASH);
                    if (has(s, "lists", de)) {
                        set(s, "lists", de.append("status", loaded.getValue()));
                    } else {
                        insert(s, "lists", de.append("status", loaded.getValue()));
                    }

                    Document df = new Document("pubkey", pubkeyHash).append("type", "$");
                    if (!has(s, "lists", df)) {
                        insert(s, "lists", df.append("status", encountered.getValue()));
                    }
                } catch (RuntimeException ex) {
                    logger.warn("Optional core loading of {} failed; passing it over until the next run: {}", pubkeyHash, ex.getMessage(), ex);
                    failed.add(pubkeyHash);
                }
            }

            // Phase 2: Process encountered full lists (if budget remains)
            while (totalLoaded.get() < BATCH_SIZE) {
                Document df = getOne(s, "lists", new Document("type", "$").append("status", encountered.getValue())
                        .append("pubkey", new Document("$nin", failed)));
                if (df == null) {
                    break;
                }

                final String pubkeyHash = df.getString("pubkey");
                if (!Utils.isPubkeyHash(pubkeyHash)) {
                    dropListOfNoPubkey(s, df);
                    continue;
                }
                logger.info("Optional full loading: {}", pubkeyHash);
                try {
                    // Load per covered type (or "$" if no restriction) with checksum skip-ahead
                    for (String typeHash : getLoadTypeHashes(s, pubkeyHash)) {
                        String checksums = buildChecksumFallbacks(s, pubkeyHash, typeHash);
                        try (var stream = NanopubLoader.retrieveNanopubsFromPeers(typeHash, pubkeyHash, checksums)) {
                            NanopubLoader.loadStreamInParallel(stream, np -> {
                                try (ClientSession ws = RegistryDB.getClient().startSession()) {
                                    if (!CoverageFilter.isCovered(ws, np)) {
                                        return;
                                    }
                                    loadNanopub(ws, np, pubkeyHash, "$");
                                    totalLoaded.incrementAndGet();
                                }
                            });
                        }
                    }

                    set(s, "lists", df.append("status", loaded.getValue()));

                    // Backfill nanopubs stored locally during the transitional period (i.e. before
                    // the $ list was loaded). Such nanopubs were stored in the nanopubs collection by
                    // simpleLoad() but never added to listEntries; add them to the $ list now.
                    logger.info("Backfilling locally stored nanopubs for pubkey: {}", pubkeyHash);
                    try (MongoCursor<Document> npCursor = collection(Collection.NANOPUBS.toString())
                            .find(s, new Document("pubkey", pubkeyHash)).cursor()) {
                        while (npCursor.hasNext()) {
                            String fullId = npCursor.next().getString("fullId");
                            if (fullId == null) {
                                continue;
                            }
                            try (ClientSession ws = RegistryDB.getClient().startSession()) {
                                Nanopub np = NanopubLoader.retrieveLocalNanopub(ws, fullId);
                                if (np != null && CoverageFilter.isCovered(ws, np)) {
                                    loadNanopub(ws, np, pubkeyHash, "$");
                                    totalLoaded.incrementAndGet();
                                }
                            } catch (Exception ex) {
                                logger.info("Error backfilling nanopub {}: {}", fullId, ex.getMessage());
                            }
                        }
                    }
                } catch (RuntimeException ex) {
                    logger.warn("Optional full loading of {} failed; passing it over until the next run: {}", pubkeyHash, ex.getMessage(), ex);
                    failed.add(pubkeyHash);
                }
            }

            if (totalLoaded.get() > 0) {
                logger.info("Optional load batch completed: {} nanopubs across multiple pubkeys", totalLoaded.get());
            }

            if (prioritizeAllPubkeys()) {
                // Check if there are more pubkeys waiting to be processed
                boolean moreWork = has(s, "lists", new Document("type", INTRO_TYPE_HASH).append("status", encountered.getValue()))
                        || has(s, "lists", new Document("type", "$").append("status", encountered.getValue()));
                if (moreWork) {
                    // Continue processing without a full CHECK_NEW cycle in between.
                    // CHECK_NEW will run naturally once all encountered lists are processed.
                    schedule(s, RUN_OPTIONAL_LOAD.withDelay(10));
                } else {
                    schedule(s, CHECK_NEW.withDelay(500));
                }
            } else {
                // Throttled: yield to CHECK_NEW after each batch to prioritize approved pubkeys
                schedule(s, CHECK_NEW.withDelay(500));
            }
        }

        @Override
        public boolean runAsTransaction() {
            // Streams up to REGISTRY_OPTIONAL_LOAD_BATCH_SIZE nanopubs from peers and loads them
            // through worker threads that each open their own session. Neither can join a
            // transaction. See #128.
            return false;
        }

    },
    CHECK_NEW {
        public void run(ClientSession s, Document taskDoc) {
            logger.debug("Running CHECK_NEW task: checking peers and legacy source for new nanopubs");

            logger.debug("Checking peers for new nanopubs");
            RegistryPeerConnector.checkPeers(s);
            // Keep legacy connection during transition period:
            logger.debug("Checking legacy connector for new nanopubs");
            LegacyConnector.checkForNewNanopubs(s);
            // Under quota enforcement, both take only what this registry would take in a POST
            // (see PublishPolicy.admitFromPeer, issue #221).

            // If any of what just arrived (here or through the POST endpoint) can change the
            // trust state, run the next update early rather than waiting out the full interval.
            TrustUpdateTrigger.applyIfPending(s);

            long delay = 100;
            logger.debug("CHECK_NEW complete; scheduling LOAD_FULL with {}ms delay", delay);
            schedule(s, LOAD_FULL.withDelay(delay));
        }

        @Override
        public boolean runAsTransaction() {
            // Peer sync includes long-running streaming fetches that would exceed
            // MongoDB's transaction timeout; each operation is individually safe.
            return false;
        }

    };

    private static final Logger logger = LoggerFactory.getLogger(Task.class);

    public abstract void run(ClientSession s, Document taskDoc) throws Exception;

    /**
     * The trust path that IDEBT's frontier selection picks for an account at a depth: of the
     * account's paths of that depth that have not been expanded, the one with the highest ratio,
     * and of equal ones the one with the smallest sorthash. {@link #LOAD_CORE} tests this path
     * against {@link #MIN_TRUST_PATH_RATIO} and {@link #EXPAND_TRUST_PATHS} expands it at the next
     * depth, so both act on the same path, whatever order the paths are stored in (issue #124).
     */
    private static Document frontierTrustPath(ClientSession s, String agentId, String pubkeyHash, int depth) {
        return collection("trustPaths_loading").find(s,
                new Document("agent", agentId).append("pubkey", pubkeyHash).append("type", "extended").append("depth", depth)
        ).sort(orderBy(descending("ratio"), ascending("sorthash"))).first();
    }

    /**
     * Which trust edges out of {@code (agentId, pubkeyHash)} the trust
     * calculation follows.
     *
     * <p>
     * Normally: edges that are not invalidated. Plus, always: edges sourced
     * from a setting nanopub this instance was bootstrapped from, <em>even when
     * they are invalidated</em>
     * (issue #60).
     *
     * <p>
     * Those edges are correctly marked invalidated — a superseded setting is
     * invalidated like anything else, and {@code RegistryDB} records that
     * faithfully. But the root endorsements of a running instance are all
     * sourced from its setting ({@link #INIT_COLLECTIONS}), so honouring that
     * invalidation here severs every root edge at once and collapses the trust
     * network to the base agent. It cannot recover either:
     * {@link #LOAD_SETTING} runs only at {@code status == launching}, so the
     * instance keeps using the superseded setting.
     *
     * <p>
     * That happened on 2026-08-05. A setting superseding the deployed one was
     * published, changing only its trust-range algorithm — a field no code
     * reads — and the next iteration produced a trust state with 14 accounts
     * instead of 777, identically on three independent registries. Adopting a
     * superseding setting is a deliberate act (deploy it as
     * {@code REGISTRY_SETTING_FILE} and re-bootstrap); merely publishing one
     * must not do it.
     *
     * @param agentId the source agent
     * @param pubkeyHash the source pubkey hash
     * @param bootstrapSettings artifact codes from
     * {@link RegistryDB#getBootstrapSettingAcs}
     * @return the MongoDB filter for the edges to follow
     */
    static Document trustEdgeFilter(String agentId, String pubkeyHash, Set<String> bootstrapSettings) {
        Document filter = new Document("fromAgent", agentId).append("fromPubkey", pubkeyHash);
        if (bootstrapSettings.isEmpty()) {
            return filter.append("invalidated", false);
        }
        return filter.append("$or", List.of(
                new Document("invalidated", false),
                new Document("source", new Document("$in", new ArrayList<>(bootstrapSettings)))));
    }

    /**
     * Whether the trust calculation follows a trust edge, by the rule of
     * {@link #trustEdgeFilter}, for an edge at hand.
     *
     * @param invalidated       whether the edge is marked invalidated
     * @param source            the artifact code of the nanopub the edge comes from
     * @param bootstrapSettings artifact codes from {@link RegistryDB#getBootstrapSettingAcs}
     * @return true if the edge is followed
     */
    static boolean isFollowedTrustEdge(boolean invalidated, String source, Set<String> bootstrapSettings) {
        return !invalidated || bootstrapSettings.contains(source);
    }

    /**
     * Field of an account in {@code accounts_loading} that an endorsed introduction declares
     * the key of and is itself signed with that key. Set by {@link #LOAD_DECLARATIONS}, read
     * and removed by {@link #ASSIGN_PUBKEYS}; no live account has it.
     */
    static final String INTRO_SIGNED_WITH_KEY = "introSignedWithKey";

    /**
     * The hash of the key a nanopublication is signed with, or null if it has no valid
     * signature.
     */
    private static String signingPubkeyHash(Nanopub nanopub) {
        String pubkey = RegistryDB.getPubkey(nanopub);
        return pubkey == null ? null : Utils.getHash(pubkey);
    }

    public boolean runAsTransaction() {
        return true;
    }

    Document asDocument() {
        return withDelay(0L);
    }

    private Document withDelay(long delay) {
        // TODO Rename "not-before" to "notBefore" for consistency with other field names
        return new Document()
                .append("not-before", System.currentTimeMillis() + delay)
                .append("action", name());
    }

    private Document with(String key, Object value) {
        return asDocument().append(key, value);
    }

    /**
     * Removes a list whose pubkey is not the hash of one. Such a list was taken from what a
     * peer gave as its pubkeys before that was checked. There is no nanopub of it, and no
     * peer is asked for it: it would be made a part of the request URL as it is.
     */
    private static void dropListOfNoPubkey(ClientSession s, Document list) {
        logger.warn("Removing the list of '{}' (type {}), which is not the hash of a pubkey", list.get("pubkey"), list.get("type"));
        collection("lists").deleteOne(s, new Document("_id", list.get("_id")));
    }

    private static boolean prioritizeAllPubkeys() {
        return "true".equals(Utils.getEnv("REGISTRY_PRIORITIZE_ALL_PUBKEYS", null));
    }

    /**
     * Returns the type hashes to load for a given pubkey. When coverage is
     * unrestricted, returns just "$" (all types in one request). When
     * restricted, returns each covered type hash for per-type fetching with
     * checksum skip-ahead.
     * <p>
     * TODO: Fetching "$" from peers with type restrictions will only return
     * their covered types, not all types. To get full coverage, we'd need to
     * fetch per-type from such peers. Additionally, checksum-based skip-ahead
     * won't work correctly against such peers, because their "$" list has
     * different checksums due to the differing type subset. This means full
     * re-downloads on every cycle. Per-type fetching would solve both issues.
     */
    private static java.util.List<String> getLoadTypeHashes(ClientSession s, String pubkeyHash) {
        if (CoverageFilter.coversAllTypes()) {
            return java.util.List.of("$");
        }
        return java.util.List.copyOf(CoverageFilter.getCoveredTypeHashes());
    }

    /**
     * The lists {@link #LOAD_FULL} loads for a pubkey, in the order it loads them.
     *
     * <p>
     * Without quota enforcement, or when the pubkey's lists on the peers fit into the quota it
     * has left, these are the ones of {@link #getLoadTypeHashes}: the list of all its
     * nanopubs, in the order the peers have them. A pubkey that will reach its quota is loaded
     * list by list instead, so that it is the longest lists it is short of, rather than
     * whatever a peer happens to list last (issue #260), and each list only if it fits as a
     * whole (issue #287, see {@link #loadListFromPeers}). See {@link #orderLists}. A list
     * counts with its largest size among the peers, so that a peer that is behind does not
     * make the lists look as if they fit.
     *
     * @param s          the MongoDB client session
     * @param pubkeyHash the pubkey
     * @param peerLists  the lists of the pubkey on the peers, as
     *                   {@link NanopubLoader#retrieveListsFromPeers} gives them
     * @return the type hashes of the lists to load, "$" for the list of all nanopubs
     */
    static List<String> loadOrder(ClientSession s, String pubkeyHash, Map<String, Map<String, NanopubLoader.PeerList>> peerLists) {
        return loadOrder(s, pubkeyHash, peerLists, AgentFilter.getQuota(s, pubkeyHash) - AgentFilter.getPublishedCount(s, pubkeyHash));
    }

    /**
     * As {@link #loadOrder(ClientSession, String, Map)}, for a given number of nanopubs that
     * the peers' list of all nanopubs of the pubkey may have and still count as fitting. That
     * is the room the quota has left where the list holds other nanopubs than this registry
     * has, as for an account that is loaded for the first time or from a store, and the quota
     * as a whole where it holds the same ones and some more, as in a comparison of the lists
     * of a loaded account with the peers'.
     *
     * @param s          the MongoDB client session
     * @param pubkeyHash the pubkey
     * @param peerLists  the lists of the pubkey on the peers
     * @param fits       how long the peers' list of all nanopubs may be
     * @return the type hashes of the lists to load, "$" for the list of all nanopubs
     */
    static List<String> loadOrder(ClientSession s, String pubkeyHash, Map<String, Map<String, NanopubLoader.PeerList>> peerLists, long fits) {
        List<String> typeHashes = getLoadTypeHashes(s, pubkeyHash);
        if (!AgentFilter.isQuotaEnforced() || peerLists.isEmpty()) {
            return typeHashes;
        }
        Map<String, Long> peerSizes = new HashMap<>();
        for (Map<String, NanopubLoader.PeerList> lists : peerLists.values()) {
            lists.forEach((typeHash, list) -> peerSizes.merge(typeHash, list.size(), Math::max));
        }
        return orderLists(typeHashes, peerSizes, fits, typeHash -> AgentFilter.isMaintenanceList(typeHash, pubkeyHash));
    }

    /**
     * Orders the lists of a pubkey for loading, given their sizes on the peers and the room its
     * quota has left.
     *
     * <ul>
     *   <li>Where all types are covered and the peer's list of all nanopubs fits into the room,
     *       just that list, which keeps the peer's order and so the checksums for skipping
     *       ahead in later loads.</li>
     *   <li>Otherwise the lists of maintenance nanopubs first (see
     *       {@link AgentFilter#isMaintenanceList}), then the others from the shortest to the
     *       longest, and those of equal length by type hash. A type the peer has no list of
     *       counts as the longest. Where all types are covered, the list of all nanopubs comes
     *       last, for nanopubs without a type.</li>
     * </ul>
     *
     * @param typeHashes    the lists to load, as {@link #getLoadTypeHashes} gives them
     * @param peerSizes     the sizes of the pubkey's lists on a peer, by type hash
     * @param room          how many more nanopubs the pubkey's quota takes
     * @param isMaintenance which type hashes are lists of maintenance nanopubs
     * @return the type hashes in the order to load them
     */
    static List<String> orderLists(List<String> typeHashes, Map<String, Long> peerSizes, long room,
                                   java.util.function.Predicate<String> isMaintenance) {
        boolean allTypes = typeHashes.equals(List.of("$"));
        List<String> ordered;
        if (allTypes) {
            if (peerSizes.getOrDefault("$", 0L) <= room) {
                return typeHashes;
            }
            ordered = new ArrayList<>(peerSizes.keySet());
            ordered.remove("$");
        } else {
            ordered = new ArrayList<>(typeHashes);
        }
        ordered.sort(Comparator.comparing((String t) -> !isMaintenance.test(t))
                .thenComparingLong(t -> peerSizes.getOrDefault(t, Long.MAX_VALUE))
                .thenComparing(Comparator.naturalOrder()));
        if (allTypes) {
            ordered.add("$");
        }
        return ordered;
    }

    /**
     * How long after the end of a trust state cycle the next one starts.
     */
    static final long UPDATE_INTERVAL_MS = 1000L * Long.parseLong(
            Utils.getEnv("REGISTRY_UPDATE_INTERVAL", "600"));

    /**
     * The floor for {@link TrustUpdateTrigger}: however much trust-relevant data
     * arrives, two cycles never start closer together than this. A cycle fetches
     * the intro and endorsement list of every account from the peers, so this is
     * what keeps that load bounded once cycle timing depends on incoming data.
     */
    static final long UPDATE_MIN_INTERVAL_MS = 1000L * Long.parseLong(
            Utils.getEnv("REGISTRY_UPDATE_MIN_INTERVAL", "120"));

    /**
     * Upper bound on the random delay added to a triggered update, so that
     * registries reacting to the same publication spread their recomputes out
     * instead of phase-locking onto it.
     */
    static final long UPDATE_TRIGGER_JITTER_MS = 1000L * Long.parseLong(
            Utils.getEnv("REGISTRY_UPDATE_TRIGGER_JITTER", "30"));

    /**
     * The part of a trust path's ratio that counts towards the account the path ends at. A primary
     * path was already reduced to {@link #SELF_SHARE} when it was expanded, with the remainder
     * handed on to the endorsed accounts. An extended path is never expanded, so it still carries
     * its full incoming ratio and is reduced to the same share here instead (issue #196).
     */
    static double effectiveRatio(Document trustPath) {
        double ratio = trustPath.getDouble("ratio");
        return "primary".equals(trustPath.getString("type")) ? ratio : ratio * SELF_SHARE;
    }

    /**
     * Warns about each quota authority whose nanopublications this registry does not load in
     * full from the peers, as the cycle leaves it: one without an approved account, one that
     * REGISTRY_COVERAGE_AGENTS does not cover, and one whose account is capped at its quota
     * (unless that quota has just grown). Being listed as an authority makes a pubkey's
     * grants count, but it does not make the pubkey an account, and only an account with
     * quota room is loaded in full. The grants of any other key reach this registry only as
     * far as they happen to be published here or picked up among the recent
     * nanopublications, and registries may then disagree on them.
     *
     * @param s the MongoDB client session
     */
    static void warnAboutQuotaAuthoritiesNotLoadedInFull(ClientSession s) {
        for (String authority : AgentFilter.getQuotaAuthorities()) {
            if (has(s, "accounts_loading", and(eq("pubkey", authority),
                    or(eq("status", loaded.getValue()), awaitingFullLoad())))) {
                continue;
            }
            if (has(s, "accounts_loading", new Document("pubkey", authority).append("status", capped.getValue()))) {
                logger.warn("Quota authority {} is capped at its quota, so its grants are not loaded in full from the peers;" +
                            " it needs a larger quota for its grants to be complete here", authority);
            } else if (!AgentFilter.loadsApprovedAccount(authority)) {
                logger.warn("Quota authority {} is not covered by REGISTRY_COVERAGE_AGENTS, so its grants are not loaded from the peers;" +
                            " it has to be listed there for its grants to be complete here", authority);
            } else {
                logger.warn("Quota authority {} has no approved account, so its grants are not loaded from the peers;" +
                            " it has to be approved through the trust network for its grants to be complete here", authority);
            }
        }
    }

    // TODO Move these to setting:
    private static final int MAX_TRUST_PATH_DEPTH = 10;
    private static final double MIN_TRUST_PATH_RATIO = 0.0000000001;
    //private static final double MIN_TRUST_PATH_RATIO = 0.01; // For testing
    /**
     * The share of a trust path's ratio that stays with the account the path ends at. When a path
     * is expanded, the remaining {@code 1 - SELF_SHARE} is distributed among the endorsed accounts.
     */
    static final double SELF_SHARE = 0.1;
    private static final int GLOBAL_QUOTA = Integer.parseInt(
            Utils.getEnv("REGISTRY_GLOBAL_QUOTA", "1000000000"));
    private static final int MIN_USER_QUOTA = Integer.parseInt(
            Utils.getEnv("REGISTRY_MIN_USER_QUOTA", "1000"));
    private static final int MAX_USER_QUOTA = Integer.parseInt(
            Utils.getEnv("REGISTRY_MAX_USER_QUOTA", "100000"));

    private static MongoCollection<Document> tasksCollection = collection(Collection.TASKS.toString());

    /**
     * The tasks that make up one trust-state cycle, from building the staging
     * collections to promoting them to their live names.
     *
     * @see #recoverInterruptedCycle
     */
    private static final Set<Task> TRUST_CYCLE_TASKS = EnumSet.of(
            INIT_COLLECTIONS, SEED_TRUST_STATE, LOAD_DECLARATIONS, EXPAND_TRUST_PATHS, LOAD_CORE,
            FINISH_ITERATION, CALCULATE_TRUST_SCORES, AGGREGATE_AGENTS, ASSIGN_PUBKEYS,
            DETERMINE_UPDATES, FINALIZE_TRUST_STATE, RELEASE_DATA, PUBLISH_TRUST_STATE);

    /**
     * The tail of a trust-state cycle: the computation is finished by the time
     * these run, and both are idempotent, so an interrupted cycle that has
     * reached them is left to finish rather than recomputed.
     *
     * @see #recoverInterruptedCycle
     */
    private static final Set<Task> TRUST_CYCLE_TAIL_TASKS = EnumSet.of(RELEASE_DATA, PUBLISH_TRUST_STATE);

    /**
     * The tasks of the loading loop, which {@link #LOAD_SETTING} starts once and in which each
     * task queues the next.
     *
     * @see #dropDuplicateLoadingLoops
     */
    private static final Set<Task> LOADING_LOOP_TASKS = EnumSet.of(LOAD_FULL, RUN_OPTIONAL_LOAD, CHECK_NEW);

    private static volatile String currentTaskName;
    private static volatile long currentTaskStartTime;

    public static String getCurrentTaskName() {
        return currentTaskName;
    }

    public static long getCurrentTaskStartTime() {
        return currentTaskStartTime;
    }

    /**
     * Restarts a trust-state cycle that a shutdown interrupted, so the registry
     * can recover on its own (issue #50).
     *
     * <p>
     * The writes of a non-transactional task are not atomic with the removal
     * of the task from the queue (and no task's are on a MongoDB that cannot
     * run transactions), so a task that was running when the process died is
     * picked up again on restart and re-executes writes it already performed.
     * For most of the cycle that is harmless — the tasks pick their work by
     * entry status — but the unconditional inserts in {@link #INIT_COLLECTIONS} then fail on
     * duplicate keys, and that task retries forever without ever getting past
     * them. A crash can also leave both a task and the successor it scheduled
     * in the queue, making the rest of the cycle run twice.
     *
     * <p>
     * Rather than resuming a half-built cycle, we therefore restart it: the
     * queued cycle tasks are dropped and a fresh {@link #INIT_COLLECTIONS} is
     * scheduled, which discards the staging collections and rebuilds them. This
     * costs one recomputation and nothing else — the staging collections only
     * become live at the end of the cycle, so the trust state currently served
     * (status {@code updating}) is untouched.
     *
     * <p>
     * The exception is a queued tail task ({@link #TRUST_CYCLE_TAIL_TASKS}):
     * the computation is then complete and both tail tasks are idempotent by
     * design, so they are kept and left to finish rather than recomputed. Their
     * siblings are still dropped, so a duplicate predecessor cannot run the
     * cycle a second time.
     *
     * @param mongoSession the MongoDB client session
     */
    static void recoverInterruptedCycle(ClientSession mongoSession) {
        Object statusValue = getValue(mongoSession, Collection.SERVER_INFO.toString(), "status");
        if (statusValue == null) {
            return;
        }
        ServerStatus status = ServerStatus.valueOf(statusValue.toString());
        if (status != coreLoading && status != updating) {
            // No cycle was in progress; if one is due, a queued UPDATE starts it from scratch.
            logger.debug("Server status is {}; no interrupted trust-state cycle to recover", status);
            return;
        }

        List<String> tailNames = TRUST_CYCLE_TAIL_TASKS.stream().map(Task::name).toList();
        boolean releasePending = tasksCollection.find(mongoSession, in("action", tailNames)).first() != null;
        List<String> obsolete = TRUST_CYCLE_TASKS.stream()
                .filter(task -> !releasePending || !TRUST_CYCLE_TAIL_TASKS.contains(task))
                .map(Task::name)
                .toList();
        long removed = tasksCollection.deleteMany(mongoSession, in("action", obsolete)).getDeletedCount();

        if (releasePending) {
            logger.info("Recovering trust-state cycle interrupted in status {}: dropped {} queued task(s), letting the pending tail task(s) {} finish the cycle",
                    status, removed, tailNames);
        } else {
            logger.info("Recovering trust-state cycle interrupted in status {}: dropped {} queued task(s), restarting the cycle at {}",
                    status, removed, INIT_COLLECTIONS.name());
            schedule(mongoSession, INIT_COLLECTIONS);
        }
    }

    /**
     * Keeps a single copy of the loading loop in the queue (issue #250).
     *
     * <p>
     * {@link #LOAD_SETTING} starts the loop once, and each of its tasks queues exactly one
     * successor, so one of them is queued at any time. They are not transactional, though: a
     * loop task stopped after it had queued its successor but before it was removed from the
     * queue is still queued on restart, next to that successor. Both would carry the loop on,
     * each copy polling the peers and the legacy source, and nothing would ever merge them, so
     * every such restart would add a copy. The task due first is therefore kept and the others
     * are dropped. That is the stopped task, which then runs again, as it would have without a
     * copy.
     *
     * @param mongoSession the MongoDB client session
     */
    static void dropDuplicateLoadingLoops(ClientSession mongoSession) {
        List<String> loopNames = LOADING_LOOP_TASKS.stream().map(Task::name).toList();
        List<Document> queued = tasksCollection.find(mongoSession, in("action", loopNames))
                .sort(ascending("not-before", "_id"))
                .into(new ArrayList<>());
        if (queued.size() < 2) {
            return;
        }
        List<Object> duplicates = queued.subList(1, queued.size()).stream().map(d -> d.get("_id")).toList();
        long removed = tasksCollection.deleteMany(mongoSession, in("_id", duplicates)).getDeletedCount();
        logger.info("Found {} copies of the loading loop in the queue: kept {}, dropped {} queued task(s)",
                queued.size(), queued.getFirst().getString("action"), removed);
    }

    private static int runnerFailures;

    /**
     * The super important base entry point!
     *
     * <p>
     * Runs for as long as the registry does. Whatever goes wrong, it tries again after a
     * pause: the database can be away for a while at any time (a restart, a full disk), and a
     * registry whose task runner has ended goes on answering requests as if nothing had
     * happened, but loads and updates nothing any more.
     */
    static void runTasks() {
        while (true) {
            try (ClientSession s = RegistryDB.getClient().startSession()) {
                prepareTaskRunner(s);
                logger.info("Task runner started");
                while (true) {
                    pause(runnerStep(s));
                }
            } catch (RuntimeException ex) {
                // Not from a step, which reports its own failures: getting ready has failed,
                // most likely because the database cannot be reached yet.
                pause(runnerFailed("get ready", ex));
            }
        }
    }

    /**
     * Brings the queue into a state the task runner can start from: schedules the
     * initialization on a new database, and on an existing one repairs what needs it and
     * picks up a cycle that was interrupted. Safe to run again if it has failed partway.
     *
     * @param s the task runner's session
     */
    static void prepareTaskRunner(ClientSession s) {
        if (!RegistryDB.isInitialized(s)) {
            // Does not yet execute, only schedules; and not a second time if this runs again.
            scheduleUnlessQueued(s, INIT_DB.asDocument());
        } else {
            DataRepair.runIfNeeded(s);
            recoverInterruptedCycle(s);
            dropDuplicateLoadingLoops(s);
        }
    }

    /**
     * One step of the task runner: picks the next task that is due, if any, and runs it. It
     * never throws. If the queue cannot be read or the task cannot be started, which is what
     * happens while the database is away, the failure is logged and the step says how long
     * to wait before the next one.
     *
     * @param s the task runner's session
     * @return how long to wait before the next step, in milliseconds
     */
    static long runnerStep(ClientSession s) {
        try {
            long sleepTime = runNextTask(s);
            if (runnerFailures > 0) {
                logger.info("Task runner is running again, after {} failed attempt(s)", runnerFailures);
                runnerFailures = 0;
            }
            return sleepTime;
        } catch (RuntimeException ex) {
            return runnerFailed("pick or run the next task", ex);
        }
    }

    /**
     * Picks the next task that is due from the queue, if any, and runs it.
     *
     * @param s the task runner's session
     * @return how long to wait before picking the next task, in milliseconds
     */
    static long runNextTask(ClientSession s) {
        FindIterable<Document> taskResult = tasksCollection.find(s).sort(ascending("not-before"));
        Document taskDoc = taskResult.first();
        long sleepTime = 10;
        if (taskDoc != null && taskDoc.getLong("not-before") < System.currentTimeMillis()) {
            Task task = valueOf(taskDoc.getString("action"));
            Object taskId = taskDoc.getOrDefault("_id", null);
            logger.info("Picked task to run: {} (docId={})", task.name(), taskId);
            sleepTime = runQueuedTask(s, task, taskDoc);
        }
        return sleepTime;
    }

    /**
     * Records a failure of the task runner and says how long to wait before trying again.
     *
     * @param what what the runner was trying to do
     * @param ex   what went wrong
     * @return how long to wait, in milliseconds
     */
    private static long runnerFailed(String what, RuntimeException ex) {
        runnerFailures++;
        long delay = RegistryDB.retryDelayMs(runnerFailures);
        logger.error("Task runner could not {} (failure {} in a row): {}; trying again in {} ms",
                what, runnerFailures, ex.getMessage(), delay, ex);
        return delay;
    }

    private static void pause(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ex) {
            // ignore
            logger.debug("Task runner sleep interrupted");
        }
    }

    /**
     * Runs a task taken from the queue, on the task runner's session. A task with
     * {@link #runAsTransaction()} runs inside a transaction, so that its writes and its
     * removal from the queue commit together, or, if it fails, not at all and it stays
     * queued. On a MongoDB that cannot run transactions
     * ({@link RegistryDB#transactionsSupported()}), it runs without one, like every other
     * task.
     *
     * @param s       the task runner's session, with no transaction open
     * @param task    the task to run
     * @param taskDoc the queue document describing this invocation
     * @return how long to wait before picking the next task, in milliseconds
     */
    static long runQueuedTask(ClientSession s, Task task, Document taskDoc) {
        if (task.runAsTransaction() && RegistryDB.transactionsSupported()) {
            try {
                s.startTransaction();
                logger.debug("Transaction started for task {}", task.name());
                runTask(s, task, taskDoc);
                s.commitTransaction();
                logger.info("Transaction committed for task {}", task.name());
            } catch (Exception ex) {
                logger.warn("Transactional task {} failed, aborting: {}", task.name(), ex.getMessage(), ex);
                abortTransaction(s, ex.getMessage());
                logger.info("Transaction aborted for task {}", task.name());
                return 1000;
            } finally {
                cleanTransactionWithRetry(s);
            }
        } else {
            try {
                runTask(s, task, taskDoc);
            } catch (Exception ex) {
                logger.warn("Task {} failed: {}", task.name(), ex.getMessage(), ex);
            }
        }
        return 10;
    }

    /**
     * Runs a single task on a session of its own, without a transaction.
     *
     * @param task    the task to run
     * @param taskDoc the queue document describing this invocation
     */
    static void runTask(Task task, Document taskDoc) throws Exception {
        try (ClientSession s = RegistryDB.getClient().startSession()) {
            runTask(s, task, taskDoc);
        }
    }

    /**
     * Runs a single task on the given session and removes it from the queue.
     *
     * <p>
     * The session belongs to the caller and carries the transaction, if any: the
     * task's writes and the removal of the task from the queue both join it and
     * commit together. Opening a session here instead would silently place both
     * outside it (issues #128 and #238).
     *
     * @param s       the session to run the task on
     * @param task    the task to run
     * @param taskDoc the queue document describing this invocation
     */
    static void runTask(ClientSession s, Task task, Document taskDoc) throws Exception {
        currentTaskName = task.name();
        currentTaskStartTime = System.currentTimeMillis();
        logger.info("Starting task {} with request: {}", currentTaskName, taskDoc);

        try {
            task.run(s, taskDoc);
            long duration = System.currentTimeMillis() - currentTaskStartTime;
            tasksCollection.deleteOne(s, eq("_id", taskDoc.get("_id")));
            logger.info("Completed and removed from queue task {} in {} ms", currentTaskName, duration);
        } catch (Exception ex) {
            long duration = System.currentTimeMillis() - currentTaskStartTime;
            logger.error("Task {} failed after {} ms: {}", currentTaskName, duration, ex.getMessage(), ex);
            throw ex;
        } finally {
            currentTaskName = null;
        }
    }

    public static void abortTransaction(ClientSession mongoSession, String message) {
        boolean successful = false;
        while (!successful) {
            try {
                if (mongoSession.hasActiveTransaction()) {
                    logger.info("Attempting to abort transaction: {}", message);
                    mongoSession.abortTransaction();
                }
                successful = true;
                logger.debug("abortTransaction succeeded");
            } catch (Exception ex) {
                logger.warn("abortTransaction attempt failed: {}", ex.getMessage(), ex);
                try {
                    Thread.sleep(100);
                } catch (InterruptedException ie) {
                    logger.debug("abortTransaction sleep interrupted");
                }
            }
        }
    }

    public synchronized static void cleanTransactionWithRetry(ClientSession mongoSession) {
        boolean successful = false;
        while (!successful) {
            try {
                if (mongoSession.hasActiveTransaction()) {
                    mongoSession.abortTransaction();
                    logger.debug("abortTransaction during cleanup succeeded");
                }
                successful = true;
                logger.debug("Transaction cleanup completed");
            } catch (Exception ex) {
                logger.warn("Transaction cleanup failed: {}", ex.getMessage(), ex);
                try {
                    Thread.sleep(100);
                } catch (InterruptedException ie) {
                    logger.debug("cleanTransactionWithRetry sleep interrupted");
                }
            }
        }
    }

    /**
     * The creation time of an agent introduction, or null if it has none that can be read. The
     * registry stores a nanopublication whose timestamp does not parse, and reading it throws;
     * the endorsement of an introduction like that must not stop the trust calculation (issue
     * #244), so it counts as undated, which {@link #introTakesPrecedence} ranks behind every
     * dated introduction.
     */
    private static Calendar getIntroCreationTime(Nanopub intro) {
        try {
            return SimpleTimestampPattern.getCreationTime(intro);
        } catch (RuntimeException ex) {
            logger.warn("Agent introduction {} has a malformed timestamp; taking it as undated", intro.getUri());
            return null;
        }
    }

    private static IntroNanopub getAgentIntro(ClientSession mongoSession, String nanopubId) {
        // Asked for once: an introduction that no peer has yet is passed over for this cycle,
        // and the next cycle asks again.
        Nanopub nanopub = NanopubLoader.retrieveNanopubOnce(mongoSession, nanopubId);
        if (!NanopubLoader.hasArtifactCode(nanopub, nanopubId)) {
            // Checked where it is fetched too. Here once more, as trust is built on it: an
            // endorsement names one nanopub, and no other may stand in for it.
            logger.warn("The nanopub retrieved for {} is another one ({}); discarding", nanopubId, nanopub == null ? null : nanopub.getUri());
            return null;
        }
        IntroNanopub agentIntro = new IntroNanopub(nanopub);
        if (agentIntro.getUser() == null) {
            logger.debug("Nanopub {} is not a valid agent intro (no declared user); discarding", nanopubId);
            return null;
        }
        loadNanopub(mongoSession, agentIntro.getNanopub());
        return agentIntro;
    }

    /**
     * Whether a capped account has room again under the quota this cycle has computed for it.
     *
     * <p>
     * The quota is read from the staged account rather than through
     * {@link AgentFilter#getQuota}, because the question is whether the <em>new</em> quota
     * leaves room — the live account still carries the one the cap was applied under.
     *
     * @param mongoSession the MongoDB client session
     * @param pubkeyHash   the pubkey hash
     * @param stagedQuota  the quota computed for it in this cycle, or null if it has none
     * @return true if this registry may hold more nanopubs for this pubkey
     */
    private static boolean hasQuotaRoom(ClientSession mongoSession, String pubkeyHash, Integer stagedQuota) {
        if (stagedQuota == null) {
            return false;
        }
        return AgentFilter.getPublishedCount(mongoSession, pubkeyHash) < stagedQuota;
    }

    /**
     * Gives an account this cycle approves the status it is staged with, from what the live
     * accounts say about its load: it stays 'loaded' or 'capped' if it is that already, and is
     * otherwise handed to the loader, or marked 'skipped' if the loader would pass it over.
     * Used by {@link #DETERMINE_UPDATES}, and by {@link #SEED_TRUST_STATE} for the explicit
     * pubkeys of a registry without trust calculation.
     *
     * @param mongoSession the MongoDB client session
     * @param account      the account to stage, with the quota computed for it in this cycle
     * @return the same document, with its status set
     */
    private static Document stageApprovedAccount(ClientSession mongoSession, Document account) {
        String pubkeyHash = account.get("pubkey").toString();
        Document accountId = new Document("agent", account.get("agent").toString()).append("pubkey", pubkeyHash);
        if (has(mongoSession, Collection.ACCOUNTS.toString(), new Document(accountId).append("status", loaded.getValue()))) {
            return account.append("status", loaded.getValue());
        }
        if (has(mongoSession, Collection.ACCOUNTS.toString(), new Document(accountId).append("status", capped.getValue()))) {
            // Loaded as far as its quota allows, which makes it servable, so it stays 'capped',
            // and in the published trust state, also when the quota computed in this cycle
            // leaves room again. Staged as 'toLoad', the status of accounts that are not
            // servable yet, it would drop out of that state until loaded (issue #242). The mark
            // has LOAD_FULL load the rest.
            if (hasQuotaRoom(mongoSession, pubkeyHash, account.getInteger("quota"))) {
                account.append(RESUME_LOAD, true);
            }
            return account.append("status", capped.getValue());
        }
        if ("$".equals(pubkeyHash) || AgentFilter.loadsApprovedAccount(pubkeyHash)) {
            // Not loaded yet. (The synthetic root is attended to by LOAD_FULL whatever the agent
            // filter says.)
            return account.append("status", toLoad.getValue());
        }
        // Under quota enforcement, an approved account that REGISTRY_COVERAGE_AGENTS does not
        // cover is not loaded: LOAD_FULL would mark it 'skipped'. Staged as 'toLoad' instead, it
        // would be that again after every release, which replaces what LOAD_FULL made of it, and
        // an account that is always 'toLoad' keeps a fresh registry from ever publishing its
        // first trust state (issue #242).
        return account.append("status", skipped.getValue());
    }

    /**
     * Records how many accounts this cycle hands to the loader: staged accounts in 'toLoad',
     * and capped ones marked to resume, that were not waiting for it already.
     * {@link #PUBLISH_TRUST_STATE} holds a changed trust state back for one cycle on their
     * account (see there).
     *
     * <p>
     * Counted over what is staged rather than along the way, so that the accounts an earlier,
     * failed run staged count too. An account that was waiting already has had a cycle's worth
     * of time to be loaded, and one the loader would pass over is staged as 'skipped' (see
     * {@link #stageApprovedAccount}).
     *
     * @param mongoSession the MongoDB client session
     */
    private static void recordAccountsNewlyToLoad(ClientSession mongoSession) {
        int newlyToLoad = 0;
        for (Document d : collection("accounts_loading").find(mongoSession, awaitingFullLoad())) {
            Document accountId = new Document("agent", d.get("agent").toString())
                    .append("pubkey", d.get("pubkey").toString());
            if (!has(mongoSession, Collection.ACCOUNTS.toString(), and(accountId, awaitingFullLoad()))) {
                newlyToLoad++;
            }
        }
        setValue(mongoSession, Collection.SERVER_INFO.toString(), "accountsNewlyToLoad", newlyToLoad);
    }

    /**
     * The field that marks a capped account whose quota has grown, for {@link #LOAD_FULL} to
     * load the rest of its nanopubs. Set by {@link #DETERMINE_UPDATES}, and only together with
     * the status {@code capped}: such an account is servable, and stays in the published trust
     * state while it is loaded (issue #242).
     */
    static final String RESUME_LOAD = "resumeLoad";

    /**
     * Matches the capped accounts marked to resume loading (see {@link #RESUME_LOAD}).
     */
    private static Bson resumingLoad() {
        return and(eq("status", capped.getValue()), eq(RESUME_LOAD, true));
    }

    /**
     * Matches the accounts {@link #LOAD_FULL} has yet to attend to: the ones in {@code toLoad},
     * and the capped ones marked to resume loading.
     */
    private static Bson awaitingFullLoad() {
        return or(eq("status", toLoad.getValue()), resumingLoad());
    }

    /**
     * Records what {@link #LOAD_FULL} made of an account, which also ends a resumed load of it.
     * {@link RegistryDB#set} only adds and changes fields, so the mark is removed separately.
     *
     * @param mongoSession the MongoDB client session
     * @param account      the account as LOAD_FULL picked it
     * @param status       the status it ends up with
     */
    private static void recordLoadOutcome(ClientSession mongoSession, Document account, EntryStatus status) {
        boolean resumed = account.remove(RESUME_LOAD) != null;
        set(mongoSession, Collection.ACCOUNTS.toString(), account.append("status", status.getValue()));
        if (resumed) {
            collection(Collection.ACCOUNTS.toString()).updateOne(mongoSession,
                    new Document("_id", account.get("_id")), new Document("$unset", new Document(RESUME_LOAD, "")));
        }
    }

    /**
     * The collection that records when the lists of a pubkey were last compared with the
     * peers' (see {@link #compareNextLoadedAccount}): one document per pubkey, with the pubkey
     * hash as {@code _id}, the time as {@code comparedAt} and the number of nanopubs the
     * comparison added as {@code added}. While peers have not loaded the account themselves,
     * {@code awaitedPeers} names them and {@code awaitingSince} says since when (see
     * {@link #awaitPeersYetToLoad}). Kept apart from the accounts, which are rebuilt in
     * every trust cycle, and from the lists, whose documents are served as they are.
     */
    static final String LIST_COMPARISONS = "listComparisons";

    /**
     * When {@link #compareNextLoadedAccount} looks at the database next. It is called in every
     * round of the loading cycle, several times a second, and has something to do about once
     * a minute; in between it should cost nothing. Only kept in memory: after a restart the
     * first call looks, and the recorded times decide.
     */
    private static volatile long nextListComparisonAt = 0;

    /**
     * How long after a comparison of an account's lists with the peers' the next one is due,
     * in milliseconds: REGISTRY_LIST_COMPARISON_INTERVAL seconds, a day by default. 0 or less
     * switches the comparisons off. Read when needed, not once, which costs nothing here and
     * lets tests set it.
     */
    static long listComparisonIntervalMs() {
        return 1000L * Long.parseLong(Utils.getEnv("REGISTRY_LIST_COMPARISON_INTERVAL", "86400"));
    }

    /**
     * Compares the lists of one loaded account with the peers' and takes what they lack, if a
     * comparison is due. Called by {@link #LOAD_FULL} when it has no account to load.
     *
     * <p>
     * {@link #LOAD_FULL} compares an account's lists with every peer when it loads the account.
     * After that, new nanopubs only arrive in the peers' streams of what they stored, so a gap
     * stays: when no peer answered while the account was loaded, when the list of a peer could
     * not be read and was passed over, or when a peer put a nanopub on its list that it had
     * stored earlier, which its stream does not bring again (issue #271).
     *
     * <p>
     * The accounts are taken in turn, the one compared longest ago first, each once per
     * {@link #listComparisonIntervalMs}, and spread evenly over that interval, so that the peers
     * get a few small requests a minute and not a burst a day. Nothing here fails the task:
     * a comparison that goes wrong is logged and the account's turn comes again.
     *
     * <p>
     * An account that was looked at is recorded as compared whatever came of it, and so goes
     * to the back of the line. The line would otherwise stop at the first account that has
     * nothing to compare, with all the others behind it never getting their turn.
     *
     * @param s the MongoDB client session
     */
    static void compareNextLoadedAccount(ClientSession s) {
        long now = System.currentTimeMillis();
        compareNextAwaitingAccount(s, now);
        if (now < nextListComparisonAt) {
            return;
        }
        try {
            long interval = listComparisonIntervalMs();
            if (interval <= 0 || RegistryPeerConnector.livePeerUrls().isEmpty()) {
                nextListComparisonAt = now + 60_000;
                return;
            }
            Document loadedAccounts = new Document("status", loaded.getValue()).append("pubkey", new Document("$ne", "$"));
            // The loaded account whose lists were compared longest ago, or never.
            Document next = collection(Collection.ACCOUNTS.toString()).aggregate(s, List.of(
                    new Document("$match", loadedAccounts),
                    new Document("$lookup", new Document("from", LIST_COMPARISONS).append("localField", "pubkey")
                            .append("foreignField", "_id").append("as", "comparison")),
                    new Document("$project", new Document("pubkey", 1).append("comparedAt",
                            new Document("$ifNull", List.of(new Document("$arrayElemAt", List.of("$comparison.comparedAt", 0)), new Date(0))))),
                    new Document("$sort", new Document("comparedAt", 1).append("pubkey", 1)),
                    new Document("$limit", 1))).first();
            if (next == null) {
                nextListComparisonAt = now + 60_000;
                return;
            }
            long due = next.getDate("comparedAt").getTime() + interval;
            if (due > now) {
                nextListComparisonAt = due;
                return;
            }
            long accounts = collection(Collection.ACCOUNTS.toString()).countDocuments(s, loadedAccounts);
            nextListComparisonAt = now + interval / Math.max(1, accounts);
            compareListsWithPeers(s, next.getString("pubkey"));
        } catch (RuntimeException ex) {
            logger.warn("Comparing the lists of a loaded account with the peers failed: {}", ex.getMessage(), ex);
            nextListComparisonAt = now + 60_000;
        }
    }

    /**
     * When {@link #compareNextAwaitingAccount} looks at the database next. Only kept in memory,
     * like {@link #nextListComparisonAt}.
     */
    private static volatile long nextAwaitingComparisonAt = 0;

    /**
     * The least time between two comparisons of accounts that wait for peers, in milliseconds,
     * so that many such accounts at once, as when a peer is set up anew while this registry
     * loads its accounts, cost the peers a few small requests a minute.
     */
    private static final long AWAITING_COMPARISON_PACE_MS = 10_000;

    /**
     * How long after a comparison of an account's lists with peers that had not loaded the
     * account yet the next one is due, in milliseconds: REGISTRY_LIST_COMPARISON_RETRY_INTERVAL
     * seconds, five minutes by default. 0 or less switches the waiting for such peers off.
     */
    static long listComparisonRetryIntervalMs() {
        return 1000L * Long.parseLong(Utils.getEnv("REGISTRY_LIST_COMPARISON_RETRY_INTERVAL", "300"));
    }

    /**
     * The peers, among those that answered, that have not loaded the account of a pubkey yet:
     * they do not report its list of all nanopubs as loaded, or not at all.
     *
     * <p>
     * Such a peer is not one that holds nothing of the pubkey. A registry stores the nanopubs
     * of a pubkey that is not approved yet without listing them, and lists them when it loads
     * the account ({@link #listStoredNanopubs}). Until then its lists do not show what it holds.
     *
     * @param peerLists the lists of the pubkey by peer, as {@link NanopubLoader#retrieveListsFromPeers} gives them
     * @return the URLs of those peers, sorted
     */
    static List<String> peersYetToLoad(Map<String, Map<String, NanopubLoader.PeerList>> peerLists) {
        List<String> yetToLoad = new ArrayList<>();
        peerLists.forEach((peer, lists) -> {
            NanopubLoader.PeerList all = lists.get("$");
            if (all == null || !all.loaded()) {
                yetToLoad.add(peer);
            }
        });
        Collections.sort(yetToLoad);
        return yetToLoad;
    }

    /**
     * Records that an account {@link #LOAD_FULL} has just loaded still has to be compared with
     * peers that had not loaded it themselves.
     *
     * <p>
     * The peers approve a pubkey at about the same time. Until then each registry has taken
     * what it could of the pubkey's nanopubs out of its own allowance for unapproved publishing,
     * so they hold different ones, on no list. The registry that loads the account first
     * therefore finds nothing on the lists of the others, and what they list a moment later
     * does not come in their streams, which only bring what they store. The comparison of the
     * lists is only complete when it has been made with the list a peer has loaded, so the
     * account is compared again every {@link #listComparisonRetryIntervalMs} until every such
     * peer has loaded it (see {@link #compareNextAwaitingAccount}).
     *
     * @param s         the MongoDB client session
     * @param ph        the pubkey
     * @param yetToLoad the peers that have not loaded the account, as {@link #peersYetToLoad} gives them
     */
    static void awaitPeersYetToLoad(ClientSession s, String ph, List<String> yetToLoad) {
        if (yetToLoad.isEmpty() || listComparisonIntervalMs() <= 0 || listComparisonRetryIntervalMs() <= 0) {
            return;
        }
        logger.info("Pubkey {}: {} peer(s) have not loaded this account yet; its lists are compared with theirs when they have", ph, yetToLoad.size());
        Date now = new Date();
        // The load has compared the lists with the peers that have them, so this is a comparison.
        collection(LIST_COMPARISONS).replaceOne(s, new Document("_id", ph),
                new Document("_id", ph).append("comparedAt", now).append("added", 0L)
                        .append("awaitedPeers", yetToLoad).append("awaitingSince", now),
                new ReplaceOptions().upsert(true));
        nextAwaitingComparisonAt = Math.min(nextAwaitingComparisonAt, now.getTime() + listComparisonRetryIntervalMs());
    }

    /**
     * Compares the lists of one account that waits for peers to load it (see
     * {@link #awaitPeersYetToLoad}) with the peers' again, if that is due: the one compared
     * longest ago, each once per {@link #listComparisonRetryIntervalMs}. The waiting ends when
     * the peers have loaded the account, which {@link #compareListsWithPeers} sees and records,
     * and after {@link #listComparisonIntervalMs} at the latest: a peer may never approve the
     * pubkey, and from then on the account is compared once per interval like every other.
     *
     * @param s   the MongoDB client session
     * @param now the current time
     */
    private static void compareNextAwaitingAccount(ClientSession s, long now) {
        if (now < nextAwaitingComparisonAt) {
            return;
        }
        try {
            long interval = listComparisonIntervalMs();
            long retry = listComparisonRetryIntervalMs();
            if (interval <= 0 || retry <= 0 || RegistryPeerConnector.livePeerUrls().isEmpty()) {
                nextAwaitingComparisonAt = now + 60_000;
                return;
            }
            Document next = collection(LIST_COMPARISONS).find(s, exists("awaitingSince"))
                    .sort(new Document("comparedAt", 1).append("_id", 1)).first();
            if (next == null) {
                nextAwaitingComparisonAt = now + 60_000;
                return;
            }
            String ph = next.getString("_id");
            Document noLongerAwaiting = new Document("$unset", new Document("awaitedPeers", "").append("awaitingSince", ""));
            if (next.getDate("awaitingSince").getTime() + interval <= now) {
                logger.info("Pubkey {}: peers have not loaded this account within the comparison interval; no longer waiting for them", ph);
                collection(LIST_COMPARISONS).updateOne(s, new Document("_id", ph), noLongerAwaiting);
                return;
            }
            if (!has(s, Collection.ACCOUNTS.toString(), new Document("pubkey", ph).append("status", loaded.getValue()))) {
                // Not approved any more, or at its quota: its lists take nothing from the peers.
                collection(LIST_COMPARISONS).updateOne(s, new Document("_id", ph), noLongerAwaiting);
                return;
            }
            long due = next.getDate("comparedAt").getTime() + retry;
            if (due > now) {
                nextAwaitingComparisonAt = due;
                return;
            }
            nextAwaitingComparisonAt = now + Math.min(retry, AWAITING_COMPARISON_PACE_MS);
            compareListsWithPeers(s, ph);
        } catch (RuntimeException ex) {
            logger.warn("Comparing the lists of an account with the peers that had not loaded it failed: {}", ex.getMessage(), ex);
            nextAwaitingComparisonAt = now + 60_000;
        }
    }

    /**
     * Compares the lists of a pubkey with the peers' and loads what they lack, as far as the
     * pubkey's quota allows, for {@link #compareNextLoadedAccount}.
     *
     * <p>
     * Only peers that report the checksums of their lists are compared with. A peer that does
     * not, a version before issue #266, would be asked for its lists every time, with nothing
     * to tell whether they differ. If no peer reports any, there is nothing to compare with:
     * no peer answered, or the pubkey has no nanopubs on any of them, as an empty list has no
     * checksum. That is recorded like a comparison that found nothing, so that the turn goes
     * to the next account and comes back to this one an interval later.
     *
     * @param s  the MongoDB client session
     * @param ph the pubkey
     */
    static void compareListsWithPeers(ClientSession s, String ph) {
        Map<String, Map<String, NanopubLoader.PeerList>> peerLists = new LinkedHashMap<>();
        Map<String, Map<String, NanopubLoader.PeerList>> answers = NanopubLoader.retrieveListsFromPeers(ph);
        answers.forEach((peer, lists) -> {
            Map<String, NanopubLoader.PeerList> withChecksum = new HashMap<>();
            lists.forEach((typeHash, list) -> {
                if (list.checksum() != null) {
                    withChecksum.put(typeHash, list);
                }
            });
            if (!withChecksum.isEmpty()) {
                peerLists.put(peer, withChecksum);
            }
        });
        long before = AgentFilter.getPublishedCount(s, ph);
        try {
            if (peerLists.isEmpty()) {
                logger.debug("Pubkey {}: no peer reports the checksums of its lists; nothing to compare with", ph);
            } else {
                // The list of all its nanopubs if that fits, and otherwise list by list, so that
                // a list that does not fit as a whole does not keep the others from being
                // compared (issue #287). The peers' lists hold what this registry has, as a rule,
                // so it is the quota as a whole that their list of all nanopubs has to fit into.
                for (String typeHash : loadOrder(s, ph, peerLists, AgentFilter.getQuota(s, ph))) {
                    loadListFromPeers(s, ph, typeHash, peerLists, new AtomicLong());
                }
            }
        } catch (RuntimeException ex) {
            // Recorded all the same, so that one list that cannot be read does not keep the
            // other accounts from their turn.
            logger.warn("Pubkey {}: a list could not be read from the peers that differ: {}", ph, ex.getMessage());
        }
        long added = AgentFilter.getPublishedCount(s, ph) - before;
        if (added > 0) {
            logger.info("Pubkey {}: took {} nanopub(s) from the peers that its lists lacked", ph, added);
        }
        Document comparison = new Document("_id", ph).append("comparedAt", new Date()).append("added", added);
        Document previous = collection(LIST_COMPARISONS).find(s, new Document("_id", ph)).first();
        Date awaitingSince = previous == null ? null : previous.getDate("awaitingSince");
        if (awaitingSince != null) {
            // Still awaited: the peers that say again that they have not loaded the account,
            // and the awaited ones that did not answer this time. A comparison that is not
            // waiting already does not start to: that is for an account that was just loaded.
            List<String> awaited = new ArrayList<>(peersYetToLoad(answers));
            for (String peer : previous.getList("awaitedPeers", String.class, List.of())) {
                if (!answers.containsKey(peer) && !awaited.contains(peer)) {
                    awaited.add(peer);
                }
            }
            Collections.sort(awaited);
            if (awaited.isEmpty()) {
                logger.info("Pubkey {}: the peers have loaded this account, and its lists are compared with theirs", ph);
            } else if (awaitingSince.getTime() + listComparisonIntervalMs() > System.currentTimeMillis()) {
                comparison.append("awaitedPeers", awaited).append("awaitingSince", awaitingSince);
            }
        }
        collection(LIST_COMPARISONS).replaceOne(s, new Document("_id", ph), comparison, new ReplaceOptions().upsert(true));
    }

    /**
     * Loads a list of a pubkey for {@link #LOAD_FULL}, from every peer whose copy holds other
     * nanopubs than this registry's, as far as the pubkey's quota allows.
     *
     * <p>
     * A copy that has more new entries than the quota has room for is left out as a whole
     * (see {@link AgentFilter#seemsToFit}, issue #287): a peer with a larger quota for the
     * pubkey, or one that enforces none, would otherwise fill this registry's quota up with
     * a part of its list. The copy of another peer that fits is still taken.
     *
     * <p>
     * The peers are asked one after the other, each for what comes after this registry's list
     * as it stands by then (checksum skip-ahead). A peer whose list ends in the checksum of
     * this registry's list holds the same nanopubs and is not asked, nor is one without the
     * list. A peer that reports no checksum, as versions before issue #266 do, is asked.
     *
     * <p>
     * A peer whose list cannot be read to the end is passed over, as long as the list of
     * another one is in: a failing task is run again right away, so one peer that keeps
     * failing would otherwise keep every account from being loaded. If no list is in, the
     * failure is thrown, and the task is run again.
     *
     * @param s           the MongoDB client session
     * @param ph          the pubkey
     * @param typeHash    the list, "$" for the one of all nanopubs of the pubkey
     * @param peerLists   the lists of the pubkey on the peers, as
     *                    {@link NanopubLoader#retrieveListsFromPeers} gives them
     * @param totalLoaded counts the nanopubs loaded
     */
    private static void loadListFromPeers(ClientSession s, String ph, String typeHash,
                                          Map<String, Map<String, NanopubLoader.PeerList>> peerLists, AtomicLong totalLoaded) {
        boolean maintenanceList = AgentFilter.isMaintenanceList(typeHash, ph);
        // Set once the quota is reached, after which the rest of the list is not downloaded.
        AtomicBoolean full = new AtomicBoolean(false);
        boolean listIsIn = false;
        RuntimeException failure = null;
        for (Map.Entry<String, Map<String, NanopubLoader.PeerList>> peer : peerLists.entrySet()) {
            if (full.get() || (!maintenanceList && AgentFilter.isOverQuota(s, ph))) {
                logger.info("Pubkey {} has reached its quota; not loading (more of) its list {}", ph, typeHash);
                return;
            }
            NanopubLoader.PeerList peerList = peer.getValue().get(typeHash);
            if (peerList == null) {
                continue;
            }
            if (peerList.checksum() != null && peerList.checksum().equals(getListChecksum(s, ph, typeHash))) {
                logger.debug("Pubkey {}, typeHash={}: peer {} holds the same nanopubs", ph, typeHash, peer.getKey());
                listIsIn = true;
                continue;
            }
            if (!AgentFilter.seemsToFit(s, ph, typeHash, peerList.size())) {
                logger.info("Pubkey {}, typeHash={}: the {} entries of peer {} do not fit into the room its quota has left ({}); leaving the list out",
                        ph, typeHash, peerList.size(), peer.getKey(), AgentFilter.getRoom(s, ph));
                continue;
            }
            String checksums = buildChecksumFallbacks(s, ph, typeHash);
            logger.debug("Pubkey {}, typeHash={}: loading from peer {} after checksums {}", ph, typeHash, peer.getKey(), checksums);
            try (var stream = NanopubLoader.retrieveNanopubsFromPeer(peer.getKey(), typeHash, ph, checksums)) {
                if (stream != null) {
                    loadPeerList(stream, ph, maintenanceList, full, totalLoaded);
                    listIsIn = true;
                }
            } catch (RuntimeException ex) {
                logger.warn("Pubkey {}, typeHash={}: loading from peer {} failed: {}", ph, typeHash, peer.getKey(), ex.getMessage());
                failure = ex;
            }
        }
        if (failure != null && !listIsIn) {
            throw failure;
        }
    }

    /**
     * Loads a list that a peer serves onto the lists of a pubkey, for {@link #LOAD_FULL}, as far
     * as the pubkey's quota allows. Once the quota is reached, the rest of the list is not
     * downloaded, which {@code full} records; a list of maintenance nanopubs is read to the end,
     * as they have a margin beyond the quota.
     */
    static void loadPeerList(Stream<MaybeNanopub> stream, String ph, boolean maintenanceList, AtomicBoolean full, AtomicLong totalLoaded) {
        NanopubLoader.loadStreamInParallel(stream.takeWhile(m -> !full.get()), np -> {
            try (ClientSession ws = RegistryDB.getClient().startSession()) {
                if (!CoverageFilter.isCovered(ws, np)) {
                    logger.debug("Pubkey {}: nanopub {} not covered; skipping", ph, np);
                    return;
                }
                if (!AgentFilter.isOverQuotaFor(ws, ph, np)) {
                    loadNanopub(ws, np, ph, "$");
                    totalLoaded.incrementAndGet();
                } else if (!maintenanceList) {
                    logger.debug("Pubkey {} hit quota mid-stream; not reading on after {}", ph, np.getUri());
                    full.set(true);
                }
            }
        });
    }

    /**
     * Puts the nanopubs of a pubkey that this registry holds but has not listed onto the
     * pubkey's lists, as far as its quota allows. Called by {@link #LOAD_FULL} after it has
     * loaded the pubkey's lists from the peers.
     *
     * <p>
     * A nanopub of a pubkey that is not approved yet is stored without being listed, whether
     * it was POSTed here or taken from a peer. Once the pubkey is approved, the peers' lists of
     * it do not necessarily have it either: the peers stored it the same way. Optional loading
     * used to list such nanopubs, when it got to their pubkey before the pubkey was approved,
     * and does not run at all under quota enforcement (issue #221).
     *
     * @param mongoSession the MongoDB client session
     * @param pubkeyHash   the pubkey
     * @param listed       counts the nanopubs listed here
     */
    private static void listStoredNanopubs(ClientSession mongoSession, String pubkeyHash, AtomicLong listed) {
        try (MongoCursor<Document> stored = collection(Collection.NANOPUBS.toString())
                .find(mongoSession, new Document("pubkey", pubkeyHash))
                .projection(new Document("_id", 1).append("fullId", 1)).cursor()) {
            while (stored.hasNext()) {
                Document d = stored.next();
                if (has(mongoSession, "listEntries", new Document("pubkey", pubkeyHash).append("type", "$").append("np", d.getString("_id")))) {
                    continue;
                }
                Nanopub np = NanopubLoader.retrieveLocalNanopub(mongoSession, d.getString("fullId"));
                if (np == null || AgentFilter.isOverQuotaFor(mongoSession, pubkeyHash, np)) {
                    continue;
                }
                if (CoverageFilter.isCovered(mongoSession, np)) {
                    loadNanopub(mongoSession, np, pubkeyHash, "$");
                    listed.incrementAndGet();
                }
            }
        }
    }

    /**
     * Stages the endorsements of an account for this cycle, from this registry's own endorsement
     * list of the account's pubkey. Called by {@link #LOAD_CORE} after it has loaded what the
     * peers add to that list.
     *
     * <p>
     * Endorsements used to be taken from the stream of the one peer that list was fetched from,
     * so a peer that lacked some of them, being behind or stale, removed them from the cycle,
     * while those of a nanopub the store refused, unsigned or signed with another key, counted
     * all the same (issue #265). The list holds only nanopubs this registry has verified and
     * stored, and an entry is never taken off it again. Retracted endorsements are on it as
     * well, as on the peers' lists; LOAD_DECLARATIONS sees to them.
     *
     * <p>
     * What counts is the same as before on peers that agree: the nanopubs on the endorsement
     * list. A nanopub gets there by having the endorsement type, which it has when
     * {@code npx:approvesOf} is the only predicate of its assertion or it declares the type, or
     * by invalidating one that is there. An {@code npx:approvesOf} statement in any other
     * nanopub is not on a peer's list either, and never counted.
     *
     * @param mongoSession the MongoDB client session
     * @param agentId      the agent of the account
     * @param pubkeyHash   the pubkey of the account
     */
    static void stageEndorsements(ClientSession mongoSession, String agentId, String pubkeyHash) {
        try (MongoCursor<Document> entries = collection("listEntries")
                .find(mongoSession, new Document("pubkey", pubkeyHash).append("type", ENDORSE_TYPE_HASH))
                .sort(ascending("position"))
                .projection(new Document("np", 1)).cursor()) {
            while (entries.hasNext()) {
                String sourceNpId = entries.next().getString("np");
                Nanopub nanopub;
                try {
                    // From the store. Should the store have lost a listed nanopub, it is fetched
                    // from the peers and stored again: the list fetch above no longer brings
                    // it, as it only asks for what comes after the end of the list.
                    nanopub = NanopubLoader.retrieveNanopub(mongoSession, sourceNpId);
                } catch (RuntimeException ex) {
                    logger.warn("Pubkey {}: listed endorsement {} is neither in the store nor on a peer; skipping it", pubkeyHash, sourceNpId);
                    continue;
                }
                if (!NanopubLoader.hasArtifactCode(nanopub, sourceNpId)) {
                    // Checked where it is fetched too. Here once more, as trust is built on it.
                    logger.warn("Pubkey {}: the nanopub retrieved for the listed endorsement {} is another one ({}); skipping it", pubkeyHash, sourceNpId, nanopub.getUri());
                    continue;
                }
                for (Statement st : nanopub.getAssertion()) {
                    if (!st.getPredicate().equals(Utils.APPROVES_OF)) {
                        continue;
                    }
                    if (!(st.getObject() instanceof IRI)) {
                        continue;
                    }
                    if (!agentId.equals(st.getSubject().stringValue())) {
                        continue;
                    }
                    String objStr = st.getObject().stringValue();
                    if (!TrustyUriUtils.isPotentialTrustyUri(objStr)) {
                        continue;
                    }
                    String endorsedNpId = TrustyUriUtils.getArtifactCode(objStr);
                    Validate.notNull(endorsedNpId);
                    Document endorsement = new Document("agent", agentId)
                            .append("pubkey", pubkeyHash)
                            .append("endorsedNanopub", endorsedNpId)
                            .append("source", sourceNpId);
                    if (!has(mongoSession, "endorsements_loading", endorsement)) {
                        insert(mongoSession, "endorsements_loading",
                                endorsement.append("status", toRetrieve.getValue()));
                    }
                }
            }
        }
    }

    private static void setServerStatus(ClientSession mongoSession, ServerStatus status) {
        setValue(mongoSession, Collection.SERVER_INFO.toString(), "status", status.toString());
    }

    private static ServerStatus getServerStatus(ClientSession mongoSession) {
        Object status = getValue(mongoSession, Collection.SERVER_INFO.toString(), "status");
        if (status == null) {
            throw new RuntimeException("Illegal DB state: serverInfo status unavailable");
        }
        return ServerStatus.valueOf(status.toString());
    }

    /**
     * Decides whether an introduction replaces the one an account currently takes its name,
     * name timestamp and authorizing introduction from.
     *
     * <p>
     * An account can have several introductions, and they are met in an order that depends
     * on how the endorsements happen to be listed. The choice must not depend on that order:
     * the three values are published in the trust state, so a choice that flips from one
     * cycle to the next would publish a new state each time (issue #223). This is therefore a
     * total order: an introduction with a name comes before one without, then the one created
     * later (a dated one before an undated one), then the one with the smaller URI.
     *
     * @param name      the name the candidate introduction gives, or null
     * @param createdAt when the candidate introduction was created, or null
     * @param nanopub   the URI of the candidate introduction
     * @param current   the account as recorded so far
     * @return true if the candidate comes before the introduction recorded on the account
     */
    static boolean introTakesPrecedence(String name, Date createdAt, String nanopub, Document current) {
        boolean currentHasName = current.getString("name") != null;
        if ((name != null) != currentHasName) {
            return name != null;
        }
        Date currentCreatedAt = current.getDate("nameCreatedAt");
        if (!Objects.equals(createdAt, currentCreatedAt)) {
            if (createdAt == null || currentCreatedAt == null) {
                return createdAt != null;
            }
            return createdAt.after(currentCreatedAt);
        }
        String currentNanopub = current.getString("introNanopub");
        if (nanopub == null || currentNanopub == null) {
            return nanopub != null && currentNanopub == null;
        }
        return nanopub.compareTo(currentNanopub) < 0;
    }

    /**
     * Whether a changed trust state is to be held back in this cycle because the cycle has
     * handed accounts to the loader (see {@link #PUBLISH_TRUST_STATE}).
     *
     * @param s          the MongoDB client session
     * @param cycle      what identifies the current cycle, or null if unknown
     * @param heldBackAt the cycle a trust state was last held back in, if the run before
     *                   this one did so, otherwise null
     * @return true if nothing is to be published in this cycle
     */
    private static boolean awaitsNewlyApprovedAccounts(ClientSession s, String cycle, String heldBackAt) {
        if (cycle == null) {
            return false;
        }
        if (heldBackAt != null && !heldBackAt.equals(cycle)) {
            // The cycle before this one held back already. (A value equal to this cycle is
            // from an earlier run of this task in the same cycle, which decides the same.)
            return false;
        }
        Object newlyToLoad = getValue(s, Collection.SERVER_INFO.toString(), "accountsNewlyToLoad");
        if (!(newlyToLoad instanceof Number n) || n.intValue() <= 0) {
            return false;
        }
        // A count left behind by an earlier version, which did not record it on a registry
        // without trust calculation, must hold nothing back, so make sure it is about accounts
        // that are in fact waiting.
        return has(s, Collection.ACCOUNTS.toString(), awaitingFullLoad());
    }

    /**
     * Whether every one of the given accounts is already part of the trust state recorded
     * under the given hash, so that publishing them would not add an account to it.
     *
     * @param s            the MongoDB client session
     * @param recordedHash the hash of the recorded trust state, or null if there is none
     * @param accounts     the accounts that would be published
     * @return true if no account would be added; false also if that cannot be told, for want
     * of the recorded snapshot
     */
    private static boolean addsNoAccount(ClientSession s, String recordedHash, List<Document> accounts) {
        if (recordedHash == null) {
            return false;
        }
        Document recorded = collection(Collection.TRUST_STATE_SNAPSHOTS.toString())
                .find(s, new Document("_id", recordedHash))
                .projection(new Document("accounts.agent", 1).append("accounts.pubkey", 1))
                .first();
        if (recorded == null || recorded.get("accounts") == null) {
            return false;
        }
        Set<String> recordedKeys = new HashSet<>();
        for (Document a : recorded.getList("accounts", Document.class)) {
            recordedKeys.add(a.getString("agent") + "|" + a.getString("pubkey"));
        }
        for (Document a : accounts) {
            if (!recordedKeys.contains(a.getString("agent") + "|" + a.getString("pubkey"))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Reads the accounts a trust state publishes, in the order they are hashed and stored in.
     *
     * <p>
     * Left out are the synthetic root and every account still in {@code toLoad}, which is an
     * internal staging status for accounts that cannot be served yet: an account enters the
     * published trust state when it becomes loaded, which is then a change of that state
     * (issue #119).
     *
     * @param s the MongoDB client session
     * @return the published accounts
     */
    private static List<Document> readPublishedAccounts(ClientSession s) {
        List<Document> accounts = new ArrayList<>();
        for (Document a : collection(Collection.ACCOUNTS.toString()).find(s)) {
            String pubkey = a.getString("pubkey");
            if ("$".equals(pubkey)) {
                continue;
            }
            if (toLoad.getValue().equals(a.getString("status"))) {
                continue;
            }
            accounts.add(new Document()
                    .append("pubkey", pubkey)
                    .append("agent", a.getString("agent"))
                    .append("name", a.getString("name"))
                    .append("nameCreatedAt", a.get("nameCreatedAt"))
                    .append("introNanopub", a.getString("introNanopub"))
                    .append("status", a.getString("status"))
                    .append("depth", a.get("depth"))
                    .append("pathCount", a.get("pathCount"))
                    .append("ratio", a.get("ratio"))
                    .append("quota", a.get("quota")));
        }
        accounts.sort(RegistryDB.TRUST_STATE_ACCOUNT_ORDER);
        return accounts;
    }

    /**
     * Reads the agent-level endorsement edges a trust state publishes, in the order they are
     * hashed and stored in (nanopub-query#184).
     *
     * <p>
     * trustEdges is cumulative across cycles and never rebuilt, so membership in a state
     * comes from filtering: only non-invalidated edges whose endpoints are both among the
     * published accounts. The bootstrap seed rows (agent "$") fall out of the same filter.
     *
     * @param s        the MongoDB client session
     * @param accounts the published accounts
     * @return the published edges
     */
    private static List<Document> readPublishedEdges(ClientSession s, List<Document> accounts) {
        Set<String> publishedAccountKeys = new HashSet<>();
        for (Document a : accounts) {
            publishedAccountKeys.add(a.getString("agent") + "|" + a.getString("pubkey"));
        }
        List<Document> publishedEdges = new ArrayList<>();
        Set<String> edgeSourceAcs = new HashSet<>();
        for (Document e : collection("trustEdges").find(s, new Document("invalidated", false))) {
            if (!publishedAccountKeys.contains(e.getString("fromAgent") + "|" + e.getString("fromPubkey"))
                    || !publishedAccountKeys.contains(e.getString("toAgent") + "|" + e.getString("toPubkey"))) {
                continue;
            }
            publishedEdges.add(e);
            edgeSourceAcs.add(e.getString("source"));
        }
        // An edge's 'source' is the endorsement nanopub's artifact code; the envelope carries
        // its full URI (matching the introNanopub field), resolved from the local nanopub
        // store. An endorsement was by definition loaded, so the fallback for a missing local
        // copy is a resolver-form URI rather than dropping the edge.
        Map<String, String> sourceUriByAc = new HashMap<>();
        if (!edgeSourceAcs.isEmpty()) {
            for (Document d : collection(Collection.NANOPUBS.toString())
                    .find(s, new Document("_id", new Document("$in", new ArrayList<>(edgeSourceAcs))))
                    .projection(new Document("fullId", 1))) {
                if (d.getString("fullId") != null) {
                    sourceUriByAc.put(d.getString("_id"), d.getString("fullId"));
                }
            }
        }
        List<Document> edges = new ArrayList<>(publishedEdges.size());
        for (Document e : publishedEdges) {
            String sourceAc = e.getString("source");
            edges.add(new Document()
                    .append("fromAgent", e.getString("fromAgent"))
                    .append("fromPubkey", e.getString("fromPubkey"))
                    .append("toAgent", e.getString("toAgent"))
                    .append("toPubkey", e.getString("toPubkey"))
                    .append("viaNanopub", sourceUriByAc.getOrDefault(sourceAc, "https://w3id.org/np/" + sourceAc)));
        }
        edges.sort(RegistryDB.TRUST_STATE_EDGE_ORDER);
        return edges;
    }

    private static void schedule(ClientSession mongoSession, Task task) {
        schedule(mongoSession, task.asDocument());
    }

    /**
     * Queues the next {@link #UPDATE}, one interval from now, and records the
     * earliest point {@link TrustUpdateTrigger} may move it to.
     *
     * <p>
     * The floor travels on the task document rather than being derived from its
     * {@code not-before}: once an update has been pulled forward, its remaining
     * delay no longer says when the last cycle ended, and a second trigger would
     * compute a floor from a floor and walk the update arbitrarily close to it.
     *
     * @param mongoSession the MongoDB client session
     */
    private static void scheduleUpdate(ClientSession mongoSession) {
        long now = System.currentTimeMillis();
        schedule(mongoSession, new Document()
                .append("not-before", now + UPDATE_INTERVAL_MS)
                .append("not-before-floor", now + UPDATE_MIN_INTERVAL_MS)
                .append("action", UPDATE.name()));
    }

    /**
     * Moves the queued {@link #UPDATE} to the earliest point its floor allows,
     * plus jitter.
     *
     * <p>
     * Never moves it later, and never past the floor, so calling this repeatedly
     * during a burst of arrivals is the same as calling it once.
     *
     * @param mongoSession the MongoDB client session
     * @return whether there was a queued update to act on; {@code false} while a
     * cycle is running, since the update that started it has left the queue
     */
    static boolean pullUpdateForward(ClientSession mongoSession) {
        Document queued = tasksCollection.find(mongoSession, new Document("action", UPDATE.name())).first();
        if (queued == null) {
            return false;
        }
        long now = System.currentTimeMillis();
        // An update queued before this registry knew about floors (an upgrade with one already in
        // the queue) gets one starting now, rather than counting as having no floor at all.
        long floor = queued.getLong("not-before-floor") == null
                ? now + UPDATE_MIN_INTERVAL_MS
                : queued.getLong("not-before-floor");
        long jitter = UPDATE_TRIGGER_JITTER_MS <= 0 ? 0L : Utils.getRandom().nextLong(UPDATE_TRIGGER_JITTER_MS);
        long target = Math.max(now + jitter, floor);
        long current = queued.getLong("not-before");
        if (current <= target) {
            logger.info("Early trust state update requested, but the queued UPDATE is already due in {}ms", current - System.currentTimeMillis());
            return true;
        }
        tasksCollection.updateOne(mongoSession,
                new Document("_id", queued.get("_id")).append("not-before", current),
                new Document("$set", new Document("not-before", target)));
        logger.info("Pulled the next trust state update forward by {}ms; now due in {}ms",
                current - target, target - System.currentTimeMillis());
        return true;
    }

    private static void schedule(ClientSession mongoSession, Document taskDoc) {
        logger.info("Scheduling task: {}", taskDoc.getString("action"));
        tasksCollection.insertOne(mongoSession, taskDoc);
    }

    /**
     * Queues a task unless the same task, with the same parameters, is queued already. A task
     * that is run again after it had queued its successor (because it failed after that, for
     * instance while being removed from the queue) must not queue a second one, which would
     * run the rest of the cycle twice (issue #238).
     *
     * @param mongoSession the MongoDB client session
     * @param taskDoc      the task to queue, as {@link #schedule(ClientSession, Document)} takes it
     */
    private static void scheduleUnlessQueued(ClientSession mongoSession, Document taskDoc) {
        Document sameTask = new Document(taskDoc);
        sameTask.remove("not-before");
        if (tasksCollection.find(mongoSession, sameTask).first() != null) {
            logger.info("Not scheduling task {}: it is queued already", taskDoc.getString("action"));
            return;
        }
        schedule(mongoSession, taskDoc);
    }

}
