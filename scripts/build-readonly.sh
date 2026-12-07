#!/usr/bin/env bash
# Builds a read-only registry file: nanopub files -> registry.nq.gz (the N-Quads source, via
# the registry's Build command) -> registry.rete (via the rete CLI container).
#
#   scripts/build-readonly.sh OUTDIR INPUT... [-- BUILD-OPTIONS...]
#
# Example:
#   scripts/build-readonly.sh data/readonly dumps/*.trig.gz -- --setting setting.trig --test-instance
#
# Needs the fat jar in target/ (./mvnw package -DskipTests) and Docker. Keep the .nq.gz:
# the rete format is pre-1.0, and a format change means re-running only the second step.
#
# For a large input, both steps need to be given memory or told to do with less:
#   JAVA_OPTS        for the first step, which keeps about 1 KB per nanopub on the heap (109,000
#                    nanopubs build with -Xmx256m, with 113 MB in use at the end), so e.g.
#                    JAVA_OPTS=-Xmx12g for 8 million
#   RETE_BUILD_OPTS  further options for rete build. Without any it holds the whole graph in
#                    memory (3.7 GB for 109,000 nanopubs); RETE_BUILD_OPTS="--memory-budget-mb 4096"
#                    has it build within about that much, with temporary files next to the output
#                    (measured with 1024: 1.3 GB at the peak, and 5m46s where it took 4m24s).
set -euo pipefail

# The rete version is the one readonly.Dockerfile names, so that a file is built by the version that serves it.
RETE_IMAGE="${RETE_IMAGE:-$(sed -n 's/^FROM \(ghcr\.io\/caviri\/rete-cli:[^ ]*\) AS rete$/\1/p' "$(dirname "$0")/../readonly.Dockerfile")}"
[ -n "$RETE_IMAGE" ] || { echo "No rete image named in readonly.Dockerfile; set RETE_IMAGE" >&2; exit 2; }
JAR="${REGISTRY_JAR:-$(ls -t "$(dirname "$0")"/../target/nanopub-registry-*-fat.jar 2>/dev/null | head -1)}"
[ -n "$JAR" ] || { echo "No fat jar in target/; run ./mvnw package -DskipTests first" >&2; exit 2; }

if [ $# -lt 2 ]; then
  sed -n '2,12p' "$0"
  exit 2
fi

outdir="$1"; shift
inputs=()
while [ $# -gt 0 ] && [ "$1" != "--" ]; do
  inputs+=("$1"); shift
done
[ $# -gt 0 ] && shift   # drop the --
if ! mkdir -p "$outdir" 2>/dev/null; then
  echo "Cannot create $outdir (its parent is probably owned by root, like a Docker-created data/ directory)." >&2
  echo "Choose a directory you own, or fix the ownership, e.g. sudo chown \$USER $(dirname "$outdir")" >&2
  exit 2
fi

echo "== 1/2 building $outdir/registry.nq.gz from ${#inputs[@]} input(s)"
java ${JAVA_OPTS:-} -cp "$JAR" com.knowledgepixels.registry.readonly.Build \
  "${inputs[@]}" --out "$outdir/registry.nq.gz" --rejects "$outdir/rejects.txt" "$@"

echo "== 2/2 building $outdir/registry.rete with $RETE_IMAGE"
docker run --rm -v "$(cd "$outdir" && pwd):/data" "$RETE_IMAGE" \
  build /data/registry.nq.gz -o /data/registry.rete --card --title "Nanopub Registry snapshot" ${RETE_BUILD_OPTS:-}

echo "== done: $(ls -la "$outdir/registry.rete" | awk '{print $5}') bytes"
echo "   serve with: READONLY_DATA_DIR=$outdir docker compose -f docker-compose.readonly.yml up -d"
