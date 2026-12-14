# iib-camel

<p align="center">
  <img src="docs/assets/iib-camel-hamster.png" alt="Хомячок с хохолком сидит на кучке арахиса" width="160">
</p>

Инструменты для поэтапного переноса интеграций с **IBM Integration Bus / App Connect Enterprise**
на Java, Spring Boot и Apache Camel. Конвертер помогает разобрать существующие потоки и подготовить
артефакты миграции. Приложения для исполнения интеграций собираются отдельно.

[English](README.md)

## Оглавление

- [Возможности](#возможности)
- [Быстрый старт](#быстрый-старт)
- [Карта проекта](#карта-проекта)
- [Документация](#документация)
- [Лицензия](#лицензия)

## Возможности

| Команда | Что делает |
| --- | --- |
| `analyze` | Строит диаграммы и отчёты по `.msgflow`, `.subflow` и `.esql`. Режим `--inventory` составляет карту очередей, топиков и связей. |
| `convert` | Генерирует Camel XML, Java-обработчики для поддерживаемых конструкций и отчёт с ограничениями. |
| `esql-mapstruct` | Принимает ESQL и две XSD, генерирует входные и выходные JAXB DTO и исходник `@Mapper`. `--split-flow` выносит выходы, заголовки и вызовы в отдельный `flow-report.md`. |

Это инструмент миграции, а не замена IIB/ACE. Поддерживается [ограниченный профиль ESQL/XMLNSC](converter/docs/esql-mapstruct-profile.ru.md).
Сгенерированный код не загружается в runtime автоматически. Поведение нужно сверять с исходным потоком перед переносом.

## Быстрый старт

Команда на JDK 25 собирает только конвертер, без обоих runtime-модулей.

Из корня проекта, **Maven 3.9+ и JDK 25**:

```sh
mvn -B -f converter/pom.xml package
java -jar converter/cli/target/converter.jar analyze --inventory \
  --input converter/examples/analyze/inventory --output target/inventory
```

Пример генерации MapStruct-маппера из ESQL и двух XSD:

```sh
fixtures=converter/cli/src/test/resources/esql/mapping/soap
java -jar converter/cli/target/converter.jar esql-mapstruct \
  --input "$fixtures/map.esql" \
  --source-xsd "$fixtures/source.xsd" --target-xsd "$fixtures/target.xsd" \
  --output target/esql-generated
```

[Руководство по генерации и сборке маппера](converter/docs/esql-mapstruct-profile.ru.md) ·
[Примеры анализа](converter/examples/analyze/README.ru.md)

## Карта проекта

| Каталог | Назначение |
| --- | --- |
| [converter/](converter/README.ru.md) | Отдельная сборка конвертера: разбор ESQL в `core`, генерация JAXB DTO в `xsd-tool`, командная строка в `cli`. |
| [runtime](runtime/README.ru.md) | Самостоятельный Spring Boot + Camel runtime на JDK 21. |
| [runtime-lite](runtime-lite/README.ru.md) | Более компактный runtime без Camel: JMS-вход, Java-обработчики и PostgreSQL inbox/outbox с выходами JMS и Kafka. JDK 21. |
| [compatibility-tests](compatibility-tests/README.ru.md) | Проверки поведения свежесгенерированных артефактов. JDK 25. |
| [kafka-connect-bridge](kafka-connect-bridge/README.md), [gravitee-lab](gravitee-lab/README.md) и [deploy](deploy/README.ru.md) | Отдельные стенды и инструкции по развёртыванию. |

## Документация

- [Профиль пилотной миграции](docs/pilot-profile.ru.md)
- [Ход реализации и ограничения](docs/implementation-progress.ru.md)
- [Стратегия тестирования](docs/test-strategy.ru.md) и [GitHub Actions](.github/workflows/maven.yml)

## Лицензия

[Apache License 2.0](LICENSE) · [NOTICE](NOTICE)
