#!/bin/sh
set -eu

archive_dir=${1:?Usage: install-connectors.sh ARTIFACT_DIRECTORY PLUGIN_DIRECTORY}
plugin_root=${2:?Usage: install-connectors.sh ARTIFACT_DIRECTORY PLUGIN_DIRECTORY}
script_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
archive_dir=$(CDPATH= cd -- "$archive_dir" && pwd)
mkdir -p "$plugin_root"

# Проверяем локальные дистрибутивы и раскладываем плагины по отдельным каталогам.
while read -r checksum filename plugin_dir _url; do
    archive="$archive_dir/$filename"
    if [ ! -f "$archive" ]; then
        printf 'Missing %s. Run sh image/download-connectors.sh before building the image.\n' "$filename" >&2
        exit 1
    fi
    printf '%s  %s\n' "$checksum" "$archive" | sha256sum -c -

    case "$filename" in
        *.jar)
            mkdir -p "$plugin_root/$plugin_dir"
            install -m 0644 "$archive" "$plugin_root/$plugin_dir/$filename"
            ;;
        *.zip)
            (cd "$plugin_root" && jar xf "$archive")
            ;;
        *.tar.gz)
            tar -xzf "$archive" -C "$plugin_root"
            ;;
        *)
            printf 'Unsupported connector archive: %s\n' "$filename" >&2
            exit 1
            ;;
    esac
done < "$script_dir/connector-artifacts.lock"
