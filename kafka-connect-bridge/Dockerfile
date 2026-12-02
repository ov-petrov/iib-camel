FROM alpine:3.23 AS plugins
RUN apk add --no-cache ca-certificates curl unzip
COPY kafka-connect-bridge/image/postgres/ /build/postgres/
RUN sh /build/postgres/install.sh /plugins
COPY kafka-connect-bridge/image/jms/ /build/jms/
RUN sh /build/jms/install.sh /plugins

FROM apache/kafka:4.2.2
COPY --from=plugins /plugins/ /opt/connect/plugins/
COPY LICENSE NOTICE /usr/share/doc/kafka-connect-bridge/
