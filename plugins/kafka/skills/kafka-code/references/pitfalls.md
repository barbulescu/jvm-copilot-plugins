# Kafka pitfalls

Each row was tested with a broker on the versions in the last column. Boot 3.5 is Spring Boot 3.5.16 with Spring for
Apache Kafka 3.3.16 and kafka-clients 3.9.2, Boot 4.2 is Spring Boot 4.2.1 with Spring for Apache Kafka 4.2.1 and
kafka-clients 4.4.0.

| Pitfall | What happens | Fix | Tested on |
|---|---|---|---|
| A record that the deserializer cannot read, without `ErrorHandlingDeserializer` | The partition stops: the container reads the record again and again and never reaches the next one, and logs `This error handler cannot process 'SerializationException's directly` each time, thousands of times a second | `spring.kafka.consumer.value-deserializer=org.springframework.kafka.support.serializer.ErrorHandlingDeserializer`, with the real one in `spring.kafka.consumer.properties.spring.deserializer.value.delegate.class`. The bad record then goes to the error handler | Boot 3.5, 4.2 |
| JSON with a type header of a class that the consumer does not trust | The same endless loop: `The class 'probe.Order' is not in the trusted packages: [java.util, java.lang]` | `spring.kafka.consumer.properties.spring.json.trusted.packages` with the packages of the records, and `ErrorHandlingDeserializer` | Boot 3.5, 4.2 |
| A listener that keeps throwing, with the default error handler | The record is tried 10 times without a pause, then the error handler logs `exhausted for orders-0@0` and goes on to the next record: the record is lost | A `DefaultErrorHandler` bean with a `DeadLetterPublishingRecoverer` and a `BackOff`: after the last attempt, the record goes to the topic `<topic>-dlt` | Boot 3.5, 4.2 |
| `send()` without looking at the result | The call returns normally, also when the broker rejects the record: only the future fails, with `The request included a message larger than the max message size the server will accept.` | `send(...).get(timeout)`, or `whenComplete` that handles the failure | Boot 3.5, 4.2 |
| A new consumer group with the default `auto-offset-reset` | The default is `latest`: records sent before the group joins the topic for the first time are never read | `spring.kafka.consumer.auto-offset-reset=earliest`, when a new group must read what is already there | Boot 3.5, 4.2 |
| `concurrency` higher than the number of partitions | Each partition has one consumer of the group: with `concurrency = "4"` on a topic of 2 partitions, at least 2 consumers get nothing | `concurrency` at most the number of partitions | Boot 3.5, 4.2 |
| A listener slower than `max.poll.interval.ms` | The consumer leaves the group, and the record is delivered again: one record, two deliveries | Faster processing, fewer records per poll with `max.poll.records`, or a higher `max.poll.interval.ms`. And an idempotent listener | Boot 3.5, 4.2 |
| A listener that is not idempotent | Kafka delivers at least once: after a rebalance or a restart, records that were processed but not committed come again | Store a key of each processed record, or make the change idempotent | Rule |
