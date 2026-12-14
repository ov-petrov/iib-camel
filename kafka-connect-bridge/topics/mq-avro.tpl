apiVersion: kafka.jikkou.io/v1
kind: KafkaTopic
metadata:
  name: bridge.from.ibm-mq.avro
spec:
  partitions: 1
  replicas: {{ values.replicas | default(3) }}
  configs:
    cleanup.policy: delete
    min.insync.replicas: {{ values.minIsr | default(2) }}
