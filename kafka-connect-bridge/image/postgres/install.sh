#!/bin/sh
set -eu

plugin_root=${1:?Usage: install.sh PLUGIN_ROOT}
version=10.9.6
sha256=1581f133644c34b9a6cfcf0a6f2011fc1c66ecbb458a175c936018a38b72be27
workdir=$(mktemp -d)
trap 'rm -rf "$workdir"' EXIT

archive="$workdir/jdbc.zip"
curl --fail --location --silent --show-error --connect-timeout 20 \
    --retry 3 --retry-all-errors --output "$archive" \
    "https://api.hub.confluent.io/api/plugins/confluentinc/kafka-connect-jdbc/versions/$version/archive"
printf '%s  %s\n' "$sha256" "$archive" | sha256sum -c -
mkdir -p "$plugin_root"
unzip -qo "$archive" -d "$plugin_root"
