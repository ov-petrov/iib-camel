# iib-camel

> [English version](README.md)

## Оглавление

- [Структура репозитория](#структура-репозитория)
- [Возможности конвертера](#возможности)
- [Архитектура конвертера и runtime](#архитектура)
- [Сборка](#сборка)
- [Примеры CLI](#примеры-cli)
- [Документация](#документация)
- [Лицензия](#лицензия)

## Структура репозитория

В репозитории собраны конвертер IIB/ACE, приложения для исполнения интеграций и отдельные стенды для Kafka Connect и API Management.

| Каталог | Что в нём находится |
|---|---|
| [converter/](converter/) | CLI на Java 25 для анализа IIB/ACE и конвертации поддерживаемых конструкций. Исходники находятся в `src/main`, тесты и синтетические входы — в `src/test`. |
| [runtime/](runtime/README.ru.md) | Самостоятельный Spring Boot и Apache Camel runtime на Java 21. Здесь находятся транспортные компоненты, доставка через PostgreSQL, модули интеграций и исполняемое приложение. |
| [runtime-lite/](runtime-lite/README.ru.md) | Spring Boot runtime на Java 21 с JMS-входом, Java-обработчиками и PostgreSQL inbox/outbox с выходами JMS и Kafka. [xsd-tool](runtime-lite/xsd-tool/README.ru.md) генерирует Java DTO и образцы XML из XSD. |
| [compatibility-tests/](compatibility-tests/README.ru.md) | Регрессионные проверки конвертера на Java 25. Модуль `legacy-runtime` запускает свежесгенерированные артефакты и проверяет их поведение. |
| [kafka-connect-bridge/](kafka-connect-bridge/README.md) | Маршруты Kafka Connect для PostgreSQL, IBM MQ, Artemis и Kafka. Здесь лежат конфигурации Jikkou, сборка worker и манифесты Kubernetes/K3s. |
| [gravitee-lab/](gravitee-lab/README.md) | Локальный практикум Gravitee API Management с демонстрационным HTTP API, собственной Java-политикой и проверочными сценариями. |
| [deploy/](deploy/README.ru.md) | Конфигурации Docker Compose для внешних брокеров Artemis и IBM MQ и инструкция по запуску пилота. |
| [examples/](examples/analyze/README.ru.md) | Демонстрационные входы IIB и команды для анализа потоков, подпотоков и инвентаризации очередей и топиков. |
| [docs/](docs/) | Требования, стратегия тестирования, руководства по миграции, проектные решения и ход реализации. |
| [.github/](.github/workflows/maven.yml) | GitHub Actions для Maven-проверок с раздельными заданиями по версиям Java. |

В локальном рабочем дереве также может быть `confluent-platform/`. Это стенд с Kafka, REST Proxy и Schema Registry
для проверки доступа к Kafka по HTTP. Команды запуска находятся в README этого каталога.

## Возможности

Команда `analyze` читает `.msgflow`, `.subflow` и `.esql`, создаёт диаграммы и отчёты по потокам, а при наличии ESQL — инвентарь модулей. Команда `convert` генерирует XML-маршруты Camel, Java-бины для поддерживаемого подмножества ESQL и отчёт о конвертации.

Подмножество ESQL ограничено: поддерживаются отдельные функции Compute `Main`, операции `SET`, условные ветви и выражения с явными преобразованиями типов. Неподдерживаемый или неполный ESQL отмечается в отчёте; сгенерированный бин останавливается до выполнения бизнес-операций. Для подмножеств XSD и JSON Schema генерируются модели; простые перемещения однотипных XMLNSC-полей из IBM `.map` генерируются как MapStruct-мапперы и runtime-процессоры. Это не полная поддержка ESQL, ULM или IBM Mapping. Команда `convert` по умолчанию включает строгую проверку готовности пакета. Подробности и ограничения приведены в документе [ход реализации](docs/implementation-progress.ru.md), [профиле пилота](docs/pilot-profile.ru.md) и [руководстве по развёртыванию](deploy/README.ru.md).

Это экспериментальный инструмент миграции, а не полный парсер IIB/ACE и не промышленный сервис миграции. Результаты нужно проверить относительно исходного приложения и целевой среды. Конвертер и runtime — независимые Maven-проекты с разными требованиями к JDK. Устаревший runtime сохранён только для compatibility-тестов.

## Архитектура

В репозитории находятся независимые проекты. Конвертер на Java 25 анализирует входы IIB/ACE и генерирует артефакты
для поддерживаемого подмножества. Полный runtime на Java 21 использует Spring Boot и Camel; отдельный `runtime-lite` на
Java 21 реализует JMS-вход, Java-обработчики и PostgreSQL outbox с JMS/Kafka-выходами без Camel. Ни один runtime не
загружает результат конвертера автоматически. Бизнес-поведение нужно проверить и реализовать в Java-модулях.

Корневой Maven reactor включает конвертер, runtime, runtime-lite и проект compatibility-тестов. У runtime также есть собственный
родительский POM и reactor в каталоге `runtime/`, который задаёт требования к Java 21 и управляет модулями.

| Модуль runtime | Ответственность |
|---|---|
| `runtime/runtime-core/` | Camel-транспорты, поддержка XML и конверты сообщений. |
| `runtime/runtime-delivery/` | Сервисы и хранение inbox/outbox в PostgreSQL. |
| `runtime/modules/example-module/` | Пример Java-обработчика и Camel XML-маршрута, который передаёт тело сообщения как байты. |
| `runtime/runtime-app/` | Исполняемое приложение Boot, связывающее библиотеки runtime и модули интеграций. |

```mermaid
flowchart TB
    subgraph converter_project["Конвертер · Java 25"]
        direction TB
        sources["Входы IIB / ACE"] --> cli["converter"]
        cli --> generated["Отчёты, Camel XML и Java"]
        legacy["compatibility-tests<br/>legacy-runtime"] -.-> cli
    end
    subgraph runtime_project["Runtime · Java 21"]
        direction TB
        app["runtime-app"]
        example["modules/example-module"]
        delivery["runtime-delivery"]
        core["runtime-core"]
        app -.-> example
        app -.-> delivery
        app -.-> core
        example -.-> delivery
        delivery -.-> core
    end
    subgraph runtime_lite_project["Runtime Lite · Java 21"]
        direction TB
        jms["JMS input"] --> processor["MessageProcessor"]
        processor --> outbox["PostgreSQL outbox"]
        publisher["MessagePublisher"] --> outbox
        outbox --> senders["JMS / Kafka"]
    end
```

Пунктирные стрелки показывают Maven-зависимости внутри полного runtime. Runtime Lite и конвертер собираются независимо;
автоматической передачи артефактов между ними нет. Описание полного runtime, настроек, доставки и запуска приведено
в [руководстве runtime](runtime/README.ru.md).

Runtime Lite имеет отдельное [краткое руководство](runtime-lite/README.ru.md), включая объявление обработчика,
конфигурацию, сборку и границы доставки.

## Сборка

Требуются Maven 3.9 или новее, JDK 25 для конвертера и compatibility-тестов, JDK 21 для runtime и runtime-lite.

Собрать конвертер и compatibility-тесты legacy runtime из корня репозитория:

```sh
mvn -B -f pom.xml -pl converter,compatibility-tests/legacy-runtime -am verify
```

Собрать самостоятельный runtime:

```sh
mvn -B -f runtime/pom.xml verify
```

Собрать JMS Runtime Lite независимо:

```sh
mvn -B -f runtime-lite/pom.xml verify
```

Сборка создаёт JAR конвертера `converter/target/converter.jar`. Требования к новому runtime, запуск, offline-режим, доставка через PostgreSQL и настройки транспортов описаны в [руководстве runtime](runtime/README.ru.md).

## Примеры CLI

Составить каталог очередей/топиков и карту связей по `.msgflow`/`.subflow`, сохранив ESQL как ссылки на обработчики:

```sh
java -jar converter/target/converter.jar analyze --inventory \
  --input examples/analyze/inventory --output output/inventory
```

Начальная страница — `system-overview.md`; рядом CSV, JSON и карточки потоков.
[Состав примера и ограничения анализа](examples/analyze/inventory/README.ru.md).

Проанализировать демонстрационные входы и создать отчёты Mermaid, AsciiDoc и Markdown:

```sh
java -jar converter/target/converter.jar analyze \
  --input examples/analyze/system \
  --output target/manual-analysis \
  --format all
```

Конвертировать тестовый корпус в XML-маршруты Camel и Java:

```sh
java -jar converter/target/converter.jar convert \
  --input converter/src/test/resources/corpus \
  --output target/converted
```

Результаты записываются в выбранный каталог. Перед использованием изучите отчёт и диагностику неподдерживаемых операций.

## Документация

- [Функциональные требования](docs/functional-requirements.ru.md)
- [Стратегия тестирования](docs/test-strategy.ru.md)
- [Ход реализации](docs/implementation-progress.ru.md)
- [Runtime Lite](runtime-lite/README.ru.md)
- [Ручная проверка анализа](examples/analyze/README.ru.md)

## Лицензия

Проект распространяется по [Apache License, Version 2.0](LICENSE). Информация об атрибуции приведена в [NOTICE](NOTICE).
