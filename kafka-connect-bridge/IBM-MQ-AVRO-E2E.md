# Сквозная проверка IBM MQ → Kafka Connect → Kafka Avro

Сценарий отправляет JMS `TextMessage` с SOAP в реальную очередь IBM MQ. Штатный IBM MQ Source читает сообщение, а
`SoapEnvelopeRecordBuilder` извлекает четыре поля MQMD. Затем AvroConverter использует заранее зарегистрированную схему,
и тестовый consumer читает результат из Kafka. Отправитель сообщает `JMSMessageID`, по которому проверяется именно
отправленное в этом прогоне сообщение.

Нужны Docker Compose v2, JDK 17+, Jikkou 1.1.0, `curl` и `jq`. Команды выполняйте в одном терминале из каталога
`kafka-connect-bridge`. Пример использует официальный IBM MQ Advanced for Developers и его стандартные очереди.
Значение `LICENSE: accept` означает принятие условий IBM. Запускайте сервис `mq` после принятия этих условий.
[Конфигурация IBM MQ для разработчиков](https://github.com/ibm-messaging/mq-container/blob/master/docs/developer-config.md)

## 1. Собрать образ и подготовить стенд

```bash
sh image/download-connectors.sh
docker build -f Dockerfile -t connect-bridge:mqmd-e2e ..

export BRIDGE_PROJECT_DIR="$PWD"
LAB=$(mktemp -d)
printf 'Каталог стенда: %s\n' "$LAB"
printf 'Введите пароль app для временного IBM MQ, минимум 8 символов: '
read -r -s MQ_PASSWORD
printf '\n'
export MQ_PASSWORD
```

Сохраните файл стенда следующей командой. Порты опубликованы на loopback. У worker и CLI разные bootstrap-адреса,
поскольку worker работает в сети Docker, а Jikkou запускается на машине оператора.

```bash
cat > "$LAB/compose.yaml" <<'YAML'
name: bridge-mq-avro-e2e
services:
  kafka:
    image: apache/kafka:4.2.2
    environment:
      KAFKA_NODE_ID: "1"
      KAFKA_PROCESS_ROLES: broker,controller
      KAFKA_LISTENERS: BROKER://:9092,CONTROLLER://:9093,HOST://:39092
      KAFKA_ADVERTISED_LISTENERS: BROKER://kafka:9092,HOST://127.0.0.1:39752
      KAFKA_LISTENER_SECURITY_PROTOCOL_MAP: BROKER:PLAINTEXT,CONTROLLER:PLAINTEXT,HOST:PLAINTEXT
      KAFKA_CONTROLLER_LISTENER_NAMES: CONTROLLER
      KAFKA_INTER_BROKER_LISTENER_NAME: BROKER
      KAFKA_CONTROLLER_QUORUM_VOTERS: 1@kafka:9093
      KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR: "1"
      KAFKA_AUTO_CREATE_TOPICS_ENABLE: "false"
    ports:
      - "127.0.0.1:39752:39092"

  registry:
    image: confluentinc/cp-schema-registry:8.4.1
    environment:
      SCHEMA_REGISTRY_HOST_NAME: registry
      SCHEMA_REGISTRY_KAFKASTORE_BOOTSTRAP_SERVERS: PLAINTEXT://kafka:9092
      SCHEMA_REGISTRY_LISTENERS: http://0.0.0.0:8081
      SCHEMA_REGISTRY_KAFKASTORE_TOPIC_REPLICATION_FACTOR: "1"
    ports:
      - "127.0.0.1:39751:8081"

  mq:
    image: icr.io/ibm-messaging/mq:9.4.5.1-r1
    platform: linux/amd64
    environment:
      LICENSE: accept
      MQ_QMGR_NAME: QM1
      MQ_APP_PASSWORD: "${MQ_PASSWORD:?set MQ_PASSWORD}"
    ports:
      - "127.0.0.1:39754:1414"

  worker:
    image: connect-bridge:mqmd-e2e
    user: "1000"
    entrypoint:
      - /opt/kafka/bin/connect-distributed.sh
      - /etc/connect/worker.properties
    environment:
      KAFKA_BOOTSTRAP_SERVERS: kafka:9092
      POD_IP: worker
      CONNECT_STORAGE_RF: "1"
      MQ_QUEUE_MANAGER: QM1
      MQ_CONNECTION_NAME: "mq(1414)"
      MQ_CHANNEL: DEV.APP.SVRCONN
      MQ_USERNAME: app
      MQ_PASSWORD: "${MQ_PASSWORD:?set MQ_PASSWORD}"
      MQ_AVRO_SOURCE_QUEUE: DEV.QUEUE.1
      MQ_SCHEMA_REGISTRY_URL: http://registry:8081
    volumes:
      - "${BRIDGE_PROJECT_DIR}/k8s/base/worker.properties:/etc/connect/worker.properties:ro"
    ports:
      - "127.0.0.1:39753:8083"
YAML

docker compose -f "$LAB/compose.yaml" up -d kafka registry mq
```

Образ IBM указан для `linux/amd64`. На ARM Docker должен уметь запускать контейнеры этой архитектуры. Если
используете имеющийся тестовый queue manager, подключите worker к его адресу и укажите те же параметры в отправителе.
Учётной записи нужны права PUT и GET на тестовой входной очереди. В примере `MQ_APP_PASSWORD` используется для
локального
стенда. Для других развёртываний IBM рекомендует
секреты. [Аутентификация IBM MQ в контейнере](https://github.com/ibm-messaging/mq-container/blob/master/docs/pluggable-connauth.md)

## 2. Проверить готовность очередей и зарегистрировать схему

Когда IBM MQ закончит инициализацию, команда покажет `STATUS(Running)`. Вторая команда покажет очереди
`DEV.QUEUE.1` и `DEV.QUEUE.2`. Для этого прогона первая очередь должна быть пустой. Вторая используется как
`JMSReplyTo` в тестовом сообщении.

```bash
docker compose -f "$LAB/compose.yaml" exec -T mq dspmq
printf '%s\n' 'DISPLAY QLOCAL(DEV.QUEUE.1) CURDEPTH' 'DISPLAY QLOCAL(DEV.QUEUE.2) CURDEPTH' |
  docker compose -f "$LAB/compose.yaml" exec -T mq runmqsc QM1
```

```bash
export JIKKOUCONFIG="$PWD/jikkou/context.json"
export BRIDGE_KAFKA_BOOTSTRAP=127.0.0.1:39752
export BRIDGE_SCHEMA_REGISTRY_URL=http://127.0.0.1:39751
export BRIDGE_CONNECT_URL=http://127.0.0.1:39753

curl -fsS --retry 20 --retry-connrefused --retry-delay 2 "$BRIDGE_SCHEMA_REGISTRY_URL/subjects"
jikkou apply -f topics/mq-avro.tpl -v replicas=1 -v minIsr=1
jikkou apply -f schemas/mq-soap-envelope.yaml
curl -fsS "$BRIDGE_SCHEMA_REGISTRY_URL/subjects/bridge.from.ibm-mq.avro-value/versions/latest" |
  jq '{subject, version, id}'
```

На чистом стенде ожидается версия схемы `1`. Числовой ID назначает Registry. Конвертер использует эту схему при
сериализации значения Kafka.

## 3. Запустить worker и коннектор

```bash
docker compose -f "$LAB/compose.yaml" up -d worker
curl -fsS --retry 20 --retry-connrefused --retry-delay 2 "$BRIDGE_CONNECT_URL/health"
jikkou apply -f connectors/ibm-mq/source-avro.yaml.tpl
curl -fsS "$BRIDGE_CONNECT_URL/connectors/ibm-mq-avro-source/status" | jq .
```

Перед отправкой дождитесь `RUNNING` у самого коннектора и у его задачи. При старте этой конфигурации только
`ibm-mq-avro-source` должен читать `DEV.QUEUE.1`.

## 4. Отправить JMS TextMessage с SOAP

Отправитель задаёт `CorrelId`, `JMSReplyTo` и UTF-8. JMS-клиент отправляет текст для native MQ с CCSID `1208`.
Queue manager присваивает `MsgId`, а IBM JMS возвращает его отправителю через `JMSMessageID` с префиксом `ID:`.
[Отправитель](examples/ibm-mq-avro/SendSoap.java) · [Маппинг JMS-полей в MQMD](https://www.ibm.com/docs/en/ibm-mq/10.0.x?topic=messages-mapping-jms-header-fields-send-publish)

Перед отправкой сохраните текущий конец единственной партиции. Это позволит прочитать новую запись, если вы
уже запускали сценарий на этом стенде.

```bash
next_offset=$(docker compose -f "$LAB/compose.yaml" exec -T kafka /opt/kafka/bin/kafka-get-offsets.sh \
  --bootstrap-server kafka:9092 --topic bridge.from.ibm-mq.avro --time -1 |
  awk -F: '$1 == "bridge.from.ibm-mq.avro" && $2 == 0 {print $3}')
printf 'Начальный offset проверки: %s\n' "$next_offset"

cat > "$LAB/soap.xml" <<'XML'
<soap:Envelope xmlns:soap="http://schemas.xmlsoap.org/soap/envelope/">
  <soap:Body>Проверка IBM MQ → Kafka &amp; Avro</soap:Body>
</soap:Envelope>
XML

export MQ_HOST=127.0.0.1 MQ_PORT=39754 MQ_QUEUE_MANAGER=QM1
export MQ_CHANNEL=DEV.APP.SVRCONN MQ_USER=app
export MQ_QUEUE=DEV.QUEUE.1 MQ_REPLY_QUEUE=DEV.QUEUE.2
mq_jar="$PWD/connector-artifacts/kafka-connect-mq-source-3.1.0-jar-with-dependencies.jar"
mkdir -p "$LAB/classes"
javac -cp "$mq_jar" -d "$LAB/classes" examples/ibm-mq-avro/SendSoap.java
sent_id=$(java -cp "$LAB/classes:$mq_jar" ru.petrovov.iib_camel.connect.mq.SendSoap "$LAB/soap.xml")
printf 'Отправлено: %s\n' "$sent_id"
```

Ожидается строка `ID:` с 48 hex-символами. Используйте тот же терминал, чтобы `sent_id` был доступен в проверке.

## 5. Прочитать Avro и сверить значения

Consumer читает одну запись из партиции `0` с сохранённого offset. `awk` сохраняет строку JSON из вывода CLI.
На время проверки используйте один отправитель и один тестовый коннектор для этого топика.

```bash
docker compose -f "$LAB/compose.yaml" exec -T registry kafka-avro-console-consumer \
  --bootstrap-server kafka:9092 --topic bridge.from.ibm-mq.avro --partition 0 --offset "$next_offset" \
  --max-messages 1 --timeout-ms 20000 --formatter-property schema.registry.url=http://registry:8081 |
  awk '/^\{/' > "$LAB/record.json"

jq . "$LAB/record.json"
jq -s -e --arg id "$sent_id" --arg reply "$MQ_REPLY_QUEUE" --rawfile soap "$LAB/soap.xml" '
  length == 1 and (.[0] |
    (.headers | map({key: .name, value: .value}) | from_entries) as $h
    | (.id | ascii_downcase) == ($id | ascii_downcase)
      and ((.headers | length) == 4)
      and $h.MsgId == ($id | sub("^ID:"; "") | ascii_downcase)
      and $h.CorrelId == "000102030405060708090a0b0c0d0e0f1011121314151617"
      and $h.ReplyToQ == $reply
      and $h.CodedCharSetId == "1208"
      and .payload == $soap)
' "$LAB/record.json"
```

Ожидается `true`. Сверка проверяет четыре заголовка и весь XML, включая Unicode и завершающий перевод строки.
После фиксации чтения повторите `DISPLAY QLOCAL(DEV.QUEUE.1) CURDEPTH` из шага 2. Ожидается `CURDEPTH(0)`.

## Диагностика и завершение

| Симптом                                         | Что проверить                                                                                                                                                              |
|-------------------------------------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| IBM MQ сообщает `2035 MQRC_NOT_AUTHORIZED`      | Пользователь `app`, пароль, канал `DEV.APP.SVRCONN`, режим MQCSP и права на очередь.                                                                                       |
| Worker недоступен или задача в `FAILED`         | `docker compose -f "$LAB/compose.yaml" logs --tail=100 worker` и `tasks[].trace` в ответе REST.                                                                            |
| Builder сообщает об отсутствующем свойстве MQMD | Проверьте `mq.message.mqmd.read=true` в Jikkou-шаблоне и что реально запущен свежий образ.                                                                                 |
| Сообщение обработано, но `jq` вывел `false`     | Посмотрите `record.json`, JMS ID отправителя и статус задачи. Для незнакомого JMS-отправителя проверьте, где он указывает `ReplyToQ` и CCSID, особенно при наличии MQRFH2. |

Удалите временные контейнеры и их тестовые данные по завершении прогона.

```bash
docker compose -f "$LAB/compose.yaml" down -v
unset MQ_PASSWORD
```
