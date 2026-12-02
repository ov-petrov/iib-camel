apiVersion: kafka.jikkou.io/v1
kind: KafkaTopicList
items:
{% for transport in ["postgres", "ibm-mq", "artemis"] %}
{% for direction in ["from", "to"] %}
  - metadata:
      name: bridge.{{ direction }}.{{ transport }}
    spec:
      partitions: 1
      replicas: {{ values.replicas | default(3) }}
      configs:
        cleanup.policy: delete
        min.insync.replicas: {{ values.minIsr | default(2) }}
{% endfor %}
{% endfor %}
