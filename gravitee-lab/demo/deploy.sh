#!/usr/bin/env bash
set -euo pipefail

demo_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
definition="$demo_dir/api.json"
management_url=${LAB_MANAGEMENT_URL:-http://localhost:18083}
apis_url="${management_url%/}/management/v2/organizations/DEFAULT/environments/DEFAULT/apis"
credentials="${LAB_ADMIN_USERNAME:-admin}:${LAB_ADMIN_PASSWORD:-admin}"
api_id=$(jq -er '.api.id' "$definition")
cross_id=$(jq -er '.api.crossId' "$definition")

response=$(mktemp)
trap 'rm -f "$response"' EXIT

request() {
  local method=$1
  local url=$2
  shift 2
  curl --silent --show-error --basic --user "$credentials" \
    --connect-timeout 3 --max-time 30 --request "$method" \
    --header 'Accept: application/json' --header 'Content-Type: application/json' \
    --output "$response" --write-out '%{http_code}' "$@" "$url"
}

check_status() {
  local actual=$1
  local expected=$2
  local operation=$3
  if [[ "$actual" != "$expected" ]]; then
    printf '%s: HTTP %s, ожидался HTTP %s\n' "$operation" "$actual" "$expected" >&2
    cat "$response" >&2
    exit 1
  fi
}

api_url="$apis_url/$api_id"
for ((attempt = 1; attempt <= 60; attempt++)); do
  status=$(request GET "$apis_url?perPage=1" 2>/dev/null) || status=000
  case "$status" in
    200) break ;;
    000|404|502|503|504) sleep 2 ;;
    *) check_status "$status" 200 'Готовность Management API' ;;
  esac
done
check_status "$status" 200 'Готовность Management API'

status=$(request GET "$api_url")
if [[ "$status" == 404 ]]; then
  status=$(request POST "$apis_url/_import/definition" --data-binary "@$definition")
  check_status "$status" 201 'Импорт API'
else
  check_status "$status" 200 'Чтение API'
fi

if ! jq -e --arg id "$api_id" --arg cross_id "$cross_id" \
  '.id == $id and .crossId == $cross_id and .definitionVersion == "V4"' "$response" >/dev/null; then
  printf 'API %s не совпадает с определением учебного API.\n' "$api_id" >&2
  exit 1
fi

state=$(jq -er '.state' "$response")
case "$state" in
  STOPPED)
    status=$(request POST "$api_url/_start")
    check_status "$status" 204 'Запуск API'
    ;;
  STARTED)
    if ! jq -e '.deployedAt != null' "$response" >/dev/null; then
      status=$(request POST "$api_url/deployments" --data-binary '{}')
      check_status "$status" 202 'Развёртывание API'
    fi
    ;;
  *)
    printf 'Неизвестное состояние API %s: %s\n' "$api_id" "$state" >&2
    exit 1
    ;;
esac

printf 'Учебный API %s запущен. Для проверки выполните ./demo/smoke.sh.\n' "$api_id"
