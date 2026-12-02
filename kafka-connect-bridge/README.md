# Интеграция PostgreSQL, IBM MQ, Kafka и Artemis через Kafka Connect

Проект переносит сообщения между PostgreSQL, IBM MQ, Apache ActiveMQ Artemis и Apache Kafka. Он подходит, например, для
публикации новых строк PostgreSQL в топик, доставки сообщений Kafka в очередь или передачи сообщения из одной внешней
системы в другую через Kafka. Для маршрута достаточно выбрать source, целевой топик и sink. Конфигурация хранится в Git
в формате Jikkou.

**Быстрый старт.** Если доступен только PostgreSQL, подготовьте две таблицы, соберите образ, разверните worker, создайте
топики и примените `jikkou apply -f connectors/postgres`. Затем
выполните [проверку двух направлений](#проверка-на-сообщениях). IBM MQ и Artemis можно подключить позднее. Все команды
ниже, кроме явно отмеченных, выполняются из каталога `kafka-connect-bridge`.

## Как движется сообщение

```mermaid
flowchart LR
    PG1[PostgreSQL · bridge.outbox] --> PS[JDBC source] --> FP[(bridge.from.postgres)]
    MQ1[IBM MQ · BRIDGE.IN] --> MS[MQ source] --> FM[(bridge.from.ibm-mq)]
    AR1[Artemis · bridge.in] --> AS[Artemis source] --> FA[(bridge.from.artemis)]
    TP[(bridge.to.postgres)] --> PK[JDBC sink] --> PG2[PostgreSQL · bridge.inbox]
    TM[(bridge.to.ibm-mq)] --> MK[MQ sink] --> MQ2[IBM MQ · BRIDGE.OUT]
    TA[(bridge.to.artemis)] --> AK[Artemis sink] --> AR2[Artemis · bridge.out]
```

`source` читает внешнюю систему и публикует запись в Kafka. `sink` читает Kafka как consumer и доставляет запись
получателю. Приложение может подписаться на любой `bridge.from.*` или отправить сообщение в соответствующий
`bridge.to.*`. Чтобы соединить две внешние системы, укажите в `topics` у sink топик нужного source. Ниже
есть [пример PostgreSQL → Artemis](#маршрут-postgresql--kafka--artemis).

В шести основных маршрутах значение Kafka — строка UTF-8. Подходит обычный текст, а также JSON или XML, переданные
строкой. Можно передавать пустую строку. Сообщения Kafka с `null` (tombstones) требуют отдельной обработки. Формат не
требует Schema Registry. Контракт покрывает тело сообщения. Перенос произвольных JMS-свойств, MQMD, корреляционных
идентификаторов и двоичных тел требует отдельного маппинга. Для Kafka → Kafka в комплекте есть отдельный двоичный
маршрут.

**Управление.** Kubernetes запускает процессы Kafka Connect в distributed mode. Jikkou обращается к Kafka Admin API для
топиков и к Connect REST API для коннекторов. Файлы `kind: KafkaConnector` применяет Jikkou. Процессы worker
распределяют задачи между собой, а настройки, позиции source и статусы записывают в Kafka. Позиции sink хранятся как
offsets consumer group. Благодаря этому pod можно заменить без локального диска. Все конфигурации стартуют с
`tasksMax: 1`.

## Из чего состоит проект

| Путь                          | Назначение                                                                                                                            |
|-------------------------------|---------------------------------------------------------------------------------------------------------------------------------------|
| `Dockerfile`, `image/`        | Образ worker на `apache/kafka:4.2.2`. Скрипты скачивают версии плагинов, проверяют SHA-256 и размещают плагины в отдельных каталогах. |
| `connectors/postgres/`        | Jikkou source и sink для JDBC, SQL-схема outbox/inbox.                                                                                |
| `connectors/ibm-mq/`          | Jikkou source и sink IBM Event Streams для двух очередей IBM MQ.                                                                      |
| `connectors/artemis/`         | Jikkou source и sink Apache Camel Kafka Connector для JMS поверх Artemis CORE.                                                        |
| `optional/kafka/`             | Jikkou-конфигурация MirrorSourceConnector для второго Kafka-кластера. Включается отдельно.                                            |
| `topics/routes.tpl`           | Шаблон Jikkou для шести прикладных топиков, по одной партиции на топик.                                                               |
| `jikkou/`                     | Выделенный контекст CLI `bridge` и подключения к Kafka и Connect REST.                                                                |
| `k8s/base/`                   | Namespace, Deployment, Service, NetworkPolicy и генерируемая из `worker.properties` и параметров ConfigMap.                           |
| `k8s/overlays/k3s-single/`    | Профиль для лаборатории с одним worker и одним Kafka-брокером.                                                                        |
| `k8s/credentials.env.example` | Образец переменных окружения для Secret.                                                                                              |

## Настройки коннекторов

| Ресурсы Jikkou                     | Основные параметры                                                                                                                                                                                                                                | Что получит потребитель                                                                                                           |
|------------------------------------|---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|-----------------------------------------------------------------------------------------------------------------------------------|
| `postgres-source`, `postgres-sink` | JDBC 10.9.6. Source выполняет `SELECT id, payload FROM bridge.outbox`, отслеживает `id` в режиме `incrementing` и извлекает `payload` через `ExtractField`. Sink оборачивает строку в поле через `HoistField` и делает `upsert` в `bridge.inbox`. | В Kafka поступает только `payload`. В PostgreSQL сохраняются текст, имя исходного топика, партиция и offset.                      |
| `ibm-mq-source`, `ibm-mq-sink`     | IBM MQ source 3.1.0, sink 3.1.1. Параметры `mq.queue.manager`, `mq.connection.name.list`, `mq.channel.name` задают соединение, `mq.queue` — очередь. У source целевой топик задан в `topic`, у sink подписка в `topics`.                          | Входной JMS `TextMessage` преобразуется в строку Kafka. В обратную сторону стандартный builder формирует JMS-сообщение из строки. |
| `artemis-source`, `artemis-sink`   | Camel Kafka Connector 4.22.0. Для каждого направления `brokerURL` указывает CORE endpoint, `destinationName` — очередь, `camel.component.jms.*` — учётные данные.                                                                                 | `TextMessage` из входной очереди становится строкой Kafka. Строка из Kafka приходит в выходную очередь как `TextMessage`.         |
| `upstream-kafka-source`            | MirrorMaker 2 из Kafka 4.2.2. Фильтр `topics` выбирает `bridge.export`, а `ByteArrayConverter` обрабатывает ключ, значение и заголовки.                                                                                                           | В целевом кластере появляется `upstream.bridge.export`.                                                                           |

Значения `${env:...}` в YAML разрешает `EnvVarConfigProvider` внутри worker. По этой причине секреты передают процессам
Connect, включая все реплики. Оператору Jikkou нужны права управления Kafka и Connect. Для изменения очереди или
подключения отредактируйте Secret, для изменения маршрута — манифест коннектора.

## 1. Подготовить внешние системы

Манифесты развёртывают слой Kafka Connect. Kafka-брокеры, база, queue manager и Artemis предоставляются отдельно. Для
одного маршрута достаточно основного Kafka-кластера и соответствующей внешней системы. На машине оператора нужны
`kubectl` с Kustomize, Docker с BuildKit и Jikkou CLI 1.1.0. Для примеров проверки используются Kafka CLI из
дистрибутива Kafka, `psql`, `curl` и `jq`.

- **Kafka.** Все pod worker должны разрешать DNS-имена и достигать адресов из `advertised.listeners`. Worker нужны права
  на consumer groups, прикладные топики и создание/чтение/запись трёх внутренних compacted-топиков
  `connect-bridge.configs`, `connect-bridge.offsets`, `connect-bridge.status`. При подготовке внутренних топиков
  администратором создайте `configs` с одной партицией. Jikkou нужны права на описание, создание и изменение прикладных
  топиков.
- **PostgreSQL 14+.** Выполните SQL от имени владельца схемы. Роли worker нужны `CONNECT` на базу, `USAGE` на схему
  `bridge`, `SELECT` на `bridge.outbox`, а также `SELECT, INSERT, UPDATE` на `bridge.inbox`. Приложению-писателю нужны
  права на вставку в outbox.
- **IBM MQ.** Подготовьте queue manager, TCP listener, клиентский канал `SVRCONN` и две разные локальные очереди,
  например `BRIDGE.IN` и `BRIDGE.OUT`. Разрешите пользователю подключение, чтение из входной очереди и запись в
  выходную, включая необходимые права `INQ`. Настройте CHLAUTH/CONNAUTH для этой учётной записи. Пример имени
  соединения — `ibm-mq(1414)`.
- **Artemis.** Подготовьте CORE acceptor, пользователя и две очереди типа anycast, например `bridge.in` и `bridge.out`.
  Дайте пользователю права `consume` для первой и `send` для второй. Пример endpoint — `tcp://artemis:61616`. Создайте
  очереди заранее, если автоматическое создание у брокера выключено.

```sh
psql "$PG_ADMIN_DSN" -v ON_ERROR_STOP=1 -f connectors/postgres/schema.sql
```

`PG_ADMIN_DSN` — строка подключения `psql` к нужной базе. У worker своя строка в формате
`jdbc:postgresql://host:5432/database`.

## 2. Собрать и доставить образ

```sh
docker build -f Dockerfile -t connect-bridge:1.0.0 ..
```

Контекст сборки — родительский каталог. `Dockerfile.dockerignore` пропускает скрипты установки, корневые `LICENSE` и
`NOTICE`. Для загрузки зависимостей требуется доступ к Confluent Hub, GitHub Releases и Maven Central. Для JDBC
действуют условия Confluent Community
License. [Документация JDBC](https://docs.confluent.io/kafka-connectors/jdbc/current/index.html)

Если к репозиториям плагинов есть доступ с машины сборки, их можно скачать и проверить там, затем передать BuildKit
готовый каталог. Скриптам нужны `curl`, `tar`, `unzip` и `sha256sum`.

```sh
plugin_stage=$(mktemp -d)
sh image/postgres/install.sh "$plugin_stage/plugins"
sh image/jms/install.sh "$plugin_stage/plugins"
docker build --build-context "plugins=$plugin_stage" -f Dockerfile -t connect-bridge:1.0.0 ..
```

**Kubernetes с registry.** Присвойте образу тег своего registry, отправьте его туда и укажите это имя в
`k8s/base/deployment.yaml` либо через `images` в своём Kustomize overlay. Образ должен соответствовать архитектуре
узлов. Для закрытого registry настройте `imagePullSecrets` по правилам кластера.

**Одноузловой K3s.** Можно обойтись локальным импортом. Выполните
`docker save -o connect-bridge.tar connect-bridge:1.0.0`, перенесите архив на узел и выполните там
`sudo k3s ctr images import connect-bridge.tar`. На нескольких узлах образ должен быть доступен каждому узлу, где может
запуститься worker. [Импорт образов в K3s](https://docs.k3s.io/add-ons/import-images)

## 3. Развернуть worker

| Профиль           | Путь                      | Реплики worker | Реплики служебных топиков | Требование к Kafka        |
|-------------------|---------------------------|---------------:|--------------------------:|---------------------------|
| Kubernetes / K3s  | `k8s/base`                |              2 |                         3 | Минимум три брокера       |
| Одноузловой стенд | `k8s/overlays/k3s-single` |              1 |                         1 | Достаточно одного брокера |

Фактор репликации выбирают по числу **Kafka-брокеров**. Один узел K3s может работать с внешней многоброкерной Kafka.
Параметр `KAFKA_BOOTSTRAP_SERVERS` в `k8s/base/kustomization.yaml` по умолчанию равен `kafka:9092`. Замените его на
bootstrap-адрес, доступный из pod. Образец использует Kafka PLAINTEXT и Connect REST по HTTP внутри кластера. Для
защищённого listener задайте параметры TLS/SASL для worker и его клиентов `producer.*`, `consumer.*`, `admin.*`,
смонтируйте сертификаты и отдельно настройте клиент
Jikkou. [Настройки Kafka Connect](https://kafka.apache.org/42/configuration/kafka-connect-configs/)

Заполните копию `k8s/credentials.env.example` вне репозитория. Достаточно переменных нужных коннекторов. Например, для
PostgreSQL нужны `PG_JDBC_URL`, `PG_USER`, `PG_PASSWORD`. Адреса `localhost` в этом файле указывают на сам pod. В
примере `CREDENTIALS_FILE` должен содержать путь к заполненному файлу.

```sh
PROFILE=k8s/overlays/k3s-single      # для многоброкерной Kafka используйте k8s/base
kubectl apply -f k8s/base/namespace.yaml
kubectl -n connect-bridge create secret generic connect-credentials \
  --from-env-file="$CREDENTIALS_FILE" --dry-run=client -o yaml | kubectl apply -f -
kubectl kustomize "$PROFILE"
kubectl apply -k "$PROFILE"
kubectl -n connect-bridge rollout status deployment/connect-worker --timeout=5m
kubectl -n connect-bridge port-forward svc/connect-worker 8083:8083
```

Оставьте `port-forward` в отдельном терминале. Service имеет тип `ClusterIP`. При поддержке NetworkPolicy сетевым
плагином к REST-порту внутри кластера допускаются worker и pod с меткой `app.kubernetes.io/name=jikkou` в том же
namespace. REST позволяет управлять всеми коннекторами, поэтому доступ к нему предоставляют операторам.

## 4. Применить ресурсы Jikkou

Откройте второй терминал в каталоге проекта. `BRIDGE_KAFKA_BOOTSTRAP` — адрес Kafka **со стороны Jikkou**. Укажите
доступный listener со всеми доступными клиенту advertised-адресами. Проброс порта Connect открывает только REST. Если
Kafka использует внутренние имена, запускайте Jikkou на машине или в pod с доступом к Kafka. У pod Jikkou используйте
URL `http://connect-worker.connect-bridge.svc:8083`.

```sh
export JIKKOUCONFIG="$PWD/jikkou/context.json"
export BRIDGE_CONNECT_URL=http://127.0.0.1:8083
export BRIDGE_KAFKA_BOOTSTRAP=localhost:9092
jikkou config current-context
curl -fsS "$BRIDGE_CONNECT_URL/health"
curl -fsS "$BRIDGE_CONNECT_URL/connector-plugins" | jq -r '.[] | [.class, .version] | @tsv'
```

Сначала создайте топики. Для одноузлового стенда используйте следующие значения. Для базового профиля опустите оба `-v`
во всех трёх командах, чтобы получить `replicas=3` и `min.insync.replicas=2`.

```sh
jikkou validate -f topics/routes.tpl -v replicas=1 -v minIsr=1
jikkou diff     -f topics/routes.tpl -v replicas=1 -v minIsr=1
jikkou apply    -f topics/routes.tpl -v replicas=1 -v minIsr=1
```

Затем включите нужную пару коннекторов. В примере ниже подключается PostgreSQL. Для остальных пар используйте
`connectors/ibm-mq` или `connectors/artemis`. Когда подготовлены все три системы, `-f connectors` применяет сразу шесть
ресурсов. Один файл, например `-f connectors/postgres/source.yaml`, включает одно направление. Jikkou `validate`
проверяет определения ресурсов. Подключение к брокеру или БД проверяют запущенные задачи.

```sh
jikkou validate -f connectors/postgres
jikkou diff     -f connectors/postgres
jikkou apply    -f connectors/postgres
curl -fsS "$BRIDGE_CONNECT_URL/connectors?expand=status" |
  jq 'to_entries[] | {name: .key, connector: .value.status.connector.state, tasks: [.value.status.tasks[].state]}'
```

Для пары PostgreSQL ожидаются `postgres-source` и `postgres-sink`, у каждого одна задача в состоянии
`RUNNING`. [Ресурс KafkaConnector в Jikkou](https://www.jikkou.io/docs/reference/providers/kafka-connect/resources/connector/)

## Проверка на сообщениях

**PostgreSQL → Kafka.** Откройте consumer на `bridge.from.postgres`. Здесь и ниже `KAFKA_BIN` указывает на каталог `bin`
дистрибутива Kafka. Для нового consumer без `--from-beginning` дождитесь его подключения, затем выполните `INSERT` во
втором терминале. `PG_DSN` — строка `psql` для пользователя приложения с нужными правами.

```sh
"$KAFKA_BIN/kafka-console-consumer.sh" --bootstrap-server "$BRIDGE_KAFKA_BOOTSTRAP" \
  --topic bridge.from.postgres
```

```sh
psql "$PG_DSN" -v ON_ERROR_STOP=1 \
  -c "INSERT INTO bridge.outbox(payload) VALUES ('проверка-из-postgres-001')"
```

В consumer появится строка `проверка-из-postgres-001`. Source по умолчанию опрашивает таблицу раз в секунду.

**Kafka → PostgreSQL.** Отправьте строку в другой топик и проверьте inbox после обработки.

```sh
printf '%s\n' 'проверка-в-postgres-001' | \
  "$KAFKA_BIN/kafka-console-producer.sh" --bootstrap-server "$BRIDGE_KAFKA_BOOTSTRAP" \
    --topic bridge.to.postgres
psql "$PG_DSN" -c "SELECT kafka_topic, kafka_partition, kafka_offset, payload
                     FROM bridge.inbox WHERE payload = 'проверка-в-postgres-001'"
```

В результате будут `bridge.to.postgres`, номер партиции, offset и исходный текст. При повторной отправке из producer
появится новая запись с другим offset.

**Очереди.** Для проверки источника IBM MQ или Artemis запустите тот же console consumer на `bridge.from.ibm-mq` или
`bridge.from.artemis`. JMS-клиентом отправьте `TextMessage` с уникальным маркером во входную очередь соответствующего
брокера и сверьте тело в Kafka. Для обратной проверки используйте console producer с `--topic bridge.to.ibm-mq` или
`--topic bridge.to.artemis`. Через browse выходной очереди или тестовый JMS consumer проверьте значение. Имена очередей
берутся из Secret.

## Маршрут PostgreSQL → Kafka → Artemis

Пусть `postgres-source` уже публикует строки в `bridge.from.postgres`. Создайте второй экземпляр Artemis sink с
собственным именем и подпиской на этот топик. Так сохраняется обычный вход Artemis через `bridge.to.artemis`. Для
чистого примера используйте тестовую выходную очередь. При первом запуске новая consumer group может прочитать
накопленную историю топика.

```sh
route_dir=$(mktemp -d)
sed -e 's/name: artemis-sink$/name: postgres-to-artemis/' \
    -e 's/topics: bridge.to.artemis$/topics: bridge.from.postgres/' \
    connectors/artemis/sink.yaml > "$route_dir/postgres-to-artemis.yaml"
jikkou diff  -f "$route_dir/postgres-to-artemis.yaml"
jikkou apply -f "$route_dir/postgres-to-artemis.yaml"
curl -fsS "$BRIDGE_CONNECT_URL/connectors/postgres-to-artemis/status" | jq .
```

После перехода задачи в `RUNNING` вставьте в `bridge.outbox` строку с новым маркером. Она появится сначала в
`bridge.from.postgres`, затем в `ARTEMIS_SINK_QUEUE` как `TextMessage`. Для IBM MQ → PostgreSQL аналогично укажите
`bridge.from.ibm-mq` в `topics` отдельного JDBC sink. Сохраняйте различные входную и выходную очереди, если обе стороны
подключены к одному брокеру.

## Репликация из второго Kafka-кластера

Этот профиль нужен, когда upstream и основной Kafka — разные кластеры. Создайте `bridge.export` в upstream, задайте его
bootstrap-адрес в `UPSTREAM_KAFKA_BOOTSTRAP_SERVERS` в Secret и перезапустите worker после обновления Secret. Worker
должен достигать брокеров обоих кластеров и иметь права читать источник, создавать и заполнять целевой топик.
Подключение `target.cluster.bootstrap.servers` указывает на тот же кластер, куда пишет source producer worker.

```sh
jikkou diff  -f optional/kafka/mirror-source.yaml
jikkou apply -f optional/kafka/mirror-source.yaml
curl -fsS "$BRIDGE_CONNECT_URL/connectors/upstream-kafka-source/status" | jq .
```

Отправьте запись в `bridge.export` на upstream и прочитайте её из `upstream.bridge.export` в основном кластере.
Например, на чистом стенде со значением `UPSTREAM_BOOTSTRAP`, доступным машине оператора, проверка выглядит так.

```sh
printf '%s\n' 'id-1,проверка-репликации' | \
  "$KAFKA_BIN/kafka-console-producer.sh" --bootstrap-server "$UPSTREAM_BOOTSTRAP" \
    --topic bridge.export --reader-property parse.key=true --reader-property key.separator=,
"$KAFKA_BIN/kafka-console-consumer.sh" --bootstrap-server "$BRIDGE_KAFKA_BOOTSTRAP" \
  --topic upstream.bridge.export --from-beginning --max-messages 1 --formatter-property print.key=true
```

Ожидаются ключ `id-1` и строка `проверка-репликации`. Алиасы `upstream` и `downstream` используются политикой именования
и обнаружения циклов. При выборе собственных имён учитывайте первый сегмент имени топика. Синхронизация ACL, параметров
топиков и позиций consumer groups
выключена. [MirrorMaker в Apache Kafka](https://kafka.apache.org/42/configuration/mirrormaker-configs/)

## Доставка, сбои и повторный запуск

- **PostgreSQL source** читает новые строки по возрастающему `id`. SQL-триггер берёт транзакционную блокировку до
  выделения ID, чтобы более поздняя транзакция не опередила по commit запись с меньшим ID. Это сериализует запись в
  outbox, поэтому держите транзакции короткими. Используйте обычный `INSERT` с ID, назначенным БД. Изменения и удаления
  старых строк потребуют отдельного CDC-маршрута.
- **PostgreSQL sink** использует первичный ключ `(kafka_topic, kafka_partition, kafka_offset)`. При повторном чтении
  того же offset обновится существующая строка. Две публикации одного бизнес-события с разными offsets сохранятся
  отдельно. При пересоздании топика его offsets могут использоваться повторно, поэтому заранее согласуйте судьбу записей
  в inbox.
- **IBM MQ** допускает повтор после сбоя между доставкой и фиксацией позиции. Если повторы влияют на результат,
  передавайте идентификатор события в теле и обрабатывайте его идемпотентно на принимающей
  стороне. [IBM MQ source](https://github.com/ibm-messaging/kafka-connect-mq-source/tree/v3.1.0)
  и [IBM MQ sink](https://github.com/ibm-messaging/kafka-connect-mq-sink/tree/v3.1.1)
- **Artemis source** в этой конфигурации может подтвердить JMS-сообщение до завершения записи в Kafka. Аварийное
  завершение worker в этом интервале может привести к потере сообщения. На стороне sink после сбоя возможна повторная
  отправка в очередь. Учитывайте эти свойства при выборе маршрута для критичных
  данных. [Apache Camel Artemis source](https://camel.apache.org/camel-kamelets/4.22.x/jms-apache-artemis-source.html)
- **Перезапуск worker.** Сохраняйте `group.id`, имена коннекторов и служебные топики при обновлении образа. Смена имени
  коннектора создаёт новую область offsets. Для другого независимого кластера Connect выделите собственные `group.id` и
  внутренние топики. Изменение `CONNECT_STORAGE_RF` влияет на создание внутренних топиков. Для уже созданных топиков
  число реплик меняет администратор Kafka.

## Диагностика и изменения

| Наблюдение                                        | Что проверить                                                                                                                                                                                                               |
|---------------------------------------------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `ImagePullBackOff`, `CreateContainerConfigError`  | `kubectl -n connect-bridge describe pod <pod>` покажет недоступный образ, несовпадение имени Secret или отсутствующую ConfigMap.                                                                                            |
| Worker долго не готов, `/health` отвечает ошибкой | `kubectl -n connect-bridge logs deployment/connect-worker --tail=100`. Сверьте адреса Kafka из pod, ACL на служебные топики, фактор репликации и количество брокеров.                                                       |
| `connector` в `RUNNING`, данные не идут           | Прочитайте `tasks[].state` и `tasks[].trace` в `/connectors/<name>/status`. Для MirrorMaker пустой `tasks` возможен, когда не найден подходящий топик. Для sink проверьте `topics` и lag группы `connect-<имя коннектора>`. |
| REST сообщает, что класс коннектора не найден     | Сверьте `/connector-plugins` с таблицей выше. У всех pod одной группы должен быть один образ с полным набором плагинов.                                                                                                     |
| Задача в `FAILED`                                 | Сверьте URL, права на БД и очереди, наличие таблиц/топиков и тип тела. После исправления причины перезапустите упавшие задачи примером ниже.                                                                                |

```sh
curl -fsS "$BRIDGE_CONNECT_URL/connectors/postgres-sink/status" | jq .
curl -fsS -X POST "$BRIDGE_CONNECT_URL/connectors/postgres-sink/restart?includeTasks=true&onlyFailed=true"
```

После изменения YAML выполните `jikkou diff`, затем `jikkou apply` для изменённого файла. Для плановой остановки укажите
`spec.state: STOPPED` и примените ресурс. Для возобновления верните `RUNNING`. После ротации Secret выполните
`kubectl -n connect-bridge rollout restart deployment/connect-worker`, дождитесь `rollout status` и заново проверьте
состояния задач. Изменение исходных файлов ConfigMap применяется через `kubectl apply -k "$PROFILE"`.

## Что проверено

| Сценарий                     | Результат проверки                                                                                                                                                                                                            |
|------------------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| Jikkou 1.1.0                 | Валидация семи коннекторов и шести топиков. На временном брокере Jikkou создал все шесть топиков.                                                                                                                             |
| PostgreSQL ↔ Kafka           | Проверены оба направления с PostgreSQL 18 и Connect 4.2.2. При повторном чтении того же Kafka offset sink обновил существующую строку inbox. При двух конкурентных вставках идентификаторы outbox сохранили порядок фиксации. |
| Artemis ↔ Kafka              | Проверены оба направления с авторизацией на Artemis 2.53.0, включая кириллицу в теле `TextMessage`.                                                                                                                           |
| PostgreSQL → Kafka → Artemis | Jikkou применил `postgres-source` и `postgres-to-artemis`. После вставки строки с Unicode в outbox из целевой очереди прочитано JMS-сообщение с тем же текстом.                                                               |
| Kafka → Kafka                | Проверена передача ключа и UTF-8 значения между двумя Kafka-брокерами 4.2.2 через `upstream.bridge.export`.                                                                                                                   |
| IBM MQ                       | Worker обнаружил классы source и sink. Имена и значения параметров примера проверены через Kafka Connect ConfigDef. Передача через реальный queue manager остаётся приёмочной проверкой на вашем стенде.                      |
| Kubernetes / K3s             | Оба варианта манифестов отрендерены командой `kubectl kustomize`. Сверены число реплик, ссылки на ConfigMap, селекторы и параметры служебных топиков. Сквозные проверки выше выполнены в Docker.                              |
