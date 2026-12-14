apiVersion: kafka.jikkou.io/v1beta1
kind: KafkaConnector
metadata:
  name: ibm-mq-avro-source
  labels:
    kafka.jikkou.io/connect-cluster: bridge
spec:
  connectorClass: com.ibm.eventstreams.connect.mqsource.MQSourceConnector
  tasksMax: 1
  state: {{ values.state | default("RUNNING") }}
  config:
    topic: bridge.from.ibm-mq.avro
    key.converter: org.apache.kafka.connect.storage.StringConverter
    value.converter: io.confluent.connect.avro.AvroConverter
    value.converter.schema.registry.url: ${env:MQ_SCHEMA_REGISTRY_URL}
    value.converter.auto.register.schemas: "false"
    value.converter.use.latest.version: "false"
    value.converter.connect.meta.data: "false"
    mq.queue.manager: ${env:MQ_QUEUE_MANAGER}
    mq.connection.name.list: ${env:MQ_CONNECTION_NAME}
    mq.channel.name: ${env:MQ_CHANNEL}
    mq.queue: ${env:MQ_AVRO_SOURCE_QUEUE}
    mq.user.name: ${env:MQ_USERNAME}
    mq.password: ${env:MQ_PASSWORD}
    mq.user.authentication.mqcsp: "true"
    mq.message.body.jms: "true"
    mq.message.mqmd.read: "true"
    mq.record.builder: ru.petrovov.iib_camel.connect.mq.SoapEnvelopeRecordBuilder
