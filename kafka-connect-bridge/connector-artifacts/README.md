# Артефакты коннекторов

Каталог хранит локальные дистрибутивы для сборки образа Kafka Connect. Git хранит эту опись и список закреплённых версий
с контрольными суммами в `image/connector-artifacts.lock`.

| Файл                                                                    | Назначение                                                                       |
|-------------------------------------------------------------------------|----------------------------------------------------------------------------------|
| `kafka-connect-mq-source-3.1.0-jar-with-dependencies.jar`               | IBM MQ Source читает сообщения из IBM MQ и публикует в Kafka.                    |
| `kafka-connect-mq-sink-3.1.1-jar-with-dependencies.jar`                 | IBM MQ Sink отправляет сообщения из Kafka в IBM MQ.                              |
| `camel-jms-apache-artemis-source-kafka-connector-4.22.0-package.tar.gz` | Apache Camel JMS Artemis Source читает сообщения из Artemis и публикует в Kafka. |
| `camel-jms-apache-artemis-sink-kafka-connector-4.22.0-package.tar.gz`   | Apache Camel JMS Artemis Sink отправляет сообщения из Kafka в Artemis.           |
| `confluentinc-kafka-connect-jdbc-10.9.6.zip`                            | JDBC-коннектор для обмена данными между базой данных и Kafka.                    |
| `confluentinc-kafka-connect-avro-converter-8.2.5.zip`                   | Avro-конвертер для Kafka Connect.                                                |

Архивы `tar.gz` и `zip` содержат JAR-файлы плагинов и их зависимости. При сборке каждый архив распаковывается в каталог
своего плагина. `mq-avro-builder-1.0.0.jar` создаёт сборка из исходников этого репозитория и кладёт рядом с оригинальным
JAR IBM MQ Source.

Выполните команду из каталога `kafka-connect-bridge`.

```sh
sh image/download-connectors.sh
```

Скрипт проверяет SHA-256 и загружает отсутствующие или повреждённые артефакты. Сборка образа читает дистрибутивы из
этого каталога. Для холодного кэша Maven или загрузки базовых Docker-образов может понадобиться сеть.
