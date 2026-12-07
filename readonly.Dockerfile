# The registry image with the rete binary added, for a read-only instance that serves the
# registry files in a folder (REGISTRY_READ_ONLY_STORE_DIR) and starts a `rete serve` per
# file itself. The standard image does not carry the binary; a read-only instance that is
# given its SPARQL endpoints (REGISTRY_READ_ONLY_SPARQL_URL, REGISTRY_READ_ONLY_STORES) does
# not need it.
#
#     docker build -f readonly.Dockerfile -t nanopub/registry:readonly .
#
# rete is published under the Apache License 2.0 (https://github.com/caviri/rete). The binary
# is built for x86-64.

FROM ghcr.io/caviri/rete-cli:0.7.11 AS rete

FROM nanopub/registry:latest

COPY --from=rete /usr/local/bin/rete /usr/local/bin/rete
