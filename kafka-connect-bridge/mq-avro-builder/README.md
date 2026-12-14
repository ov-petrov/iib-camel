# MQ Avro Builder

Модуль расширяет IBM MQ Source Connector. Коннектор читает сообщение из очереди и вызывает `SoapEnvelopeRecordBuilder`,
который возвращает значение Kafka Connect типа `Struct` и его схему. Jikkou заранее регистрирует Avro-схему.
AvroConverter находит её в Schema Registry и сериализует значение перед записью в Kafka.

Шаблон Jikkou задаёт `mq.message.body.jms=true` для чтения `TextMessage` и `mq.message.mqmd.read=true` для чтения MQMD.
Поле `id` содержит `JMSMessageID`, `payload` — исходный текст целиком. В `headers` попадают четыре пары `name`/`value`
для MQMD. `CorrelId` и `MsgId` представлены 48 hex-символами, `ReplyToQ` очищается от концевых пробелов,
`CodedCharSetId` записывается десятичной строкой. Builder отклоняет сообщения с отсутствующими или некорректными
обязательными полями.

Maven собирает тонкий JAR с классами модуля. Docker размещает его рядом с оригинальным JAR IBM Source в каталоге
плагина. Оба JAR доступны одному загрузчику классов Kafka Connect. Классы IBM предоставляет дистрибутив коннектора, а
API Connect — worker.

Для локальной сборки нужны JDK 17+, Maven и дистрибутив IBM MQ Source в каталоге `../connector-artifacts`. Выполните
команду из каталога модуля.

```sh
sh build.sh ../connector-artifacts/kafka-connect-mq-source-3.1.0-jar-with-dependencies.jar
```

Скрипт проверяет SHA-256 исходного JAR, устанавливает его в локальный Maven-репозиторий и выполняет `mvn verify`.
Результат находится в `target/mq-avro-builder-1.0.0.jar`.
