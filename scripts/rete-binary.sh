#!/usr/bin/env bash
# Copies the rete binary out of the image that rete.Dockerfile names, for x86-64, and prints
# the name of that image.
#
#   scripts/rete-binary.sh OUTFILE
#
# Run by the build in the package phase, so that the registry's image carries the binary
# (target/rete/rete, added by jib as /usr/local/bin/rete). Needs Docker, as the tests do.
set -euo pipefail

[ $# -eq 1 ] || { sed -n '2,8p' "$0" >&2; exit 2; }
out="$1"
image=$(sed -n 's/^FROM \(ghcr\.io\/caviri\/rete-cli:[^ ]*\) AS rete$/\1/p' "$(dirname "$0")/../rete.Dockerfile")
[ -n "$image" ] || { echo "No rete image named in rete.Dockerfile" >&2; exit 2; }

mkdir -p "$(dirname "$out")"
docker pull -q --platform linux/amd64 "$image" >/dev/null
container=$(docker create --platform linux/amd64 "$image")
trap 'docker rm "$container" >/dev/null' EXIT
docker cp "$container":/usr/local/bin/rete "$out"
echo "$image"
