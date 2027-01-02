# Nanopub Registry Design

## General Considerations

### Principles

- Registries discriminate which nanopublications to store based on the creator/pubkey and their types
- Registries are configured with quotas per creator/pubkey
- Registries publicly communicate which creator/pubkey and which types they cover, and the applied quotas
- Registries regularly check other registries, and load any nanopublications that have a matching creator/pubkey/type and have available quota


### General Behavior

Content store:

- Each registry stores and provides the content of its nanopublications with a key-value-based lookup with the artifact code (RA...) as key

Identifier lists:

- Each registry keeps various public add-only lists of identifiers that refer to nanopublications in its store
- Each list covers just one pubkey, and can cover either one specific type (e.g. BiodivNanopubs) or all types
- The list of a type holds the nanopublications of that pubkey that have that type, and the ones that invalidate them (see below). A nanopublication is checked for the type on every way onto such a list, also when the list is copied from a peer and while only the introduction and endorsement lists of a pubkey are kept: what does not have the type is stored, but not listed there
- To efficiently synchronize them, these lists keep at each position a checksum of the set of contained identifiers up to that point, which can be used to identify identical sets even when list ordering is different
- Each lists provides index-based lookup on positions (get n-th position in list), identifier (get position of RA... in list), and checksum (get position with checksum XX...)
- Entries are appended by reading the entry with the highest position and inserting at the next one; the unique index on the position arbitrates between concurrent writers, so every checksum is computed from its direct predecessor and the last checksum of a list is the checksum of its whole set (`lists.maxPosition` is a derived counter for displaying list sizes, raised after each insert)
- When loading from a peer, nanopubs are verified and stored in parallel but appended to the lists in the order the peer serves them, so that lists loaded from one another keep the same order and the checksums at the fallback positions used for skip-ahead can match, not only the final one. The ordered appends are computed in memory off each list's tail and written in batches of 100, in order, so a crash can shorten a chain but not punch a hole into it; if another writer appended to a list meanwhile, the affected entries are placed one by one off the actual end of the list

Invalidations (retractions, new versions):

- If a nanopublication invalidates another nanopublication, then the types of the latter also apply to the former, so an invalidating nanopublication is added also to all the lists where the invalidated nanopublication belongs
- This holds whichever of the two a registry receives first, and down a chain of versions: an invalidating nanopublication joins the lists the invalidated one is on when the invalidation is recorded, and any list the invalidated one is put on afterwards. Which nanopublications are on a list therefore does not depend on the order of arrival; only their positions do
- A nanopublication that is on the list of all nanopublications of its pubkey (`$`) is on the lists of its own types too. This has to be seen to where it joins that list as the invalidator of another one, without having been loaded for it: a retraction that was only stored, or loaded for another type, has the type `npx:retracts` of its own. Whoever takes the `$` list as the record of what is listed, as `LOAD_FULL` does when it lists what the registry holds of an account, does not come back to a nanopublication that is on it
- Registries provide backlink lookup to find such invalidating nanopublications for a given nanopublication identifier
- Applying an invalidation (recording it, marking the entries of the invalidated nanopublication, adding the invalidating one to its lists) is repeatable and happens every time the invalidating nanopublication is loaded, not only when it is first stored, so a registry that stopped in between makes up for it on the next load. An invalidation is on record once, enforced by a unique index
- An invalidation only has an effect for the pubkey that made it: it marks the entries of the invalidated nanopublication on that pubkey's lists, and it invalidates a trust edge only if that pubkey signed the nanopublication the edge is sourced from, so nobody can take back somebody else's endorsement. The root edges of an instance are sourced from its setting and are judged by the pubkey that signed the setting

Trusted agents:

- Trust is rooted in a setting nanopublication provided by the registry configuration
- The setting nanopublication provides a list of initial trusted agents (as ID/pubkey pairs)
- For the determination of trusted agents and their quotas, a few core types (introductions and endorsements of other agents) can be loaded for a given pubkey
- For endorsed agents, the core types can be loaded too
- This process is repeated as long as the link of an endorsed agent back to the initial trusted agents is strong enough (based on number of steps and number of other endorsements at each step)
- Based on the endorsement network of the partially loaded agents, it can be determined which agents should be considered trusted (based on the strength and number of endorsement chains)

Quotas:

- Quotas are computed per account from trust path ratios (stored as a `quota` field on each entry in the `accounts` collection)
- A quota configured explicitly for a pubkey in `REGISTRY_COVERAGE_AGENTS` overrides the computed one, and is what gets
  recorded, published and enforced — a trust ratio says how much an agent is trusted, not how much they publish, so
  high-volume publishers need this
