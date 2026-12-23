# Kafka from Spring Boot 3.5 to 4.x

Spring Boot 4.0 brings Spring for Apache Kafka 4.0 and kafka-clients 4.1, 4.1 brings Spring for Apache Kafka 4.1 and
kafka-clients 4.2, and 4.2 brings Spring for Apache Kafka 4.2 and kafka-clients 4.4. Spring Boot 3.5 has Spring for
Apache Kafka 3.3 and kafka-clients 3.9.

## Dependencies

| Spring Boot 3.5 | Spring Boot 4 |
|---|---|
| `spring-kafka` | `spring-boot-starter-kafka` |
| `spring-kafka-test` | `spring-boot-starter-kafka-test` |

## New packages

| Spring Boot 3.5 | Spring Boot 4 | Module |
|---|---|---|
| `org.springframework.boot.autoconfigure.kafka.KafkaProperties` | `org.springframework.boot.kafka.autoconfigure.KafkaProperties` | `spring-boot-kafka` |
| `org.springframework.boot.autoconfigure.kafka.KafkaConnectionDetails` | `org.springframework.boot.kafka.autoconfigure.KafkaConnectionDetails` | `spring-boot-kafka` |
| `org.springframework.boot.autoconfigure.kafka.ConcurrentKafkaListenerContainerFactoryConfigurer` | `org.springframework.boot.kafka.autoconfigure.ConcurrentKafkaListenerContainerFactoryConfigurer` | `spring-boot-kafka` |
| `org.springframework.boot.autoconfigure.kafka.DefaultKafkaConsumerFactoryCustomizer` | `org.springframework.boot.kafka.autoconfigure.DefaultKafkaConsumerFactoryCustomizer` | `spring-boot-kafka` |
| `org.springframework.boot.autoconfigure.kafka.DefaultKafkaProducerFactoryCustomizer` | `org.springframework.boot.kafka.autoconfigure.DefaultKafkaProducerFactoryCustomizer` | `spring-boot-kafka` |

## Jackson 3

Spring for Apache Kafka 4.0 adds a class for Jackson 3 next to each class for Jackson 2. The classes for Jackson 2 are
deprecated for removal from 4.0.

| Spring for Apache Kafka 3.3, Jackson 2 | Spring for Apache Kafka 4, Jackson 3 |
|---|---|
| `org.springframework.kafka.support.serializer.JsonSerializer` | `org.springframework.kafka.support.serializer.JacksonJsonSerializer` |
| `org.springframework.kafka.support.serializer.JsonDeserializer` | `org.springframework.kafka.support.serializer.JacksonJsonDeserializer` |
| `org.springframework.kafka.support.serializer.JsonSerde` | `org.springframework.kafka.support.serializer.JacksonJsonSerde` |
| `org.springframework.kafka.support.converter.JsonMessageConverter` | `org.springframework.kafka.support.converter.JacksonJsonMessageConverter` |
| `org.springframework.kafka.support.DefaultKafkaHeaderMapper` | `org.springframework.kafka.support.JsonKafkaHeaderMapper` |

Change the class names in the `spring.kafka.*.value-serializer` and `value-deserializer` properties too, and in
`spring.deserializer.value.delegate.class`.

## Does not compile

| Spring for Apache Kafka 3.3 | Spring for Apache Kafka 4 |
|---|---|
| `@RetryableTopic(backoff = @Backoff(delay = 1000))` with `org.springframework.retry.annotation.Backoff` | `@RetryableTopic(backOff = @BackOff(delay = 1000))` with `org.springframework.kafka.annotation.BackOff` |
| `@EmbeddedKafka(kraft = true)`, and `zookeeperPort`, `zkConnectionTimeout`, `zkSessionTimeout` | Remove them: the embedded broker is always KRaft |
| `RetryTemplate` and the other classes of Spring Retry, which came with `spring-kafka` | `org.springframework.core.retry.RetryTemplate` of Spring Framework 7, or the dependency `org.springframework.retry:spring-retry` |

## Properties

| Spring Boot 3.5 | Spring Boot 4 |
|---|---|
| `spring.kafka.retry.topic.delay` | `spring.kafka.retry.topic.backoff.delay` |
| `spring.kafka.retry.topic.max-delay` | `spring.kafka.retry.topic.backoff.max-delay` |
| `spring.kafka.retry.topic.multiplier` | `spring.kafka.retry.topic.backoff.multiplier` |
| `spring.kafka.retry.topic.backoff.random` | `spring.kafka.retry.topic.backoff.jitter` |

## Behaves differently

| Change | What happens | Fix | Tested on |
|---|---|---|---|
| `spring-kafka` without `spring-boot-starter-kafka` on Spring Boot 4 | No auto-configuration: there is no `KafkaTemplate` bean, and the `@KafkaListener` methods never receive a record. The application starts without an error | `spring-boot-starter-kafka` | Boot 3.5, 4.2 |
| `linger.ms` of the producer | kafka-clients 4.0 changes the default from 0 to 5: the producer waits up to 5 ms to fill a batch before it sends. More throughput, and up to 5 ms more latency for each send | `spring.kafka.producer.properties.linger.ms=0` where the latency of one send matters | kafka-clients 3.9, 4.4 |
