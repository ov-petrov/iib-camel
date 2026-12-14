# Локальный стенд Confluent Platform

Минимальная сборка Confluent Platform 8.4.1 для проверки доступа к Kafka по HTTP. В стенде один брокер Apache Kafka в
режиме KRaft, отдельный REST Proxy и Schema Registry. Базовые возможности этих трёх компонентов доступны без ключа
Enterprise. [Образы Confluent](https://docs.confluent.io/platform/8.4/installation/docker/image-reference.html) · [Лицензирование](https://docs.confluent.io/platform/current/installation/license.html)

## Запуск

Выполните из каталога `confluent-platform`.

```sh
docker compose up -d --wait --wait-timeout 240
docker compose ps
./smoke.sh
```

Для проверки нужны `curl` и `jq`. Скрипт создаёт учебный топик `confluent-rest-smoke`, отправляет новую запись через
REST Proxy и читает её через HTTP consumer API. Затем он фиксирует offset и закрывает consumer. Учебные записи остаются
в топике.

| Компонент       | С хостовой машины                                           | Из сети Compose               |
|-----------------|-------------------------------------------------------------|-------------------------------|
| Kafka           | `localhost:19092`                                           | `kafka:29092`                 |
| Schema Registry | [localhost:18081/subjects](http://localhost:18081/subjects) | `http://schema-registry:8081` |
| REST Proxy      | [localhost:18086/topics](http://localhost:18086/topics)     | `http://rest-proxy:18086`     |

Браузер покажет JSON со списком тем или зарегистрированных схем. Можно получить сведения об учебном топике либо
отправить ещё одно сообщение.

```sh
curl -fsS http://localhost:18086/topics/confluent-rest-smoke | jq

curl -fsS http://localhost:18086/topics/confluent-rest-smoke \
  -H 'Content-Type: application/vnd.kafka.json.v2+json' \
  -d '{"records":[{"key":"demo","value":{"message":"hello from REST Proxy"}}]}' | jq
```

REST Proxy сам подключается к Kafka по внутреннему адресу. Для JSON в этом опыте достаточно брокера и REST Proxy. Schema
Registry пригодится при работе с Avro, Protobuf и JSON Schema. REST Proxy объявляет в ответах адрес
`http://localhost:18086`, чтобы HTTP-клиент на хосте мог использовать возвращённый
`base_uri`. [Справочник REST Proxy](https://docs.confluent.io/platform/current/kafka-rest/api.html)

Все опубликованные порты слушают loopback. У брокера один узел, соединения настроены для локальной работы без TLS и
аутентификации. Данные Kafka и схемы сохраняются в Docker-томе `confluent-platform_kafka-data`.

## Остановка и диагностика

- `docker compose logs -f kafka schema-registry rest-proxy` показывает журналы.
- `docker compose down` останавливает сервисы, том с данными сохраняется.
- `docker compose down -v` удаляет том вместе с топиками, сообщениями и схемами этого стенда.
