#!/usr/bin/env bash
set -euo pipefail

gateway_url=${LAB_GATEWAY_URL:-http://localhost:18082}
url="${gateway_url%/}/lab/hello"
expected=${LAB_POLICY_VALUE:-hello-gravitee}

result=$(mktemp -d)
trap 'rm -rf "$result"' EXIT

policy_header_matches() {
  LAB_SMOKE_EXPECTED="$expected" awk '
    tolower($0) ~ /^x-lab-policy:/ {
      sub(/^[^:]*:[ \t]*/, "")
      sub(/[ \t\r]+$/, "")
      matches += ($0 == ENVIRON["LAB_SMOKE_EXPECTED"])
      count++
    }
    END { exit !(count == 1 && matches == 1) }
  ' "$result/headers"
}

for ((attempt = 1; attempt <= 40; attempt++)); do
  if status=$(curl --silent --connect-timeout 2 --max-time 5 \
    --dump-header "$result/headers" --output "$result/body" --write-out '%{http_code}' "$url") &&
    [[ "$status" == 200 ]] &&
    policy_header_matches &&
    jq -e '. == {"message": "hello from upstream"}' "$result/body" >/dev/null 2>&1; then
    printf 'GET %s → HTTP %s\nX-Lab-Policy: %s\n' "$url" "$status" "$expected"
    cat "$result/body"
    printf '\n'
    exit 0
  fi
  sleep 2
done

printf 'Проверка GET %s не прошла. Последний статус HTTP %s.\n' "$url" "$status" >&2
for part in headers body; do
  if [[ -s "$result/$part" ]]; then
    cat "$result/$part" >&2
  fi
done
printf '\n' >&2
exit 1
