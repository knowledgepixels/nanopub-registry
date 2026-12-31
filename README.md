[![Coverage Status](https://coveralls.io/repos/github/knowledgepixels/nanopub-registry/badge.svg?branch=main)](https://coveralls.io/github/knowledgepixels/nanopub-registry?branch=main)
[![semantic-release: angular](https://img.shields.io/badge/semantic--release-angular-e10079?logo=semantic-release)](https://github.com/semantic-release/semantic-release)

# Nanopub Registry

The Nanopub Registry implements a publication/lookup service as envisaged by
the [Knowledge Space](https://w3id.org/knowledge-space/).

See the [design document](design.md) for some more details on the conceptual and technical parts.

The Nanopub Registry is the second-generation publication/lookup service for nanopublications, superseding the
[nanopub-server](https://github.com/tkuhn/nanopub-server).

## Status

The Nanopub Registry is in production use, with several public instances running (see below). Parts of the trust
model - in particular the handling of endorsements - are still evolving.

## Public Instance

These are some currently running instances:

- https://registry.nanodash.net/
- https://registry.knowledgepixels.com/
- https://registry.petapico.org/

Or check out the [Nanopub Monitor](https://monitor.knowledgepixels.com/).

## Running an Instance

To run your own registry instance, copy the `docker-compose.override.yml.template` file to
`docker-compose.override.yml`, adjust the settings in its Section 1 (public URL, coverage, and peers), and run:

```bash
docker compose up -d
```

The registry serves plain HTTP on `localhost:9292` (plus a localhost-only metrics endpoint on `localhost:9293`). To
make it publicly reachable via HTTPS, run a reverse proxy (e.g. nginx) on the host that terminates TLS and forwards
to `localhost:9292`.

If that proxy rate-limits publishing, make it answer `429` with a `Retry-After` header rather than nginx's default
`503` (`limit_req_status 429;`). Publishing clients back off and retry on `429`, while a `503` reads as "this registry
is down, try another one" — which makes a throttled bulk publish fail instead of slowing down.

A registry listens for requests a moment before it has its database client. A request that arrives in that moment
is answered with `503` and a `Retry-After` header.

### Listings do not hold up single nanopubs

Read requests are served by 20 threads (`REGISTRY_READ_THREADS`). A request holds one of them until its answer is
written, and a listing of all nanopubs of a registry is hundreds of megabytes, written no faster than its client
reads it. So that listings do not hold all the threads, at most half of them serve listings at a time
(`REGISTRY_READ_MAX_LISTINGS_PER_STORE`, 10 by default): the paths under `nanopubs`, `list`, `pubkeys`, `agents`,
`agentAccounts` and `debug`. A listing above the limit is answered at once with `503` and a `Retry-After` header,
and is not queued. A single nanopub, a single agent, the trust state and the registry's own page are not limited.
`0` switches the limit off.

A client is given up if it reads nothing of an answer for a minute, or reads less than 8192 bytes a second
(`REGISTRY_READ_MIN_BYTES_PER_SECOND`, `0` for no such limit) over a minute in which the registry mostly waited
for it. Its connection is closed without the answer being ended, so that it does not take a part for the whole. A
listing of nanopubs can be taken up again where it broke off, with `afterCounter` or `afterChecksums`.

These limits are for all clients together. Limits for each client, by its address, are the reverse proxy's to set.

## Read-only Instance from a Static File

A registry can also serve a fixed set of nanopublications without MongoDB: the nanopubs, their lists and the
registry's metadata are built once into a single [rete](https://github.com/caviri/rete) file, and a stateless registry
container serves it through a `rete serve` sidecar that answers SPARQL straight from the file. This is the cheap way to
publish a large collection: build the file, drop it on any host, run the two containers. The same file is a regular
SPARQL-queryable dataset, with every nanopub in its own named graphs.

A read-only instance accepts no nanopubs (`POST /` answers `405`, which publishing clients take as "try the next
registry"), runs no trust computation and syncs with no peers. It reports `Nanopub-Registry-Read-Only: true`, and what
it holds as one checksum over all its nanopubs (`Nanopub-Registry-Store-Checksum`, `storeChecksum` in `/.json`). Since
it computes no trust, it publishes none: no accounts, no agents, and one empty trust state snapshot. The pubkeys and their
lists are served as usual; that is what consumers need to load the content.

Build the file from nanopub files (TriG, N-Quads or Jelly, optionally gzipped; their order defines the load counters):

```bash
./mvnw package -DskipTests
scripts/build-readonly.sh --title "Workshop 2026" --description "$(cat about.md)" \
  data/readonly dumps/*.trig.gz -- --setting setting.trig
```

The title is required. It goes into the file's Dataset Card, together with the description (Markdown, up to 8 KiB) and,
if given, `--license` and `--source`. A directory that serves the file shows them for it, and so does every copy of
it: they are part of the file and of its content hash, so changing them later makes it another file.

The script runs the registry's `Build` command, which verifies every nanopub (trusty artifact code, signature, size
limits) and writes `data/readonly/registry.nq.gz`, and then `rete build` in the `ghcr.io/caviri/rete-cli` container,
which turns that into `data/readonly/registry.rete`. Keep the `.nq.gz`: the rete format is pre-1.0, and a format change
means re-running only the second step. The rete version is the one `rete.Dockerfile` names (0.7, which writes
format `0x08`). It also serves the files that rete 0.5 wrote (`0x06`), so an existing file needs no rebuild; a file
it writes is not read by a rete before 0.7. `Build --help` lists the options (coverage, `--no-content-quads` for a smaller
registry-only file, `--skip-verify`, batch size).

Run it, and check the file through the running sidecar:

```bash
READONLY_DATA_DIR=data/readonly docker compose -f docker-compose.readonly.yml up -d   # or any directory you own
java -cp target/nanopub-registry-*-fat.jar com.knowledgepixels.registry.readonly.Validate --sparql http://localhost:7878/sparql
```

`Validate` re-verifies every nanopub from its stored TriG, compares the TriG, Jelly and content graphs, walks every
list's position and checksum chain and the counter and id chains, and checks the trust state. See the
[design document](design.md#read-only-mode) for the file's layout.

### Several files behind one address

One instance can serve several registry files, each as a registry of its own under a path. Give it the files' SPARQL
endpoints by name instead of the single one:

```
REGISTRY_READ_ONLY_STORES=one=http://rete-one:7878/sparql two=http://rete-two:7878/sparql
```

Each file, a *store*, is then served under `/r/<name>/` (`/r/one/`, `/r/two/`), with everything a read-only instance
serves. The root is a *directory*: its info (`/.json`) lists the stores with their paths and checksums, and
`/np/<artifact code>` serves a nanopublication from whichever store holds it. Each store needs a `rete serve` of its
own, as that serves one file; `docker-compose.readonly.yml` has a second one commented out. Names are made of
lower-case letters, digits and hyphens.

For files that come and go, point the instance at a folder instead, and it starts and stops a `rete serve` per file
itself:

```
REGISTRY_READ_ONLY_STORE_DIR=/data/stores
```

`docker-compose.stores.yml` runs such an instance from the published image, with the files in `data/stores`
(`STORES_DIR` names another folder):

```bash
docker compose -f docker-compose.stores.yml up -d
```

Every `.rete` file in that folder is then a store. It is served under `/r/<hash>/`, where the hash is the content
hash that rete keeps in the file (32 hex characters, the one `rete info` and `rete verify` show). It is listed with
the name of the file as its `label`, and with the `title`, `description`, `license` and `source` of the file's Dataset
Card, those it has; the page shows the title, or the name of the file if there is none. The path so names the file itself: the same file has the same path on every
directory that serves it, a copy can be checked against it, and two files never clash over a name. The folder is
looked at every 30 seconds (`REGISTRY_READ_ONLY_STORE_SCAN_INTERVAL`): a new file is served, one that is
gone is stopped, and a file replaced by another is another store, under its own hash. Put a file in place by renaming
it (`mv` within the same filesystem), so that it is complete when it appears; one that is cut short is not served.
Whether a file is what its hash says is checked while it is served already (`rete verify`, which reads all of it:
14 seconds for 380 MB), and a file that is not intact is taken off the list again.

The file itself is offered too, at `/r/<hash>.rete`, and range requests on it are honoured. As a rete file can be
queried by reading parts of it, anybody can run SPARQL over a store from their side, without a SPARQL endpoint being
open on yours (for the full network: 1.6 MB fetched for a lookup, 25 MB of 380 MB for a count over everything):

```
rete sparql-url https://url.of.this.registry.com/r/<hash>.rete 'SELECT * WHERE { GRAPH ?g { ?s ?p ?o } } LIMIT 10'
```

The answers carry CORS headers, so that such a client can also run in a browser. `REGISTRY_READ_ONLY_STORE_FILES=false`
switches the files off. The registry does not limit how much of them is fetched; that is for the reverse proxy,
which sees the clients' addresses. With nginx, for example:

```
limit_conn_zone $binary_remote_addr zone=storefiles:10m;   # in the http block

location ~ ^/r/[0-9a-f]+\.rete$ {
    limit_conn storefiles 8;        # connections per client address
    limit_conn_status 429;
    limit_rate_after 20m;           # the first 20 MB of an answer at full speed,
    limit_rate 5m;                  # the rest at 5 MB/s per connection
    proxy_max_temp_file_size 0;     # do not copy the file to the proxy's disk
    proxy_pass http://localhost:9292;
}
```

Leave `proxy_buffering` on: nginx does not apply `limit_rate` without it. The queries tried read a few hundred KB per
request and are not slowed by this; a download of a whole file is.

Serving from a folder needs the `rete` binary. The image carries it, in the version `rete.Dockerfile` names (the
build copies it out of that rete image, so building the image needs Docker); elsewhere it is `rete` from the path,
or the one `REGISTRY_RETE_BINARY` names.

### One slow store does not hold up the others

Read requests are served by 20 threads (`REGISTRY_READ_THREADS`), on any registry. A request holds one of them
for as long as its store takes to answer, and a full listing of a large store takes minutes. So that a few such
listings, or a store that has stopped answering, do not hold all of them, each store of a directory serves at
most 6 requests at a time (`REGISTRY_READ_MAX_PER_STORE`), of which at most 3 are listings
(`REGISTRY_READ_MAX_LISTINGS_PER_STORE`; the paths under `nanopubs`, `list`, `pubkeys`, `agents`, `agentAccounts`
and `debug`). A request above a limit is answered at once with `503` and a `Retry-After` header, and is not queued.
`0` switches a limit off. A registry that is no directory has one store, and only the limit on its listings
described [above](#listings-do-not-hold-up-single-nanopubs).

A query to a store's endpoint is given up when the endpoint sends nothing for 5 minutes. That is RDF4J's
`org.eclipse.rdf4j.client.sparql.http.socketTimeout`, in milliseconds, and a value given as a Java system
property is kept.

### Copying the files of other directories

A directory can copy the files that other directories offer, and serve them as stores of its own:

```
REGISTRY_READ_ONLY_STORE_SOURCES=https://stores.registry.example.org/ https://other.example.org/
REGISTRY_READ_ONLY_STORE_COPY_DIR=/data/copies
```

The sources are looked at every 10 minutes (`REGISTRY_READ_ONLY_STORE_COPY_INTERVAL`, in seconds). A file a source
offers is downloaded into the copies folder, which the instance has to be able to write to, and served like the files
of the folder above: under the same `/r/<hash>/` path as on the source, as `<hash>.rete`, and with what its card says. Smaller files
are copied first, one at a time. A download that breaks off is resumed, from any source that offers the file. A copy
is put in place only once it has the hash it is listed under and `rete verify` finds it intact, so it does not matter
which source it came from. The copies take at most 50,000 MB (`REGISTRY_READ_ONLY_STORE_COPY_BUDGET`, in MB) and
leave at least 10,000 MB free on their disk (`REGISTRY_READ_ONLY_STORE_COPY_MIN_FREE`, in MB). A copies folder
without a folder of files of its own makes a directory too.

Nothing a source does later is followed: a file it stops offering stays here. What is remembered instead is what this
directory has held. `held.txt` in the copies folder lists the hashes of its files, its own and the copied ones, and a
file whose hash is listed there is not copied again, so a file taken out of either folder stays out. Remove its line
to have it copied again, or add a hash to keep a file from being copied at all.

## Development

The recommended development environment is Docker Compose too. Optional development features like remote JVM
debugging (`localhost:5005`) and Mongo Express (`localhost:8081`) can be enabled in the development section of
`docker-compose.override.yml`. To build and run from the local sources, simply run:

```bash
./run.sh
```
