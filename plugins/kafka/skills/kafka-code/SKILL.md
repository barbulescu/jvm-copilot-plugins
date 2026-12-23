---
name: kafka-code
description: Write, review and fix Apache Kafka code in Spring applications in Java and Kotlin - KafkaTemplate, @KafkaListener, error handlers, dead-letter topics, @RetryableTopic, JSON serialization and tests with @EmbeddedKafka - with the features of the project's Spring Boot and Spring for Apache Kafka version (Spring Boot 3.5 to 4.2). Knows the pitfalls that lose records or stop a consumer without failing, each tested with a broker on Spring Boot 3.5 and 4.2 - a poison pill that blocks the partition and floods the log, untrusted JSON types, the default error handler that drops a record after 10 attempts, sends whose failure only the future knows, new consumer groups that skip existing records, more consumers than partitions, slow listeners that get each record twice. Use when writing or reviewing producers, consumers or Kafka configuration, or when records go missing or arrive twice. To upgrade use kafka-upgrade, for Kafka in containers use testcontainers-code.
---

# Kafka in Spring

**A record that the consumer cannot deserialize stops the partition:** without `ErrorHandlingDeserializer`, the
container reads it again and again, writes an error to the log each time, and never reaches the next record. **And a
listener that keeps failing loses its record:** the default error handler tries 10 times, logs an error and goes on.
Check both first, with `references/pitfalls.md`.

## Rules

- **Wrap each deserializer in `ErrorHandlingDeserializer`,** so that a bad record goes to the error handler.
- **Send failed records to a dead-letter topic:** a `DefaultErrorHandler` bean with a `DeadLetterPublishingRecoverer`,
  or `@RetryableTopic` for retries that do not block the partition.
- **Check the result of each send:** `send()` returns at once, and only the `CompletableFuture` knows whether the
  broker took the record.
- **Make listeners idempotent:** Kafka delivers at least once, so a record can come twice.
- **Use the key for order:** records with the same key go to the same partition, in order. There is no order across
  partitions.
- **Set `auto-offset-reset` on purpose:** the default, `latest`, makes a new consumer group skip what is already on the
  topic.
- **Test with a real broker:** `@EmbeddedKafka`, or Kafka in a container with the `testcontainers-code` skill.

## 1. Find the setup

| What | Where |
|---|---|
| Spring Boot, Spring for Apache Kafka and kafka-clients versions | The parent POM, the Spring Boot plugin, or the BOM |
| Serializers, deserializers, group ids, `auto-offset-reset` | `spring.kafka.*` properties, or `ProducerFactory` and `ConsumerFactory` beans |
| Error handling | A `CommonErrorHandler` bean, `@RetryableTopic`, `@DltHandler` |
| Topics and partitions | `NewTopic` beans, or the platform that creates them |

Versions:

| Spring Boot | Spring for Apache Kafka | kafka-clients |
|---|---|---|
| 3.5 | 3.3 | 3.9 |
| 4.0 | 4.0 | 4.1 |
| 4.1 | 4.1 | 4.2 |
| 4.2 | 4.2 | 4.4 |

Features by version:

| Feature | Spring Boot | Spring for Apache Kafka | Before that |
|---|---|---|---|
| `CompletableFuture` from `KafkaTemplate.send` | 3.0 | 3.0 | `ListenableFuture` |
| Jackson 3 serializers: `JacksonJsonSerializer`, `JacksonJsonDeserializer` | 4.0 | 4.0 | `JsonSerializer`, `JsonDeserializer` with Jackson 2 |
| `@BackOff` on `@RetryableTopic`, without Spring Retry | 4.0 | 4.0 | `@Backoff` of Spring Retry |
| Kafka queues: `ShareKafkaListenerContainerFactory` | 4.0 | 4.0 | Consumer groups only |

## 2. Write producers and consumers

`references/patterns.md` has complete examples in Java and Kotlin, with their tests: JSON records with a dead-letter
topic, order by key, and retry topics.

- Producer: inject `KafkaTemplate<K, V>`, send with a key, and wait for the result or handle it in `whenComplete`.
- Consumer: `@KafkaListener(topics = ..., groupId = ...)` on a method that takes the value or the `ConsumerRecord`.
- `concurrency` on a listener gives that many consumers; only as many as there are partitions receive records.

## 3. Check the pitfalls

Read `references/pitfalls.md`. Search the code and the configuration for each one and report which apply. Each one was
tested with a broker on the versions in the last column.

## 4. Verify

- Run the tests against a broker: `@EmbeddedKafka` or a container.
- Test the bad cases too: a record that cannot be deserialized, a listener that throws, and check the dead-letter topic.
- Wait for results with Awaitility, never with `Thread.sleep`.

## Report

List the producers and consumers you changed, the pitfalls you found, and what you could not check.

## Sources

- [Spring for Apache Kafka reference](https://docs.spring.io/spring-kafka/reference/)
- [Spring for Apache Kafka: error handling](https://docs.spring.io/spring-kafka/reference/kafka/annotation-error-handling.html)
- [Spring Boot: Apache Kafka support](https://docs.spring.io/spring-boot/reference/messaging/kafka.html)
- [Apache Kafka consumer configuration](https://kafka.apache.org/documentation/)
