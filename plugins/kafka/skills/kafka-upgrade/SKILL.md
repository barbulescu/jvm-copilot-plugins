---
name: kafka-upgrade
description: Upgrade Apache Kafka in Spring applications in Java and Kotlin from Spring Boot 3.5 to 4.x - from Spring for Apache Kafka 3.3 to 4.x and from kafka-clients 3.9 to 4.x - with the new starters, the new packages, the Jackson 3 serializers, @BackOff instead of the @Backoff of Spring Retry, and the embedded broker without ZooKeeper. Knows what changes without a compile error, each tested with a broker on Spring Boot 3.5 and 4.2 - spring-kafka without its starter, which gives no KafkaTemplate and listeners that never receive, Spring Retry that no longer comes with spring-kafka, the linger.ms of kafka-clients 4. Use when upgrading Spring Boot or Spring for Apache Kafka in a project with Kafka, or when JsonSerializer or @Backoff show as deprecated or missing. For new Kafka code use kafka-code.
---

# Upgrade Kafka

**On Spring Boot 4, `spring-kafka` alone configures nothing:** there is no `KafkaTemplate`, and the `@KafkaListener`
methods never receive a record, while the application starts without an error. Add `spring-boot-starter-kafka` first,
with `references/to-4.0.md`.

## 1. Find what to change

```bash
grep -rlE "(^|[^A-Za-z])Json(Serializer|Deserializer|Serde|MessageConverter)|DefaultKafkaHeaderMapper|@Backoff|kraft|zookeeperPort|zkConnectionTimeout|zkSessionTimeout|org\.springframework\.retry|org\.springframework\.boot\.autoconfigure\.kafka|spring\.kafka\.retry\.topic\.(delay|max-delay|multiplier|backoff\.random)" src
```

Read the build for the Spring Boot version, `spring-kafka` and `spring-kafka-test`.

## 2. Upgrade

| Step | Reference | Done when |
|---|---|---|
| The starters, the packages and the code that does not compile | `references/to-4.0.md` | The build compiles |
| The Jackson 3 classes, in the code and in the properties | `references/to-4.0.md` | No `JsonSerializer` or `JsonDeserializer` is left |
| What behaves differently | `references/to-4.0.md` | The tests pass against a broker |

Upgrade Spring Boot on its own commit, and keep the tests of the producers and consumers green after each step.

## 3. Verify

- Run the tests against a broker: `@EmbeddedKafka` or a container, as in `kafka-code`.
- Check that each listener still receives a record: a listener that receives nothing does not fail on its own.
- Check the dead-letter topics and the retry topics with a record that fails.

## Report

List what you changed, the properties you renamed, and what you could not check.

## Sources

- [Spring for Apache Kafka: change history](https://docs.spring.io/spring-kafka/reference/appendix/change-history.html)
- [Spring for Apache Kafka: what's new](https://docs.spring.io/spring-kafka/reference/whats-new.html)
- [Spring Boot 4.0 migration guide](https://github.com/spring-projects/spring-boot/wiki/Spring-Boot-4.0-Migration-Guide)
- [Apache Kafka documentation](https://kafka.apache.org/documentation/)
