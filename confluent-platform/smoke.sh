#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "${BASH_SOURCE[0]}")"

default_rest_url=http://localhost:18086
rest_url=${REST_PROXY_URL:-$default_rest_url}
rest_url=${rest_url%/}
registry_url=${SCHEMA_REGISTRY_URL:-http://localhost:18081}
topic=confluent-rest-smoke
media_type=application/vnd.kafka.v2+json
json_media_type=application/vnd.kafka.json.v2+json
run_id=$(od -An -N16 -tx1 /dev/urandom | tr -d '[:space:]')
group_url="$rest_url/consumers/smoke-$run_id"
consumer_url="$group_url/instances/smoke-$run_id"

http() {
  curl --silent --show-error --fail-with-body --connect-timeout 3 --max-time 30 "$@"
}

cleanup() {
  local status
  trap - EXIT
  if ! status=$(curl --silent --show-error --connect-timeout 3 --max-time 10 \
    --retry 2 --retry-delay 1 --output /dev/null --write-out '%{http_code}' \
    -X DELETE -H "Content-Type: $media_type" "$consumer_url") ||
    [[ "$status" != 204 && "$status" != 404 ]]; then
    printf 'Не удалось закрыть REST consumer smoke-%s.\n' "$run_id" >&2
    exit 1
  fi
}

http "${registry_url%/}/subjects" | jq -e 'type == "array"' >/dev/null
printf 'Schema Registry отвечает на GET /subjects.\n'

docker compose exec -T kafka kafka-topics --bootstrap-server kafka:29092 \
  --create --if-not-exists --topic "$topic" --partitions 1 --replication-factor 1
docker compose exec -T kafka kafka-topics --bootstrap-server kafka:29092 --describe --topic "$topic"

value=$(jq -cn --arg id "$run_id" '{id: $id, message: "hello from Kafka REST Proxy"}')
record=$(jq -cn --argjson value "$value" '{records: [{value: $value}]}')
produced=$(http -H "Content-Type: $json_media_type" -H "Accept: $media_type" \
  --data-binary "$record" "$rest_url/topics/$topic")
if ! jq -e '
  .offsets | length == 1 and
    (.[0] | .error_code == null and (.offset | type == "number") and
      .offset >= 0 and (.partition | type == "number"))
' <<<"$produced" >/dev/null; then
  printf 'Kafka REST Proxy не подтвердил отправку сообщения.\n%s\n' "$produced" >&2
  exit 1
fi
partition=$(jq -er '.offsets[0].partition' <<<"$produced")
offset=$(jq -er '.offsets[0].offset' <<<"$produced")

consumer=$(jq -cn --arg name "smoke-$run_id" \
  '{name: $name, format: "json", "auto.offset.reset": "earliest", "auto.commit.enable": "false"}')
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
created=$(http -H "Content-Type: $media_type" --data-binary "$consumer" "$group_url")
base_uri=$(jq -er --arg name "smoke-$run_id" 'select(.instance_id == $name) | .base_uri' <<<"$created")
if [[ "$rest_url" == "$default_rest_url" && "$base_uri" != "$consumer_url" ]]; then
  printf 'REST Proxy вернул base_uri %s, ожидался %s.\n' "$base_uri" "$consumer_url" >&2
  exit 1
fi
printf 'REST consumer создан. base_uri %s\n' "$base_uri"

subscription=$(jq -cn --arg topic "$topic" '{topics: [$topic]}')
http -H "Content-Type: $media_type" --data-binary "$subscription" "$consumer_url/subscription" >/dev/null

for ((attempt = 1; attempt <= 20; attempt++)); do
  records=$(http -H "Accept: $json_media_type" "$consumer_url/records?timeout=1000&max_bytes=1048576")
  if jq -e --arg topic "$topic" --argjson value "$value" --argjson offset "$offset" --argjson partition "$partition" \
    'any(.[]; .topic == $topic and .partition == $partition and .offset == $offset and .value == $value)' <<<"$records" >/dev/null; then
    next_offset=$((offset + 1))
    commit=$(jq -cn --arg topic "$topic" --argjson partition "$partition" --argjson offset "$offset" \
      '{offsets: [{topic: $topic, partition: $partition, offset: $offset}]}')
    http -H "Content-Type: $media_type" --data-binary "$commit" "$consumer_url/offsets" >/dev/null
    requested_partition=$(jq -c '{partitions: [.offsets[] | {topic, partition}]}' <<<"$commit")
    committed=$(http -X GET -H "Content-Type: $media_type" -H "Accept: $media_type" \
      --data-binary "$requested_partition" "$consumer_url/offsets")
    if ! jq -e --arg topic "$topic" --argjson partition "$partition" --argjson offset "$next_offset" \
      'any(.offsets[]; .topic == $topic and .partition == $partition and .offset == $offset)' \
      <<<"$committed" >/dev/null; then
      printf 'Kafka REST Proxy не подтвердил следующий offset %s.\n%s\n' "$next_offset" "$committed" >&2
      exit 1
    fi
    cleanup
    printf 'Прочитано сообщение %s из %s, раздел %s, offset %s. Подтверждён следующий offset %s.\n' \
      "$run_id" "$topic" "$partition" "$offset" "$next_offset"
    exit 0
  fi
done

printf 'REST consumer не получил сообщение %s из %s.\n' "$run_id" "$topic" >&2
exit 1
