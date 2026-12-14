#!/bin/sh
set -eu

script_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
archive_dir="$script_dir/../connector-artifacts"
mkdir -p "$archive_dir"

# Повторно используем файлы, которые совпадают с закреплёнными SHA-256.
while read -r checksum filename _plugin_dir url; do
    archive="$archive_dir/$filename"
    if [ -f "$archive" ] && printf '%s  %s\n' "$checksum" "$archive" | sha256sum -c - >/dev/null 2>&1; then
        printf 'Cached: %s\n' "$filename"
        continue
    fi

    # Переносим файл в кэш после проверки. Прерванная загрузка оставляет старый файл на месте.
    download_path=$(mktemp "$archive_dir/.download.XXXXXX")
    trap 'rm -f "$download_path"' EXIT
    printf 'Downloading: %s\n' "$filename"
    curl --fail --silent --show-error --location --connect-timeout 20 \
        --retry 3 --retry-all-errors --output "$download_path" "$url"
    printf '%s  %s\n' "$checksum" "$download_path" | sha256sum -c -
    mv -f "$download_path" "$archive"
    trap - EXIT
done < "$script_dir/connector-artifacts.lock"
