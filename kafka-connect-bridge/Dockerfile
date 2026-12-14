# Распаковываем дистрибутивы из локального кэша с проверкой SHA-256.
FROM maven:3.9.9-eclipse-temurin-21 AS plugins
COPY kafka-connect-bridge/connector-artifacts/ /artifacts/
COPY kafka-connect-bridge/image/ /build/image/
RUN --network=none sh /build/image/install-connectors.sh /artifacts /plugins

FROM maven:3.9.9-eclipse-temurin-21 AS builder
WORKDIR /build
COPY LICENSE NOTICE ./
COPY kafka-connect-bridge/mq-avro-builder/ kafka-connect-bridge/mq-avro-builder/
# IBM Source нужен при компиляции builder, который наследует BaseRecordBuilder из этого JAR.
COPY --from=plugins /plugins/kafka-connect-mq-source/kafka-connect-mq-source-3.1.0-jar-with-dependencies.jar /tmp/ibm-source.jar
RUN --mount=type=cache,target=/root/.m2 \
    sh kafka-connect-bridge/mq-avro-builder/build.sh /tmp/ibm-source.jar

FROM apache/kafka:4.2.2
COPY --from=plugins /plugins/ /opt/connect/plugins/
# Соседние JAR видны одному загрузчику плагина IBM MQ Source.
COPY --from=builder /build/kafka-connect-bridge/mq-avro-builder/target/mq-avro-builder-1.0.0.jar /opt/connect/plugins/kafka-connect-mq-source/
COPY LICENSE NOTICE /usr/share/doc/kafka-connect-bridge/
