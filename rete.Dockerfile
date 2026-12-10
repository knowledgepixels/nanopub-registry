# The rete version of this registry. Its image carries the rete binary of the image named
# here: the build copies it out (scripts/rete-binary.sh, run in the package phase) and jib adds
# it as /usr/local/bin/rete, which a read-only instance serving a folder of files
# (REGISTRY_READ_ONLY_STORE_DIR) starts one `rete serve` per file with. It is also the version
# scripts/build-readonly.sh builds files with, and the one CI runs the tests that need rete
# against.
#
# The registry reads rete's output (`rete info`, `rete verify`) and its SPARQL answers, so a
# new version is taken up only with the test suite passing against it.
#
# rete is published under the Apache License 2.0 (https://github.com/caviri/rete). The image
# jib builds is for x86-64, and the binary is taken for that platform.

FROM ghcr.io/caviri/rete-cli:0.7.11 AS rete
