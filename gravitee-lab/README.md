# Практикум по Gravitee API Management

Вы опубликуете условия доступа к небольшому HTTP API и увидите, как Gateway применяет собственную Java-политику. Сервис
возвращает JSON, а Gateway на обратном пути добавляет `X-Lab-Policy`. Чтобы увидеть, где проходит граница
ответственности между сервисом, владельцем API и платформой, начните
с [философии API Management и схемы Gravitee](docs/concepts.ru.md).

## Запуск

Понадобятся Docker с Compose v2 или новее, Maven 3.9, JDK 21 или 25, Bash, `curl` и `jq`. Команда `mvn -version`
показывает используемый JDK. Для ориентира, стенд проверен на Docker Desktop с 8 ГБ памяти. При первом запуске Maven
загружает зависимости, а Docker — образы Gravitee APIM 4.10.29, MongoDB, Elasticsearch и Nginx.

Начните в корне репозитория.

```sh
cd gravitee-lab
mvn -f policy/pom.xml clean verify
docker compose up -d --build
./demo/deploy.sh
./demo/smoke.sh
```

Сборка создаёт `policy/target/lab-response-header.zip`. Compose с помощью [Dockerfile](Dockerfile) собирает из
официальных образов локальные образы Gateway и Management API. Оба образа содержат архив плагина в каталоге `plugins`.
Затем `deploy.sh` ждёт готовности Management API, импортирует [определение v4 HTTP Proxy](demo/api.json) с
опубликованным Keyless-планом и запускает API. Сценарий можно вызвать повторно после экспериментов в Console. Уже
развёрнутое определение с тем же идентификатором сохранит ваши настройки.

| Что открыть          | Адрес                                                                                  | Для чего                                           |
|----------------------|----------------------------------------------------------------------------------------|----------------------------------------------------|
| Демонстрационный API | <http://localhost:18082/lab/hello>                                                     | Вызов от лица приложения                           |
| Console              | <http://localhost:18084>                                                               | Управление API, планами, политиками и аналитикой   |
| Developer Portal     | <http://localhost:18085>                                                               | Каталог и документация для потребителя             |
| Management API       | <http://localhost:18083/management/v2/organizations/DEFAULT/environments/DEFAULT/apis> | Интерфейс автоматизации, который использует скрипт |

Для Console используйте локальную учётную запись `admin` с паролем `admin`. Стенд привязан к loopback. Nginx, MongoDB и
Elasticsearch доступны только внутри сети Compose. После импорта API виден владельцу в Console, доступен по URL Gateway
и имеет видимость `PRIVATE`. Каталог Portal пополняется при отдельной публикации API владельцем.

## Два вызова одного сервиса

Сравните заголовки двух ответов из каталога `gravitee-lab`.

```sh
docker compose exec -T upstream wget -S -O - http://127.0.0.1:8080/hello
curl -i http://localhost:18082/lab/hello
```

В обоих ответах статус `200` и тело `{"message":"hello from upstream"}`. Gateway добавляет в ответ заголовок
`X-Lab-Policy`.

```http
X-Lab-Policy: hello-gravitee
```

В первом случае запрос начинается внутри контейнера Nginx. Во втором Gateway принимает внешний `/lab/hello`, выбирает
план и вызывает внутренний `/hello`. При возврате ответа срабатывает шаг flow `Hello response`. Теперь вызовите
`curl -i http://localhost:18082/lab/unknown`. Nginx вернёт `404`, а заголовок политики будет отсутствовать. Для шага
выбран точный путь `/hello` и метод `GET`.

## Изменение политики через Console

1. Откройте **APIs → Gravitee Lab HTTP Proxy → Policies**. Выберите flow **Hello response**. В секции **Response phase**
   наведите курсор на шаг **Lab response header** и выберите **⋮ → Edit**.
2. Измените **Header value** на `lesson-two`. Нажмите **Save** в редакторе шага, затем **Save** в редакторе flow. Когда
   появится **Out Of Sync**, нажмите **Deploy API**, затем **Deploy**.
3. Выполните `LAB_POLICY_VALUE=lesson-two ./demo/smoke.sh`. Скрипт дождётся синхронизации, проверит JSON, HTTP 200 и
   новое значение заголовка. Повторите прямой вызов Nginx и сравните ответы.
4. Посмотрите **Consumers → Plans** и **API Traffic**. Первый экран показывает опубликованный план Keyless, второй —
   накопленные метрики API. Для возврата к исходному примеру задайте `hello-gravitee`, сохраните и разверните изменение.

Изменение поля в Console обновляет конфигурацию экземпляра политики. Если изменить
сам [Java-код](policy/src/main/java/ru/petrovov/iib_camel/gravitee/LabResponseHeaderPolicy.java), пересоберите архив и
образы с новой версией плагина.

```sh
mvn -f policy/pom.xml clean verify
docker compose up -d --build gateway management-api
./demo/deploy.sh
./demo/smoke.sh
```

Устройство дескриптора, схемы настроек и Java-классов разобрано в [описании плагина](policy/README.md).

## Остановка и диагностика

`docker compose down` останавливает стенд. Именованные тома сохраняют API, изменения из Console и аналитику для
следующего `docker compose up -d`. Для намеренного сброса всего учебного состояния используйте `docker compose down -v`,
затем повторите запуск и импорт.

| Симптом                                                     | Что проверить                                                                                                                                                                                                 |
|-------------------------------------------------------------|---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| Сборка образа сообщает, что ZIP отсутствует                 | Выполните команду сборки из раздела «Запуск». Compose ожидает готовый файл `policy/target/lab-response-header.zip`.                                                                                           |
| Контейнеры запустились, а Console или импорт ещё недоступны | `docker compose ps -a` и `docker compose logs --tail=80 management-api elasticsearch mongodb` покажут состояние сервисов.                                                                                     |
| API вернул 404 или заголовок отличается                     | Проверьте путь, состояние API и последнее развёртывание в Console. Посмотрите `docker compose logs --tail=80 gateway`. После изменения **Header value** передайте такое же значение через `LAB_POLICY_VALUE`. |

Для сопоставления с полной установкой
доступны [официальный Compose для версии 4.10.29](https://github.com/gravitee-io/gravitee-api-management/blob/4.10.29/docker/quick-setup/mongodb/docker-compose.yml)
и [руководство по установке Gravitee](https://documentation.gravitee.io/apim/4.10/self-hosted-installation-guides/docker/docker-compose).