- A quota can also be set by nanopublication (issue #220): a *quota grant* is a nanopublication of type `npx:QuotaGrant`
  (declared in its pubinfo with `npx:hasNanopubType`, which is what puts it on the list the grants are read from)
  whose assertion names an account — an agent (`npx:forAgent`) and one of its pubkeys (`npx:hasPublicKeyHash`, or
  `npx:hasPublicKey` with the full key) — and a quota (`npx:hasQuota`), signed with one of the keys listed in
  `REGISTRY_QUOTA_AUTHORITIES` (whitespace-separated pubkey hashes). A grant is published once and reaches every
  registry that lists its signer through the ordinary sync, where the explicit env var needs a configuration change
  and a restart on every host. The trust cycle applies the grants where it records the quotas: an explicit entry wins
  over a grant, a grant over the computed quota; where several current grants name the same account, the most
  recently created nanopublication wins; a retracted or superseded grant stops counting, which lets the one before it
  hold again, so a replacement should supersede its predecessor. A grant that is not plainly one — no agent, a pubkey
  hash that is not 64 lowercase hex characters, two quotas for one account in the same nanopublication — is ignored
  rather than resolved by statement order. A grant is not bounded by `REGISTRY_MAX_USER_QUOTA`, and a quota of 0
  shuts an account off. A registry restricted to some types (`REGISTRY_COVERAGE_TYPES`) only sees grants if
  `npx:QuotaGrant` is among them. See [QuotaGrant.java](src/main/java/com/knowledgepixels/registry/QuotaGrant.java)
- A grant sets a quota and approves nothing: it applies to the account of that agent and pubkey once the trust
  network approves it, and has no effect before that or for any other agent declaring the same key. Approval stays
  with introductions and endorsements, so a registry that does not compute the trust network applies no grants. The
  same holds for the authorities: being listed makes a key's grants count, but only an approved account is loaded in
  full from the peers, so an authority should be an agent the trust network approves and the registry covers (the
  trust cycle logs a warning for one that is not)
- A quota, however it was set (computed, explicit, or by a grant), is part of what a registry publishes about an
  account, and so of its trust state hash (see [Trust State Snapshots](#trust-state-snapshots)): a changed quota is
  published as a new trust state. Registries with different authorities or explicit quotas therefore differ in their
  trust state hash while agreeing in their trust network hash, which is why a registry shows the authorities it
  lists: as `quotaAuthorities` on its main page and in its info JSON, read from the running configuration
- For any trusted agent, if the number of nanopublications found on other registries is smaller than the agent's quota, all nanopublications are loaded
- Nothing is held to a quota unless `REGISTRY_ENFORCE_QUOTA=true`; by default the quotas are computed and published but
  not applied
- Under enforcement, an account that has reached its quota is marked `capped`: loading stops for it and further
  publishing is refused, but it stays a loaded, servable account and stays in the published trust state. A later cycle
  that computes a larger quota for it resumes loading: the account stays `capped`, and in the published trust state,
  marked `resumeLoad` until `LOAD_FULL` has loaded the rest (issue #242)
- Beyond its quota, an account still gets *maintenance* nanopublications in, up to a margin of
  `REGISTRY_QUOTA_MAINTENANCE_MARGIN` percent of its quota (default 1, rounded up, so a quota above 0 leaves room for at
  least one and a quota of 0 for none):
  introductions and endorsements, and the grants of a quota authority (issue #260). An agent that could no longer
  declare a new key or endorse anyone would drop out of the trust network as it stands, and an authority that could no
  longer grant would leave the accounts depending on it at their computed quotas. Retractions and new versions are not
  among them: they count against the quota like any other nanopublication. The margin holds wherever the quota does:
  for POSTs, for nanopublications from peers, and in `LOAD_FULL`
- An account whose lists do not fit into its quota is loaded list by list, so that it is short of its
  longest lists rather than of whatever a peer happens to list last (issue #260). `LOAD_FULL` asks the peers for the sizes
  of the account's lists (`/list/{pubkey}.json`), counts each list with its largest size among them, and loads the lists of maintenance nanopublications first, then the
  others from the shortest to the longest, and the list of all nanopublications last, for the ones without a type. An
  account that fits is loaded from the list of all its nanopublications as before, which keeps
  the peer's order and with it the checksums for skipping ahead
- A list is loaded as a whole or not at all (issue #287): a peer's copy of a list is taken only if the entries it has
  more than this registry's list of that type fit into the room the quota has left. A part of a list has the checksum
  of no list anywhere, so nobody can tell what it holds, and it uses up the room for what the account publishes next.
  So a peer with a larger quota for the account, or one that enforces none, or a store, does not fill the quota up: of
  an account with lists of 1, 99, 10, 345 and 97,730 nanopublications and a quota of 5,200, the first four are loaded
  and 4,745 of the quota stay free. Lists of maintenance nanopublications are exempt, as they are from the quota. The
  test goes by the sizes and is an estimate where the lists hold different nanopublications, so the quota is still
  checked for every nanopublication, and reading a list stops there. It holds for what is loaded by list: in
  `LOAD_FULL`, in the comparisons of loaded accounts, and from stores. Nanopublications that come one by one, POSTed
  or in a peer's stream of what it newly stored, are taken until the quota is reached, so a list that grows that way
  can still end in the middle. An account that is under its quota with a list left out stays `loaded`, not `capped`:
  capped with room left, it would be handed back to `LOAD_FULL` in every trust cycle, and as a loaded account it is
  looked at by the comparisons, which take the list once it fits
- Under enforcement, an approved account that `REGISTRY_COVERAGE_AGENTS` does not cover (no `viaSetting`, and its pubkey
  not listed) is not loaded. The trust cycle stages it as `skipped` rather than `toLoad`, and it is published as such
- Under enforcement, the quotas hold for what comes from peers as much as for POSTs (issue #221): peer sync and the
  legacy connector take a nanopublication only if a POST of it would get in (see
  [Who may publish](#who-may-publish)). One that its approved pubkey has no quota left for is left on the peers, and
  the account is marked `capped`, as `LOAD_FULL` marks it. Otherwise a registry that does not enforce quotas, or a
  peer with a larger quota for a pubkey, would pass on everything that this registry refuses
- When `LOAD_FULL` loads an account, it also lists the nanopublications of the pubkey that the registry holds without
  having listed them, as far as the quota allows: those of a pubkey that is not approved are stored without being
  listed, whether POSTed or taken from a peer, and once it is approved the peers' lists need not have them either
- Unapproved pubkeys are rationed rather than refused, so that the trust network stays enterable — see
  [Publishing responses](#publishing-responses)


### Complexity

- Storing nanopublications in the key-value-based content store is _linear_ with respect to the number of nanopubliations
- Retrieval time of a single nanopublication by ID is _constant_
- Checking for other registries that host the nanopublications of a particular creator/pubkey/type is _linear_ with respect to the number of registries in the network, and _constant_ with proper local caching
- Loading all nanopublications of a given creator/pubkey/type from a registry is _linear_ with respect to the number of nanopublications to be loaded
- Checking whether a nanopublication list of given creator/pubkey/type is different from that of another registry (except for ordering) is _constant_ due to checksum
- Determining the difference of the list of given creator/pubkey/type with that of another registry is _linear_ with respect to the lengths of the lists in the worst case, and likely _sub-linear_ in practice with the use of checksums (in particular if registries make an effort to preserve the ordering of lists found on other registries)


### Scalability

- Registries can restrict themselves to small subsets of creators/pubkeys and/or types, and therefore the global set of nanopublications can be distributed across as many servers as needed
- Any subset defined by creator/pubkey/type can be efficiently located and loaded (by other registries, query services, and other tools)
- Approval of new trusted agents can be done by any existing trusted agent (with sufficiently strong trust chains), and therefore doesn't depend on a single bottleneck
- Arbitrarily large datasets can be published, by setting up dedicated registry instances and using dedicated pubkeys if quotas of existing general registries don't suffice


### Robustness

- Inclusion in a registry requires signature with a pubkey that is considered trusted, which prevents flooding with nanopublications that are not signed with one of these pubkeys
- If a pubkey is compromised, the quota limits the possible flooding
- Once a compromised pubkey is identified as such, the respective nanopublications can be efficiently unloaded from a registry, as all lists are clearly separated by pubkey


## HTTP API

All responses include the following headers:

- `Nanopub-Registry-Status` — registry status (`launching`, `coreLoading`, `coreReady`, `updating`, `ready`)
- `Nanopub-Registry-Setup-Id` — unique ID, changes on reset
- `Nanopub-Registry-Trust-State-Counter` — incremented on trust state changes
- `Nanopub-Registry-Last-Trust-State-Update` — ISO 8601 timestamp of last trust state update
- `Nanopub-Registry-Trust-State-Hash` — SHA256 hash of what this registry currently publishes as its trust state; the key of the current snapshot
- `Nanopub-Registry-Trust-Network-Hash` — SHA256 hash of the trust paths alone, comparable between registries; left out by a registry that has no trust paths
- `Nanopub-Registry-SeqNum` — max sequence number from nanopubs collection (monotonic cursor for sync, may have gaps)
- `Nanopub-Registry-Nanopub-Count` — approximate number of nanopubs (via `estimatedDocumentCount`)
- `Nanopub-Registry-Load-Counter` — same as SeqNum (transition compatibility for old peers)
- `Nanopub-Registry-Test-Instance` — `true` if this is a test instance
- `Nanopub-Registry-Read-Only` — `true` if this registry serves a fixed registry file (see Read-only Mode)
- `Nanopub-Registry-Store-Checksum` — only from a read-only registry: the checksum over all nanopubs it holds
- `Nanopub-Registry-Directory` — `true` from the root of a directory of stores (see Read-only Mode), which sends no setup id or load counter
- `Nanopub-Registry-Store` — on a nanopub served by a directory: the name of the store it comes from
- `Nanopub-Registry-Coverage-Types` — comma-separated type hashes this registry covers (absent if all types covered)

Endpoints:

- `GET /` — registry info (HTML or JSON via `/.json`)
- `GET /list` — all accounts (JSON)
- `GET /list/{pubkeyHash}` — all lists for a pubkey (JSON), each with its size (`maxPosition`) and the `checksum` of its last entry
- `GET /list/{pubkeyHash}/{typeHash}.json` — list entries with positions and checksums (JSON)
- `GET /list/{pubkeyHash}/{typeHash}.jelly` — nanopubs in a list (Jelly binary stream)
- `GET /pubkeys` — all pubkey hashes (JSON)
- `GET /agent/{agentId}` — agent info (JSON)
- `GET /agents` — all agents (JSON)
- `GET /np/{artifactCode}` — single nanopub (TriG, Jelly, JSON-LD, NQ, XML, or HTML)
- `POST /` — submit a nanopub (TriG or other RDF format)

See [MainVerticle.java](src/main/java/com/knowledgepixels/registry/MainVerticle.java).

### Publishing responses

`POST /` answers `201` on success. A refusal puts the reason in the response **body** as plain text, and repeats it
in the HTTP reason phrase as a summary — the body is the authoritative copy, since HTTP/2 has no reason phrases and
many clients never surface them.

The status says what *kind* of refusal it is, which is what a publishing client acts on. nanopub-java treats `400`,
`409`, `413`, `415` and `422` as a permanent rejection of that nanopublication, retries `408`, `429` and `5xx` with
backoff, and moves on to the next registry on `401`, `403`, `404` and `405`:

| Status | Meaning | Causes |
|---|---|---|
| `400` | The body is not a nanopublication | malformed nanopub, unparseable RDF |
| `403` | This registry will not take it, another one may | types not covered, pubkey not authorized, quota exhausted, unapproved publishing switched off entirely, a nanopublication of an unapproved pubkey without a recent creation time, `npx:ProtectedNanopub` on a public instance |
| `413` | Over a limit every registry enforces | more than 1200 triples, over 1,000,000 bytes |
| `422` | Breaks a content rule every registry enforces | `dct:created` more than 60 s in the future, graph URI outside the nanopub URI, artifact code that does not verify, no valid signature |
| `429` | This registry will not take it *yet*, with `Retry-After` | the shared allowance for unapproved publishing is spent for this window |

The split that matters is `403` against `413`/`422`: a `403` is about *this* instance and should send the client to
another registry, while `413` and `422` are about the nanopublication itself and no registry would accept it. A `429`
is about *this moment*: the same nanopublication offered after `Retry-After` is accepted.

### Who may publish

With `REGISTRY_ENFORCE_QUOTA=false` (the default) any pubkey may publish anything. With enforcement on, a POST is
decided in this order (see [PublishPolicy.java](src/main/java/com/knowledgepixels/registry/PublishPolicy.java)):

1. **An approved pubkey** — one with a quota, whether from the trust network or from `REGISTRY_COVERAGE_AGENTS` —
   publishes until its quota is reached, and is refused with `403` after that, except for introductions, endorsements
   and an authority's grants, which have a margin beyond the quota (see [Quotas](#general-behavior)).
2. **An agent introduction that an approved agent has already endorsed** is accepted in all situations, without
   touching any allowance. The endorsement (`npx:approvesOf`) names the one artifact code it approves of, and the
   introduction has to declare the pubkey it is signed with, so this grants exactly one specific nanopublication.
3. **Anything else from an unapproved pubkey** is accepted while the registry's shared allowance
   (`REGISTRY_UNAPPROVED_PUBLISH_QUOTA` per `REGISTRY_UNAPPROVED_PUBLISH_WINDOW`) has room, and answered with `429`
   once it is spent. It has to be new: a nanopublication that the registry does not hold yet is refused with `403`
   unless it was created (`dct:created`) within `REGISTRY_UNAPPROVED_SYNC_MAX_AGE` seconds (default 86400, one day).
   One without a creation time is not new. Such a refusal spends nothing of the allowance.

Rule 2 is what keeps the network enterable: an agent becomes approved by having an introduction endorsed, and an
introduction no registry accepts can never be endorsed. Rule 3 is the ordinary path — a new agent publishes a few
nanopublications before anyone has approved them — and its allowance is deliberately one budget for the whole
registry rather than one per pubkey, since pubkeys are free to make and a per-pubkey allowance would bound nothing.
A flood can therefore spend the allowance; what honest newcomers do then is rule 2, which a flood cannot close:
create the introduction, pass its URI to an approved agent, have them endorse it, then publish.

The status of an endorsement is deliberately not consulted for rule 2. An endorsement of an introduction this
registry does not hold yet cannot be resolved and is recorded as `discarded` — which is precisely the state of an
endorsement published ahead of the introduction it is for, the case rule 2 exists to serve.

The same rules decide what this registry takes from its peers, in peer sync and from the legacy servers (issue #221;
see `PublishPolicy.admitFromPeer`), drawing on the same allowance as POSTs:

- The allowance is for what newcomers publish before they are approved, which is new. What a peer passes on in
  bulk, when it is first synced from or after a while without contact, is mostly older, and would otherwise spend
  the allowance that newcomers publishing here need. That is what the condition on the creation time in rule 3 is
  for. A creation time is the publisher's say, so it does not stop a flood; the allowance does.
- The condition holds for POSTs too so that the registries agree (issue #291). Applied to peers only, it had a
  registry accept in a POST what no other enforcing registry then took from it: a nanopublication without a
  creation time stayed on the one registry it was posted to, and its publisher was not told. Some difference
  remains: a peer whose own allowance is spent, or that reads the nanopublication only after it has reached the
  maximum age, still leaves it out.
- A nanopublication the registry holds already is not judged again: taking it stores nothing new, so it spends
  neither a quota nor the allowance, which would otherwise happen once for every peer that passes it on.
- A nanopublication that a legacy server lists but that cannot be fetched is asked for again, first after 10 seconds
  and then at pauses that double up to an hour. Nothing else would bring it, and once it has reached the maximum
  age, rule 3 no longer lets it in.

What is not taken stays on the peers. `LOAD_FULL` loads it from there if its pubkey is approved or its quota grows.
Optional loading, which takes whole lists of pubkeys that are not approved, does not run under enforcement: a list
cannot be fetched by date, so there is no way to keep it to recent nanopublications short of downloading it all.

A reverse proxy in front of the registry should keep to the same contract — in particular, a rate limit should answer
`429` with `Retry-After`, not nginx's default `503`.


## Task Workflow

Tasks are scheduled and executed sequentially from a `tasks` collection. The main flow:

1. `INIT_DB` → `LOAD_CONFIG` → `LOAD_SETTING` → `INIT_COLLECTIONS` → `SEED_TRUST_STATE` — bootstrap the registry
2. `LOAD_DECLARATIONS` → `EXPAND_TRUST_PATHS` → `LOAD_CORE` — iteratively load core nanopubs and build the trust network
3. `FINISH_ITERATION` — repeats step 2 until no more changes
4. `CALCULATE_TRUST_SCORES` → `AGGREGATE_AGENTS` → `ASSIGN_PUBKEYS` → `DETERMINE_UPDATES` → `FINALIZE_TRUST_STATE` → `RELEASE_DATA` → `PUBLISH_TRUST_STATE` — compute trust scores and quotas, swap in new data

Steps 2–4 can be skipped with `REGISTRY_ENABLE_TRUST_CALCULATION=false`, which makes `SEED_TRUST_STATE` jump straight to `FINALIZE_TRUST_STATE`. Useful when only explicit `REGISTRY_COVERAGE_AGENTS` pubkeys are needed. `SEED_TRUST_STATE` then stages those pubkeys as accounts with an empty agent, the way `DETERMINE_UPDATES` stages approved accounts: one that is `loaded` or `capped` stays so, and the others are handed to `LOAD_FULL` as `toLoad`. Once loaded, they are published in the trust state (issue #241).
5. `LOAD_FULL` → `RUN_OPTIONAL_LOAD` → `CHECK_NEW` — continuous cycle: load nanopubs for trusted accounts, then optionally load for non-approved pubkeys (one per cycle), then check peers for new nanopubs and discover new pubkeys, then loop back to `LOAD_FULL`. Optional loading can be disabled with `REGISTRY_ENABLE_OPTIONAL_LOAD=false`, and does not run under quota enforcement (see [Who may publish](#who-may-publish))
6. `UPDATE` (by default 10min after the previous recalculation finished, `REGISTRY_UPDATE_INTERVAL`) → `INIT_COLLECTIONS` — triggers a trust state recalculation (steps 2–4); the `LOAD_FULL` cycle (step 5) continues running during updates

### Early updates

Waiting out the full interval means a new approval, introduction or revocation is published up to that long after this registry learned about it, so `TrustUpdateTrigger` pulls the queued `UPDATE` forward when trust-relevant data arrives.
Nanopubs entering through the ingest channels — peer sync, the legacy connector, the POST endpoint — are classified as they arrive: an `npx:approvesOf` or `npx:declaredBy`/`npx:introduces` assertion, or an invalidation of a nanopub that currently sources a trust edge, is something the next cycle would compute differently.
The trust calculation itself is unchanged; only when it runs is.

A cycle fetches the intro and endorsement list of every account from the peers, so triggering is bounded:

- **Floor** (`REGISTRY_UPDATE_MIN_INTERVAL`, default 2min): no two cycles ever start closer together than this, whatever arrives. It is stamped on the queued task as `not-before-floor` when the task is scheduled, so a second trigger cannot compute a floor from an already-triggered task and walk the update arbitrarily close.
- **Debounce**: arrivals set a single flag and the trigger moves the one queued `UPDATE` rather than scheduling another, so a burst collapses into one early update. While a cycle is running there is no queued `UPDATE` to move — it left the queue when the cycle started — and the request is kept for the next round rather than dropped.
- **Jitter** (`REGISTRY_UPDATE_TRIGGER_JITTER`, default 30s): registries feed each other, so an unjittered trigger would have every registry that sees the same publication recompute at the same moment.

Misclassifying is cheap either way: a missed arrival waits for the regular interval, and a false positive costs one cycle that finds the trust state unchanged and publishes nothing.

Some tasks run inside a MongoDB transaction, so that their writes commit atomically with their own removal from the queue; `Task.runAsTransaction()` says which, and defaults to true.
These are the short tasks: `INIT_DB`, `LOAD_CONFIG`, `LOAD_SETTING`, `SEED_TRUST_STATE`, `FINISH_ITERATION`, `FINALIZE_TRUST_STATE`, `PUBLISH_TRUST_STATE` and `UPDATE`.
A task opts out when it does network I/O or catalog operations (creating indexes, renaming or dropping collections), neither of which belongs in a transaction.
Several pairs above exist for exactly that reason — `INIT_COLLECTIONS` prepares and fetches so that `SEED_TRUST_STATE` can write transactionally, and `RELEASE_DATA` renames so that `PUBLISH_TRUST_STATE` can.
The tasks that go through every account of the trust network opt out too (`EXPAND_TRUST_PATHS`, `CALCULATE_TRUST_SCORES`, `AGGREGATE_AGENTS`, `ASSIGN_PUBKEYS`, `DETERMINE_UPDATES`): they take seconds, growing with the network, and MongoDB aborts a transaction after 60 seconds by default.
Transactions need MongoDB to run as a replica set, as the compose files start it (`--replSet rs0`).
On a standalone server the registry logs an error at startup and runs every task without a transaction.

A task that stays non-transactional is re-executed after a crash and must be idempotent, since its writes are not atomic with its own removal from the queue.
On startup, a trust state cycle (steps 2–4) interrupted that way is therefore not resumed but restarted: the queued cycle tasks are dropped and `INIT_COLLECTIONS` is scheduled afresh, which discards the `_loading` collections and rebuilds them.
The exception is the tail of the cycle, `RELEASE_DATA` and `PUBLISH_TRUST_STATE`: the computation is complete by then and both are idempotent, so they are kept and left to finish rather than recomputed.
The loading loop (step 5) is kept to a single copy instead: a loop task stopped after it had queued its successor is still queued next to that successor, and both would carry the loop on, polling the peers twice as often.
So on startup, when more than one loop task is queued, the one due first is kept and the others are dropped ([#250](https://github.com/knowledgepixels/nanopub-registry/issues/250)).

A task that fails while the process keeps running stays first in the queue and is run again right away.
A transactional task then starts from where the failed run started, as nothing it wrote was kept.
Any other task runs on top of whatever it wrote before failing, so the non-transactional tasks of the trust cycle are written such that running them again completes a partial run ([#238](https://github.com/knowledgepixels/nanopub-registry/issues/238)):
their writes leave or replace what an earlier run wrote, they take their work by a status that a finished piece of work no longer has (an account whose trust path is marked as expanded is not expanded again), and they queue their successor only if it is not queued already.
`SEED_TRUST_STATE` is written the same way, for a MongoDB that cannot run transactions.

See [Task.java](src/main/java/com/knowledgepixels/registry/Task.java) (`recoverInterruptedCycle`, `dropDuplicateLoadingLoops`).


## Updating from peers

The `CHECK_NEW` task invokes `RegistryPeerConnector.checkPeers()`, which iterates over peer registries (in random order) and synchronizes nanopubs. Per-peer state is tracked in the `peerState` collection.

**Preparation:**
- Track each peer's `setupId` and `seqNum` in the `peerState` collection
- `seqNum` is the maximum sequence number from the peer's nanopubs collection (monotonic, may have gaps due to batch allocation)
- Peer URLs come from the `REGISTRY_PEER_URLS` environment variable, or without it from the bootstrap services of the setting

**Per-peer sync steps:**

1. Send HTTP HEAD request to peer URL; extract `Nanopub-Registry-Status`, `Nanopub-Registry-Setup-Id`, and `Nanopub-Registry-SeqNum` (or `Nanopub-Registry-Load-Counter` for old peers) from response headers.
2. Skip peers with non-ready status (only `ready` and `updating` are accepted), and peers that declare themselves
   read-only (`Nanopub-Registry-Read-Only: true`): such a registry serves a fixed set of nanopubs built from what the
   network held at some point, so it has nothing a live registry lacks (issue #268). The list fetches of `LOAD_CORE`
   and `LOAD_FULL` leave such peers out as well. A single nanopub may still be fetched from one by its id.
   What such a peer is, is remembered for ten minutes (in memory), so that it is not asked again on every pass of the
   loading loop, which comes round about once a second. A read-only peer that declares itself a directory of stores
   (`Nanopub-Registry-Directory: true`) is followed as described under [Store directories](#store-directories).
3. If `setupId` changed since last check, delete stored peer state and treat as new.
   A new peer is read from the start, which downloads every nanopub it holds. Under quota enforcement that brings
   little that is taken, and what it does bring is on the peer's lists, which `LOAD_FULL` loads and compares with
   (see below). There, a new peer is followed from its current counter on instead (issue #267), as long as full
   loading and the comparisons of loaded accounts' lists are on.
4. If `seqNum` is unchanged, skip (nothing new).
5. **Incremental sync**: fetch recent nanopubs via `/nanopubs.jelly?afterSeqNum=X`. Nanopubs of uncovered types are filtered client-side, and under quota enforcement so are the ones a POST would not get in (see [Who may publish](#who-may-publish)).
6. **Discover pubkeys**: fetch `/pubkeys.json` from the peer and create `encountered` intro lists for any unknown pubkeys, so they can be loaded later via `RUN_OPTIONAL_LOAD`.
7. Update peer state with current `setupId` and `seqNum`.

**Loading the lists of an account** (`LOAD_FULL`): the counter stream above only brings what is new, so a
nanopub that the one peer an account's list was loaded from lacked, being behind or stale, would be missed for good
(issue #266). `LOAD_FULL` therefore asks every peer for the account's lists (`/list/{pubkeyHash}.json`), which give
each list's size and the checksum of its last entry. Checksums are chained with XOR, so that checksum only depends on
which nanopubs are on the list, not on their order. Each list is then loaded, with checksum-based skip-ahead, from
every peer whose checksum differs from that of this registry's list as it stands after the peers before (in random
order). A peer with the same checksum, or without the list, is not asked; one that reports no checksum (a version
before this was added) is. A peer whose list cannot be read to the end is passed over as long as the list of another
peer is in; only if none is does the task fail, to be run again.

**Comparing the lists of loaded accounts** (issue #271): a gap can still arise after an account is loaded. No peer may
have answered while it was loaded, the list of a peer may have been passed over, or a peer may put a nanopub on its
list that it had stored earlier, which its counter stream does not bring again. So whenever `LOAD_FULL` has no account
to load, it sees whether a comparison is due: the loaded account whose lists were compared longest ago, or never, is
compared with the peers in the same way, and what its lists lack is loaded, within its quota. Each account is compared
once per `REGISTRY_LIST_COMPARISON_INTERVAL` seconds (default 86400, a day; 0 switches the comparisons off), and the
accounts are spread evenly over that interval, which for 900 accounts and three peers is one account and three small
requests about every 96 seconds. Only peers that report checksums are compared with: one that does not would be asked
for its lists every time. The time of the last comparison is kept per pubkey in the `listComparisons` collection
(`_id`: pubkey hash, `comparedAt`, `added`: how many nanopubs the comparison brought), apart from the accounts, which
are rebuilt in every trust cycle. A comparison that fails is logged and does not fail the task. Every account that is
looked at is recorded as compared, also when there was nothing to compare with: no peer answered, or the account has
no nanopubs, as an empty list has no checksum. The line would otherwise stop at that account for good.

**Peers that have not loaded an account yet**: a registry stores the nanopubs of a pubkey that is not approved without
listing them, and lists them when it loads the account. Until then it reports the pubkey's list of all nanopubs as
`encountered`, or not at all, and its lists do not show what it holds. The peers approve a pubkey at about the same
time, each holding what its own allowance for unapproved publishing let in, so the registry that loads the account
first finds such peers. They are not taken for peers that hold nothing: the comparison of the lists only counts as
made with a peer once that peer reports the list as `loaded`. `LOAD_FULL` records the peers that do not in
`listComparisons` (`awaitedPeers`, and `awaitingSince`), and while there are any, the account is compared again every
`REGISTRY_LIST_COMPARISON_RETRY_INTERVAL` seconds (default 300, five minutes; 0 switches this off), at most one such
account every ten seconds. An awaited peer that does not answer stays awaited. The waiting ends when every such peer
has loaded the account, or after one comparison interval, as a peer need not approve the pubkey at all. Only a load
starts it: the comparison an account gets once per interval finds peers that have not loaded it too, such as one that
is set up anew, and waiting for those would have every account compared every few minutes.

### Store directories

A *store* is a read-only registry: a fixed set of nanopubs served from a file. It announces what it holds as one
checksum over all its nanopubs (`Nanopub-Registry-Store-Checksum`), which only depends on which nanopubs they are. A
*directory* hosts stores, each under a path `r/<name>/`, where the name is one the directory gives the store or the
content hash of its file, and is itself listed as a registry: at its root it serves its
info and single nanopubs (`np/<artifact code>`, from whichever store holds it), and nothing else. Its info
(`/.json`) lists the stores with their paths and checksums.

A directory among the peers is recognised by its header and followed by `StoreDirectories`:

- Every `REGISTRY_STORE_CHECK_INTERVAL` seconds (default 600; 0 switches this off, and a directory is then left alone
  like any read-only peer) its list of stores is requested, with the ETag of the list read last. A directory whose
  stores have not changed costs that one request, answered without a body, however many stores it lists.
- A store that is new, or announces another checksum than the one on record, is taken up: its pubkeys are read
  (`pubkeys.json`), and one row per pubkey is written to `storePubkeys` (`store`, `checksum`, `pubkey`), replacing the
  rows of its earlier checksum. The store itself is recorded in `stores` (`_id`: its URL, `directory`, `checksum`,
  `takenAt`, `pubkeyCount`). What is taken from a store for a pubkey is recorded on that row, so it is done once: a
  store cannot change without its checksum changing.
- The checksum is a claim, not a proof, and only decides whether to look again. Everything is therefore kept per store
  URL and checksum, never per checksum alone, so that a store claiming another one's checksum only keeps itself from
  being read. The store's own answers have to announce the checksum it is listed with, or it is not taken up.
- Bounds, as a directory is not trusted to be careful: at most `REGISTRY_STORE_LIMIT` stores (default 1000; a longer
  list is refused as a whole), at most 100,000 pubkeys per store, paths only of the form `r/<name>/` under the
  directory's own URL, no redirects followed, a store with a new checksum taken up at most once a day, at most
  `REGISTRY_STORE_DAILY_LIMIT` stores of a directory taken up within a day (default 200), and at most 20 per check, the
  rest on the passes that follow. The daily limit is what bounds a directory that names its stores by the hash of
  their files, where every other file is another store. A store that could not be taken up is tried again at
  the next check.
- A store that is not listed any more keeps its rows for 30 days, so that it costs nothing if it is listed again.
  Nothing taken from it is undone: nanopubs stay, as published nanopubs do.

A single nanopub that no live peer has is asked for at the directories too, which is how an introduction that only a
store holds is found when an endorsement names it.

**Taking from stores** (`StoreSync`): whenever `LOAD_FULL` has no account to load, one row of `storePubkeys` that is
due is worked through, never inside the trust calculation, so that a slow store holds up neither.

- *Core lists.* A row is due if the registry keeps the core lists of its pubkey (its intro list is `loaded`, as
  `LOAD_CORE` leaves it for a reached account) and `coreDone` is not set. The store's intro and endorsement lists are
  compared with the registry's own, and what these lack is loaded, whatever the quota, as core lists from a live peer
  are. Only nanopubs of the list's type, and ones that invalidate another, are taken from such a list. What is new
  sets the trust update trigger, and the next calculation counts it; a chain of endorsements that only a store holds is
  so followed one calculation per step.
- *Full lists.* A row is due if its pubkey is a `loaded` account and `fullDone` is not the coverage in effect. The
  lists are loaded in the order `LOAD_FULL` uses, with coverage and quota applied as for a live peer. A list that
  does not fit into the room the quota has left is left out as a whole (issue #287): going by its size first, without
  asking for its entries, and then by the entries this registry's list lacks. If the quota
  keeps some of it out, the row records `blockedAtQuota` and is due again once the account's quota is larger. The
  status of the account is never changed: it is part of the published trust state, and has to come out the same on a
  registry that got the same nanopubs from a live peer.
- *What a list lacks.* Lists with the same checksum hold the same nanopubs, and nothing more is asked. Otherwise the
  store's entries (`list/<pubkey>/<type>.json`) are read and compared with the registry's list: a store that holds
  nothing new, the usual case for one built from what the network held at some point, costs no nanopub download.
  If something is missing, the list is read from the first missing entry on (`afterChecksums` with the store's own
  checksum of the entry before it).
- *Done means checked.* Every answer has to be that of a read-only registry announcing the checksum the row is for; a
  list has to be as long as the store said and go on with the nanopub asked for. Full lists are recorded as done when
  nothing on them is missing any more, or when a pass added nothing: what is left then cannot be taken (not covered,
  or refused). A pass has 30 seconds, as it runs on the task thread; the next one goes on from where it stopped.
- *When it goes wrong.* A store whose answer fails or is not as it should be is left alone for ten minutes, with
  nothing recorded, and the other stores are gone on with. Stores that are not listed any more are not asked.

`LOAD_CORE`, the loading of an account in `LOAD_FULL` and the comparisons of loaded accounts never ask a store.
Without quota enforcement, the nanopubs of pubkeys that are not approved are not taken from stores.

**Not yet implemented optimizations:**
- Per-pubkey/type position tracking for incremental sync (currently downloads full lists)
- Checksum-based binary search to avoid downloading full lists when only a few nanopubs are new
- Filtering on the peer's side: under quota enforcement the nanopubs this registry does not take are downloaded and
  then dropped


## Type-Based Coverage

Registries can restrict which nanopub types they store via the `REGISTRY_COVERAGE_TYPES` environment variable (whitespace-separated type URIs). Core types (introductions, endorsements) are always covered regardless of the setting, since they are needed for trust path computation.

When coverage is restricted:
- **POST handler** rejects nanopubs whose types are not covered
- **Invalidating nanopubs** are the exception: a nanopub that invalidates one the registry holds, signed with the same key, is accepted whatever its own types. A retraction has the type `npx:retracts` and not the type of what it retracts; without the exception, a restricted registry would keep listing retracted nanopubs as valid. It goes on the lists of the nanopub it invalidates, and gets no list for its own uncovered types
- **LOAD_FULL** and **RUN_OPTIONAL_LOAD** fetch per covered type from peers (with checksum-based skip-ahead), instead of fetching the `$` (all types) list
- **Peer sync** (`loadRecentNanopubs`) filters uncovered nanopubs client-side
- **`loadNanopubVerified`** only creates individual type lists for covered types when expanding `$`
- The `$` list means "all covered types" — it always exists but only contains nanopubs of covered types
- The `Nanopub-Registry-Coverage-Types` response header advertises coverage to peers

Configuration example:
```
REGISTRY_COVERAGE_TYPES=http://example.org/TypeA http://example.org/TypeB
```

When unset, all types are covered (default, no behavioral change).


## Read-only Mode

With `REGISTRY_READ_ONLY_SPARQL_URL` set (e.g. `http://rete:7878/sparql`), the registry serves its read API from a
static *registry file* through that SPARQL 1.1 endpoint instead of MongoDB (`ReadOnlyMode`, `SparqlRegistryStore`).
MongoDB is not initialized, no task runs, `POST /` answers `405` and `/debug/*` answers `404`. Every page reads through
the `RegistryReader` interface (`store/`), which has a MongoDB and a SPARQL implementation. The coverage it reports
(`coverageTypes`, `coverageAgents`, in `/.json` and the headers) is the one the file was built with, not the process
configuration, and it lists no quota authorities.

### A directory of stores

With `REGISTRY_READ_ONLY_STORES` set to `name=sparqlUrl` pairs instead, one instance serves several registry files
side by side. Each file is a *store*, and the instance a *directory* of them (`ReadOnlyMode.isDirectory`, `Routes`,
`DirectoryPage`).

- **A store** is served under `/r/<name>/` as a registry of its own, with everything a read-only registry serves.
  The router puts the store's name into the routing context; the pages take their store from there
  (`RegistryStores.forRequest`) and put the path in front of their links (`Page.base`). A name that no store has
  answers `404`, a store whose endpoint does not answer `503`, and `/r/<name>` redirects to `/r/<name>/`.
- **The directory** is listed as a registry, and at its root answers as a read-only one that serves its info and
  single nanopubs, and nothing else. Lists and the stream of nanopubs only make sense for one store: counters and list
  positions are each store's own. So `/nanopubs.jelly`, `/list/…`, `/pubkeys` and the like answer `404` there.
  - `/` and `/.json` give `status` (`ready`), `isReadOnly`, `isDirectory` and `stores`: per store its `name`, `path`
    (`r/<name>/`), `storeChecksum`, `setupId`, `nanopubCount`, `pubkeyCount`, coverage and `status`, and for a store
    served from a file in a folder also `contentHash`, `label`, `file` (`r/<hash>.rete`) and `fileSize`, and `title`,
    `description`, `license` and `source` as far as the file's Dataset Card gives them (see below). A store that does
    not answer is listed as `unavailable`, without a checksum. The headers are `Nanopub-Registry-Status: ready`,
    `Nanopub-Registry-Read-Only: true` and `Nanopub-Registry-Directory: true`, with no setup id or load counter, and
    an `ETag` over the list of stores: `If-None-Match` with it is answered `304`. One request so tells a follower
    what stores there are and whether any of them changed.
  - `/np/<artifact code>` serves the nanopub from whichever store holds it (the first listed, if several do), with
    that store's headers and `Nanopub-Registry-Store: <name>`, or `404`. The directory answers itself and never
    redirects. Clients that ask every registry for a nanopub by its id, as nanopub-java does, so find what the stores
    hold without knowing about directories.
- **Which store holds a nanopub** is told by `StoreIndex`: per store, the first 64 bits of each artifact code, sorted,
  at 8 bytes per nanopub, built in the background from the id chain. A store whose index lacks the bits of a code is
  not asked; one that has them is, as the bits are not the code. A store without an index yet is asked every time.
- A `POST` anywhere answers `405`. Metrics carry a `store` tag per store.

Each store needs a SPARQL endpoint of its own, as `rete serve` serves one file. The directory shares the registry
process, its port and its listing.

**Stores from a folder** (`StoreFolder`): with `REGISTRY_READ_ONLY_STORE_DIR` set, every `.rete` file in that folder
is a store, and the directory runs the endpoints itself.

- *A store is named by its file's content hash.* Rete keeps a hash over the content of a file in its header (16
  bytes, shown by `rete info`, checked by `rete verify`), which leaves the build record out, so that rewriting that
  record does not change it. The store is served under `/r/<hash>/` with the hash in hex, and listed with `contentHash`
  and, as its `label`, the name of the file. What the file is about it says itself, in its Dataset Card: the title,
  description, licence and source given to `scripts/build-readonly.sh` (the title is required there), read with
  `rete card --json` when the file is first served, listed with it, and shown on the page in place of the name of the
  file (the description as text, cut at 300 characters). The card is inside the content hash, so it is the same on
  every directory and every copy, which a file name is not, and it cannot be changed without making another file. Files
  are not renamed: the folder may be read-only, and a rename would restart and verify the store again. A path so names
  a file, not a place for one: the same file has the same
  path on every directory that serves it, a directory that takes a copy from another can check it against its path,
  two files never clash over a name, and a URL never comes to mean other nanopubs. The hash is not the store checksum:
  two files built separately from the same nanopubs have the same store checksum and different content hashes, as
  the builder writes the time of the build and a setupId into the file. A rete version that writes another format
  makes another file of the same N-Quads too (0.5 writes `0x06`, 0.7 writes `0x08`). Two runs of rete 0.7.11 over the
  same N-Quads gave the same content hash; two of 0.5.0 did not. A run with `--memory-budget-mb` gave another one
  than a run without. `rete info` has no machine-readable output: the
  hash is read from its summary line (`format 0x08 — … bytes, content hash …`).
- *Scanning.* Every `REGISTRY_READ_ONLY_STORE_SCAN_INTERVAL` seconds (default 30) the folder is looked at. For a new
  file, `rete serve <file> --bind 127.0.0.1:<free port>` is started as a child process, with updates locked behind a
  random token; once it answers, the store is listed and its index built. A file that is cut short is not served:
  rete does not open it, so one whose length is not the one its header states (`rete info` prints that one) is not
  started, and not looked at again until it is another file.
- *Verifying.* Whether a file is what its hash says takes reading all of it (`rete verify`, 14 seconds for the 380 MB
  file of the full network, so minutes for one of tens of GB). That is done while the file is served already, one file
  at a time and without a time limit, so that a large file is not kept off the list for it, after every restart
  again. A file that turns out not to be intact is unlisted and stopped, and not looked at again until it is another
  file. Until then its store answers from a damaged file. What a live registry takes from it is checked there
  nanopub by nanopub, as from any peer, so the damage shows as lists and checksums that do not hold, not as nanopubs
  that are wrong.
- *The file itself* is served at `/r/<hash>.rete` (`StoreFilePage`), and listed as the store's `file` with its
  `fileSize`: whole, or the part a `Range` header asks for (`206` with `Content-Range`; `416` for a range past the
  end; `Accept-Ranges: bytes`; the content hash as `ETag`, honoured in `If-Range` and `If-None-Match`; `HEAD` too).
  A header that asks for several ranges is answered with the whole file. A rete file is laid out to be queried by
  reading parts of it, so a client that can do that runs SPARQL over a store with these requests alone
  (`rete sparql-url <directory>r/<hash>.rete '<query>'`), and no query of others is evaluated on the directory: its
  `rete serve` processes stay on the loopback, for the registry's own fixed queries. Measured on the full network
  (380 MB) through the registry: 1.3 MB in 10 requests for three quads, 1.6 MB in 9 requests for the count of
  what is attributed to one ORCID iD (14,071), 25 MB in 81 requests for the count of all 7.0 million quads; the
  same bytes and requests as from a plain web server. `rete serve` itself offers the file at `/snapshot.rete`, but
  ignores `Range` there. The file is sent as it is on disk, also while its verification is under way. A store
  behind an endpoint that is run elsewhere (`REGISTRY_READ_ONLY_STORES`, `REGISTRY_READ_ONLY_SPARQL_URL`) has no
  file here, as the registry does not have it. The answers allow a script of any origin to read them
  (`Access-Control-Allow-Origin: *`, the range headers exposed, and an answer to the `OPTIONS` a browser sends before
  a request with `Range`), so that a client can run in a browser; the files are public and served without
  credentials. Nothing else the registry serves carries such headers. `REGISTRY_READ_ONLY_STORE_FILES=false`
  switches the files off: none is listed, and the path answers `404`. The registry sets no limit on the requests:
  behind a proxy it does not see whose they are, so that is the proxy's to do (the README has an nginx example,
  tested in front of the registry: the limit on connections answers `429`, and `limit_rate` holds a download of the
  whole file to its rate, while the queries tried, at 130 to 310 KB a request on average, are not slowed).
- *Changes.* For a file that is gone the store is unlisted, then
  the process stopped. A file with another size or modification time is looked at anew, and is another store if its
  content is another; so is one whose process has died. A file that cannot be served is tried again by the next scan.
  The same file under two names is served once.
- A file has to be complete when it appears, so it is put in place by renaming. The stores of
  `REGISTRY_READ_ONLY_STORES` are served alongside, under the names they are given. The binary is `rete` from the
  path, or the one `REGISTRY_RETE_BINARY` names; the image carries it, in the version `rete.Dockerfile` names.

For the 8 MB file of 2,000 nanopubs such a process idles at 11 MiB, against 1.1 GB for the full network (421 MB), so
memory follows the data, not the number of files. What grows with the number of files is the number of processes.

**Copies of other directories' files** (`StoreCopies`): with `REGISTRY_READ_ONLY_STORE_SOURCES` naming directories and
`REGISTRY_READ_ONLY_STORE_COPY_DIR` a writable folder, a directory copies the files the sources offer into that
folder, which `StoreFolder` serves alongside its own (a file in both is served from its own folder).

- *What is copied.* Every file a source lists with a `file` at `r/<hash>.rete` and a `fileSize`, unless this directory
  serves a file with that hash or has held one (see below): smallest first, one at a time, as long as the copies stay
  within `REGISTRY_READ_ONLY_STORE_COPY_BUDGET` MB (50,000) and leave `REGISTRY_READ_ONLY_STORE_COPY_MIN_FREE` MB
  (10,000) free on their disk. The sources are asked every `REGISTRY_READ_ONLY_STORE_COPY_INTERVAL` seconds (600),
  with the ETag of their list, and on a thread of their own, as a download can take hours behind a proxy that limits
  the rate.
- *How.* A file is downloaded into `.partial/<hash>.rete.part` in the copies folder, without following redirects. One
  that breaks off is resumed with `Range` and `If-Range` (the hash is the file's ETag), from any source that offers
  it; one that has not grown for 7 days and is offered by none is removed. A complete download is put in place by a
  rename only if `rete info` gives it the hash it is listed under and `rete verify` finds it intact; it is then not
  verified again when it is served. Where it came from does not matter, as the hash names the file on every
  directory. A download that is not the file is removed, and the file is not tried again for a day. It is called
  `<hash>.rete`: what it is about, its card says (see above). The source's label goes into the ledger.
- *What is not followed.* A file a source stops offering stays (decided 2026-12-10): a source cannot take back what
  others copied. What a directory remembers instead is what it held. `held.txt` in the copies folder lists the hashes
  of its files that were served and intact, its own and the copied ones, and a hash listed there is not copied, so a
  file taken out of either folder stays out. Its operator edits it to have a file copied again, or to keep one out.
  Without that file readable and writable, nothing is copied.

### The registry file

The file is built by `readonly.Build` from nanopub files and holds three kinds of graphs, in the `npa:` namespace
(`http://purl.org/nanopub/admin/`, also used by Nanopub Query):

- `npa:graph/registry` — all meta triples: nanopub records, lists, entries, batches, pubkeys, hashes, the one (empty)
  trust state snapshot, `npa:serverInfo`, `npa:setting` and the `npa:registry` root (counts, batch size).
- `npa:graph/blobs` — per nanopub, the TriG as the registry serves it (`npa:trig`) and the Jelly bytes
  (`npa:jelly`, base64), so that serving content needs no re-serialization. Kept apart so a text index can skip it.
- the nanopubs' own four graphs, verbatim (unless built with `--no-content-quads`), which is what makes the file a
  SPARQL-queryable dataset in its own right.

Node IRIs encode the keys, so every read is a constant-subject lookup:

    npa:np/<artifactCode>                       npa:nanopub, npa:artifactCode, npa:counter, npa:pubkey, npa:invalidated
    npa:pubkey/<pubkeyHash>                     npa:pubkey, npa:hasList, npa:hasAccount
    npa:list/<pubkeyHash>/<typeHash>            npa:pubkey, npa:type, npa:maxPosition, npa:status, npa:batchCount
    npa:entry/<pubkeyHash>/<typeHash>/<pos>     npa:list, npa:position, npa:np, npa:npId, npa:checksum
    npa:trustState/<hash>, npa:hash/<sha256>

The three range reads of the API — nanopubs after a counter (`/nanopubs.jelly?afterCounter=`), list entries after a
position (`/list/.../$.jelly?afterChecksums=`) and the id listings — are served from fixed-size **batch nodes** instead
of range filters: `npa:batch/counter/<k>` holds the records with counters `k*B+1 .. (k+1)*B`,
`npa:batch/list/<pk>/<type>/<k>` the entries with positions `k*B .. k*B+B-1`, `npa:batch/id/<k>` the k-th block of
artifact codes in ascending order; each carries `npa:index`, `npa:first`/`npa:last` (or `npa:firstId`/`npa:lastId`),
`npa:member` links and `npa:next`. `B` (`npa:batchSize`, default 1000) is read from the root. The store computes the
start batch from the cursor, fetches one batch at a time and sorts it in memory, so no query ever filters or orders
the whole set.

The builder places nanopubs on lists as `RegistryDB.loadNanopubOrReject` does: on the pubkey's `$` list and on one list
per covered type, with the XOR checksum chain (`NanopubUtils.updateXorChecksum`) and counters in input order. An
invalidating nanopub (retraction, new version) joins every list the invalidated nanopub is on, whichever of the two
arrives first, and so do the nanopubs invalidating it in turn, down a chain of versions; the invalidated nanopub is
flagged. Invalidations across pubkeys are ignored, as in MongoDB. `StoreParityTest` checks this against MongoDB, also
for a chain of versions arriving newest first.

**The store checksum.** The root carries `npa:storeChecksum`: the artifact codes of all nanopubs of the file XORed, the
way the checksum of a list is. It depends on the set of nanopubs alone, not on their order, the setupId or any other
build option, so two files holding the same nanopubs announce the same checksum, and a file that holds other nanopubs
announces another. It is served as the `Nanopub-Registry-Store-Checksum` header and as `storeChecksum` in `/.json`.
A file cannot change, so whoever has looked at one need not look again while the checksum is the same. It is a claim of
the file, not a proof: a reader that relies on it keeps what it learnt per URL and checksum, and still verifies every
nanopub it takes. A live registry announces none. A hash of the rete file would not do: two builds of the same input
differ in bytes, as the file records when it was built. The root also carries `npa:pubkeyCount`.

### Trust state

A read-only registry runs no trust computation, and so publishes none: `/list`, `/agents` and `/agent` are empty, the
counts are 0, and there is one trust state snapshot with no accounts and no edges. Its hash is taken over that content
by `RegistryDB.calculateTrustStateHash`, as on any registry, and there is no trust network hash, as there are no trust
paths. The snapshot exists so that a
consumer following the `Nanopub-Registry-Trust-State-Hash` header finds what it points at. Publishing synthetic
accounts instead would be wrong: Nanopub Query materializes every account of a snapshot as an account state with its
status, and a `loaded` status means an approved agent, which an archive of nanopubs has no business asserting. The
pubkeys (`/pubkeys`) and their lists are served as usual, since they describe the content, not trust. Consumers can
tell a read-only registry by the `Nanopub-Registry-Read-Only: true` header and `isReadOnly` in `/.json`.

### As a peer of live registries

A read-only registry keeps the status `ready`: clients treat any other status as "not ready" and would not read from
it, which is what it is for. That it accepts nothing and follows nobody is said by the header and the field above, not
by the status. It never contacts a peer itself. To a live registry that lists it as a peer, it is a peer that is
behind: it lacks everything published after its file was built. Live registries cope with such a peer (issues #265 and
#266): they count endorsements from their own lists, and load each list from every peer whose copy differs, so a peer
that is behind delays nothing for good and removes nothing. What would remain is traffic that brings nothing while its
file is current: one download of all its nanopubs, and list fetches. Live registries therefore leave out peers that
declare themselves read-only (issue #268, see "Per-peer sync steps"): they follow no stream of such a peer and fetch no
lists from it, and only ask it for a single nanopub by its id. Its lists report the checksum of their last entry in
`/list/{pubkeyHash}.json`, as on any registry.

### Measured on the full network (2026-12-05)

All 109,487 nanopubs of registry.knowledgepixels.com, exported as one Jelly stream (270 MB) and built on a laptop:

| | |
|---|---|
| Build (verification + N-Quads), one thread | 6m04s |
| `rete build` (7.0 M quads, 438k named graphs) | 1m50s |
| `registry.nq.gz` / `registry.rete` | 403 MB / 421 MB |
| Resident memory of the rete sidecar | 1.1 GB |
| `/np/<ac>.trig`, `/.json` | 12 to 14 ms |
| `/list/<pk>.json` with the lists' checksums: 9 lists / 329 lists | 60 ms / 300 ms |
| `/list/<pk>/<type>.json` (1,123 entries) | 130 ms |
| `/nanopubs.json` (all 109,487 ids) | 3.1 s |
| Largest list (31,319 entries): `.json` / `.jelly` | 1.9 s / 6.0 s (37 MB) |
| `/nanopubs.jelly`, all nanopubs | 29 s (270 MB; byte-identical to the source registry's stream) |
| `Validate --sample 50` (all 258,235 list entries, 2,190 nanopubs' content) | 27 min, no problems |

The checksum of each of its 10,629 lists equals that of the same list on the source registry, so a live registry
comparing lists with it finds nothing to fetch. The registry itself was run from the jar without a heap limit for these
measurements; in a container it took 1.2 GB when measured on 2026-11-03, with 102,500 nanopubs.

These figures are of rete 0.5.0. With rete 0.7.11 on the same input (2026-12-07): `rete build` takes 4m24s, where
0.5.0 took 1m55s that day, at the same peak memory (3.7 GB); `registry.rete` is 380 MB; `rete verify` takes 14
seconds, as it checks more (0.7 seconds with 0.5.0); `rete serve` starts as fast and holds as much (0.9 seconds,
0.4 GB before the first query). `Validate --sample 50` found no problems, in the file 0.7.11 built and in the one
0.5.0 built, both served by 0.7.11. With `--memory-budget-mb 1024`, `rete build` takes 5m46s at a peak of 1.3 GB,
and the file it gives passes `rete verify` and `Validate --sample 50` as well.

### Validation

`readonly.Validate --sparql URL` checks a served file: every nanopub's TriG re-parses, verifies (artifact code,
signature, pubkey hash) and agrees with its Jelly and content graphs; the counter and id chains are complete; every list
is a contiguous chain of positions with a correct checksum chain and checksum lookups; the store checksum is the one
the nanopubs on the `$` lists give (each nanopub is on exactly one of them), and the pubkey count is right; the trust
state is the empty one. A file built before the store checksum was written is reported as such, and has to be rebuilt.

`--sample N` is for large files. It verifies the content of every N-th nanopub only, and looks up every N-th entry of
each list by its checksum. Everything else is done in full whatever the sample: the chains and the lists are walked a
batch of entries a query, so every checksum chain and the store checksum are recomputed over all nanopubs, and the
TriG and Jelly blobs are counted. The ids of all nanopubs are held in memory meanwhile.

On the full network (2026-12-07, rete 0.7.11) `--sample 50` takes 12 minutes, and 1m36s when Java is started with
`-Dhttp.keepAlive=false`: `rete serve` sends the end of an answer that does not fit one packet 40 ms late on a
connection that is used again. Before the lists were walked in batches the same check took 18 minutes without
keep-alive. A run without a sample, with keep-alive, was stopped after an hour, before a figure was had.

## Data Structure

Field type legend: primary# / unique* / combined-unique** / indexed^ (all with prefix lookup)

    serverInfo:
      setupId: 1332309348
      status: ready
      testInstance: false
      lastTrustStateUpdate: 2024-03-16T...
      lastUptodate: 20240317-...  (not yet implemented; to be added with peer sync)
      trustStateCounter: 1423293
      trustStateHash: 7a8b9c...
      trustNetworkHash: 5d6e7f...  (absent on a registry without trust paths)
      accountsNewlyToLoad: 1  (how many accounts the current cycle has handed to the loader)
      trustStateHeldBackAt: 2024-03-16T...  (the cycle whose changed trust state was held back, if the last one was)
      coverageAgents: viaSetting  (not stored; reported from the running configuration, REGISTRY_COVERAGE_AGENTS)
      coverageTypes: all  (not stored; reported from the running configuration, REGISTRY_COVERAGE_TYPES)
      globalQuota: 1000000  (not stored; configured per instance as REGISTRY_GLOBAL_QUOTA, to be moved to setting)
    hashes:
      { hash*:a83, value*:4e8d9x... }
      ...
    lists:
      { pubkey**:a83, type**:_all_, status^:loading, maxPosition:1423 }
      ...
    listEntries:
      { pubkey**:a83, type**:_all_, position**:0, np**:RA..., checksum**:XX... }
      { pubkey**:a83, type**:_all_, position**:1, np**:RA..., checksum**:XX... }
      { pubkey**:a83, type**:_all_, position**:2, np**:RA..., checksum**:XX... }
      ...
      { pubkey**:a83, type**:intro, position**:0, np**:RA..., checksum**:XX... }
      { pubkey**:a83, type**:intro, position**:1, np**:RA..., checksum**:XX... }
      { pubkey**:a83, type**:intro, position**:2, np**:RA..., checksum**:XX... }
      ...
    invalidations:
      { invalidatingNp^:RA..., invalidatingPubkey^:a83, invalidatedNp^:RA... }
      ...
    nanopubs:
      { id#:RA..., fullId*:'https://w3id.org/np/RA12...', seqNum*:1423293, counter*:1423293, pubkey^:a83, content:'@prefix ...', jelly:<binary> }
      ...
    endorsements:
      { agent^:JohnDoe, pubkey^:a83, endorsedNanopub^:RA..., source^:RA..., status^:retrieved }
      ...
    setting:
      original: RA123...
      current: RA...
      bootstrap-services: [..., ...]
      status: loaded  (not yet implemented)
      linkThreshold: 0.000001  (not yet implemented; currently hardcoded as MIN_TRUST_PATH_RATIO)
    accounts:
      { pubkey**:a83, agent**:JohnDoe, ratio:0.1362, type^:base, depth:1, pathCount:3, quota:1362000, status:loaded }
      { pubkey**:d28, agent**:JohnDoe, ... }
      { pubkey**:f04, agent**:SueRich, ..., quota:20000, status:capped, resumeLoad:true }  (capped under a quota that has since grown)
      ...
    agents:
      { agent**:JohnDoe, totalRatio^:0.1732, accountCount:3, avgPathCount:2.5 }
      { agent**:SueRich, ... }
      ...
    trustEdges:
      { fromAgent^:$, fromPubkey^:$, toAgent^:JohnDoe, toPubkey^:a83, source^:RA..., invalidated:false }
      { fromAgent^:JohnDoe, fromPubkey^:a83, toAgent^:SueRich, toPubkey^:b55, source^:RA..., invalidated:false }
      { fromAgent^:SueRich, fromPubkey^:b55, toAgent^:EveBlue, toPubkey^:c43, source^:RA..., invalidated:false }
      ...
    trustPaths:
      { id#:'JohnDoe>a83', depth^:1, agent^:JohnDoe, pubkey^:a83, ratio:0.01 }
      { id#:'SueRich>b55 JohnDoe>a83', depth^:2, agent^:JohnDoe, pubkey^:a83, ratio:0.009 }
      { id#:'BillSmith>d32 JoeBold>e83 AmyBaker>f02 JohnDoe>a83', depth^:4, agent^:JohnDoe, pubkey^:a83, ratio:0.00007 }
      { id#:'JohnDoe>d28', depth^:1, agent^:JohnDoe, pubkey^:d28, ratio:0.01 }
      ...
      Note on ratio vs MIN_TRUST_PATH_RATIO: a path is born as `type:extended` at its full
      ratio `(parent.ratio * 0.9) / nAgents / nPubkeys`, and the gate at `LOAD_CORE`
      compares this value to `MIN_TRUST_PATH_RATIO`. After the next depth's
      `EXPAND_TRUST_PATHS` runs, the same row is rewritten to `type:primary` with only 10%
      of its ratio retained (the other 90% having been distributed to its children). The
      stored `primary` ratio can therefore legitimately be up to 10x below
      `MIN_TRUST_PATH_RATIO` without indicating a gate leak; the threshold is enforced on
      the pre-retention extended value.
      Note on the gate: it tests, per account, the path that `EXPAND_TRUST_PATHS` expands at
      the next depth, as IDEBT's frontier selection does: the account's `extended` path of
      that depth with the highest ratio, and of equal ones the one with the smallest
      `sorthash`. An account skipped there, for a ratio below the threshold or for having no
      path of that depth (e.g. reached over an invalidated edge only), is not dropped: when
      a later depth's `EXPAND_TRUST_PATHS` gives it a path, it goes back to `seen` at that
      depth and is tested again (issue #124).
      Note on scoring: `CALCULATE_TRUST_SCORES` sums, per account, the ratios of all paths
      ending there. A `primary` path counts at its stored (already retained) ratio. An
      `extended` path is never expanded, so its stored ratio is the full incoming value; it
      is multiplied by the same self share (10%) at scoring time, so that every path counts
      the share that stays with the account (issue #196). The path count orders paths by this
      effective ratio.
      Note on approval: `ASSIGN_PUBKEYS` approves a pubkey if exactly one of the accounts that
      claim it has a trust path, and marks those accounts `contested` if more than one has, as
      IDEBT does. A path below `MIN_TRUST_PATH_RATIO` counts too. An account that claims the
      pubkey without any path (e.g. reached over an invalidated edge only) takes no part and
      stays `skipped` (issue #256).
      One exception to IDEBT decides between several claimants: if exactly one of them has an
      endorsed introduction that declares the pubkey and is signed with it, which only the
      holder of the key can make, the pubkey is that account's and only the others are
      `contested`. It is approved as it would be alone, so not if its core was skipped for a
      path below the threshold. If none or more than one has such an introduction, all are
      `contested` as before, and a pubkey with one claimant needs no such introduction.
      `LOAD_DECLARATIONS` notes it on the staged account as `introSignedWithKey`, counting
      only introductions reached over an edge the calculation follows, and `ASSIGN_PUBKEYS`
      removes the field again, so it is not part of any published account.
    peerState:
      { id#:'https://example.com/peer/', setupId:1332309348, seqNum:42000, loadCounter:42000, lastChecked:1710672000000 }
      ...
    listComparisons:
      { id#:a83, comparedAt:2026-12-05T08:00:00Z, added:0 }
      (one document per pubkey: when the lists of a loaded account were last compared with the peers', and how many
      nanopubs that brought)
      ...
    stores:
      { id#:'https://stores.example.com/r/a/', directory^:'https://stores.example.com/', checksum:'XyZ…',
        takenAt:2026-12-06T08:00:00Z, pubkeyCount:17, unlistedSince:2026-12-07T08:00:00Z }
      (one document per store of a directory among the peers; unlistedSince only while its directory does not list it)
      ...
    storePubkeys:
      { store^:'https://stores.example.com/r/a/', checksum:'XyZ…', pubkey^:a83, coreDone:2026-12-06T08:05:00Z,
        fullDone:'types: all', fullDoneAt:2026-12-06T08:06:00Z, blockedAtQuota:1000 }
      (one document per store and pubkey it holds nanopubs of, unique; coreDone once the pubkey's intro and
      endorsement lists were taken from the store, fullDone with the coverage its other lists were taken under,
      blockedAtQuota while the pubkey's quota keeps some of them out)
      ...
    tasks:
      { notBefore^:1710672000000, action^:CHECK_NEW }
      { notBefore^:1710672000100, action^:LOAD_FULL }
    publishBudget:
      { id#:'unapproved', windowStart:2026-10-23T12:00:00Z, count:17, granted:true }
      (one document; the shared allowance for publishing by unapproved pubkeys. `granted`
      is the outcome of the last request, written by the same update that counts it)

During trust state computation, intermediate `_loading` collections (`endorsements_loading`, `accounts_loading`, `agents_loading`, `trustPaths_loading`) are used and then renamed to replace the live collections in `RELEASE_DATA`. They are always built from scratch: `INIT_COLLECTIONS` drops whatever is still there before it starts inserting, so a cycle left half-built by a shutdown is discarded rather than added to.

`LOAD_CORE` fills `endorsements_loading` from this registry's own endorsement list of each account it reaches, after loading what a peer adds to that list (fetched with checksum-based skip-ahead, as is the account's intro list). The peer, picked at random, may be behind, so the endorsements are not taken from its stream: a peer that lacks some of them would remove them from that cycle (issue #265). The list only holds nanopubs this registry has verified and stored, and only grows, so a peer can delay a new endorsement but not remove one.

See also [RegistryDB.java](src/main/java/com/knowledgepixels/registry/RegistryDB.java).


## Trust Paths

Every account has at most one primary path (`>`) leading to it:

    $ > A
    $ > A > X
    $ > A > Y
    $ > B
    $ > B > C
    $ > B > C > D

Extended paths add a single extended edge (`~`) to the end of a primary path that can reach any other account,
including those with their own primary paths, as long as they are not already part of the given path
(so no single path can visit the same account more than once).

    $ > A ~ B
    $ > A > X ~ D
    $ > B > C ~ A

These extended paths can themselves not be further extended.
Therefore, each account can only append its endorsements to the location in its primary path.


## Trust State Snapshots

A registry reports two hashes, for two different questions:

- The **trust network hash** (`trustNetworkHash`, header `Nanopub-Registry-Trust-Network-Hash`) is the input side: who endorses whom.
  It is taken over the trust paths and nothing else, so registries running the same setting report the same value once they hold the same introductions and endorsements, whatever their local configuration.
  This is the value to compare between registries.
  It says that the paths are equal, not that the scores derived from them are: registries on different versions can agree on the network and still compute different ratios.
- The **trust state hash** (`trustStateHash`, header `Nanopub-Registry-Trust-State-Hash`) is the outcome on one registry: the accounts as it publishes them.
  It is taken over the content of the snapshot described below, so it depends on the network and also on what is local to the registry: explicit quotas, the quota authorities it lists, quota enforcement, and how far accounts have been loaded.
  This is the value consumers watch, and it is not meant to be compared between registries.

The trust state can change while the network stays the same, for example when a quota is granted or an account finishes loading.
A change of the network usually changes the trust state too, though not always in the same cycle: a newly endorsed account enters the network at once, and the trust state when it is loaded.

Downstream consumers (e.g. Nanopub Query) mirror the registry's trust state as immutable snapshots keyed by `trustStateHash`.
To let them load a given trust state atomically and side-by-side with earlier states, the registry persists a structured snapshot each time the hash transitions.

Snapshot writes happen inside `PUBLISH_TRUST_STATE`, which `RELEASE_DATA` queues as the very next task after it has renamed the `_loading` collections into place, so that what is published is the state the cycle computed and not one the loading chain has meanwhile worked on.
The task reads the accounts and edges once, takes the trust state hash over them, and compares it with the one recorded.
Because the hash is that of the content itself, anything a snapshot contains is covered by it: a changed status, ratio, quota, name or edge is a new trust state, with no list of cases to keep complete.
The snapshot is written before the new hash is recorded, so a consumer that sees the hash finds the snapshot.

Two situations publish nothing although the content differs from what is recorded:

- On a fresh registry, nothing is published until a cycle finds the initial full load complete, so that the first trust state is not a near-empty one.
- When a cycle has handed newly approved accounts to the loader, and publishing would add no account to the recorded trust state, a changed state is held back for that one cycle.
  Such an account is left out until it is loaded, but the scores of the accounts next to it move at once, because an endorser's share is divided among all it endorses.
  Published as they come, that would be two trust states for one event, and consumers rebuild on each.
  The next cycle publishes the account and the moved scores together.
  An account that has been loaded is never kept waiting by this: a state that adds an account is published at once, so each account appears in the cycle after the one that approved it, also while others keep arriving.
  Nor does it happen two cycles in a row, and an account holds things back only in the cycle that hands it to the loader: one that takes long to load delays nothing after that, and one the loader would pass over is not handed to it.
  A capped account whose quota has grown counts as handed to the loader too. It stays in the published state, as `capped`, and the next cycle publishes its new quota together with the status the load ends in.

For each hash transition, a single document is upserted into the `trustStateSnapshots` collection:

    trustStateSnapshots:
      { _id:'<trustStateHash>', trustStateCounter:42, createdAt:'2026-04-15T...', trustNetworkHash:'5d6e7f...',
        accounts: [ { pubkey, agent, name, nameCreatedAt, introNanopub, status, depth, pathCount, ratio, quota }, ... ],
        edges: [ { fromAgent, fromPubkey, toAgent, toPubkey, viaNanopub }, ... ] }

The `accounts` array omits the `$` sentinel and the accounts still in the internal `toLoad` status, and projects only fields that are outputs of the trust computation (volatile fields like the per-pubkey nanopub `count` are excluded).
The `edges` array holds the non-invalidated endorsements between published accounts.
Both are stored in the order they are hashed in: accounts by agent and pubkey, edges by their endpoints and source nanopublication.
`createdAt`, `trustStateCounter` and `trustNetworkHash` describe the snapshot and are not part of the hash.
Retention is capped at the 100 most recent snapshots; older entries are pruned in the same task.

An account can have several introductions. Its `name`, `nameCreatedAt` and `introNanopub` all come from one of them, chosen by a rule that does not depend on the order they are met in: an introduction with a name before one without, then the one created later (a dated one before an undated one), then the one with the smaller URI. An introduction whose timestamp cannot be read counts as undated.

The hash is taken over a text with one line per account and per edge, each a JSON array of the values in a fixed order, after a first line naming the format (`trust-state-1`).
See `calculateTrustStateHash` in [RegistryDB.java](src/main/java/com/knowledgepixels/registry/RegistryDB.java) for the exact form.

Consumers read snapshots via:

    GET /trust-state/<trustStateHash>.json

which returns an envelope `{ trustStateHash, trustStateCounter, createdAt, trustNetworkHash, accounts, edges }` with `Cache-Control: public, immutable, max-age=31536000`.
Snapshots recorded by older versions lack `trustNetworkHash`, and the oldest `edges`.
Returns `404` if the hash has been pruned or never existed.

Change detection uses the `Nanopub-Registry-Trust-State-Hash` response header (set on every response).
A typical consumer workflow:

1. `HEAD /` → read `Nanopub-Registry-Trust-State-Hash`
2. If the hash differs from the last seen, `GET /trust-state/<new_hash>.json` and load alongside the previous snapshot

See also [TrustStatePage.java](src/main/java/com/knowledgepixels/registry/TrustStatePage.java) and the snapshot writer in [Task.java](src/main/java/com/knowledgepixels/registry/Task.java) (`PUBLISH_TRUST_STATE`).
