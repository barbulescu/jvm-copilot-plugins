---
name: kafka-dry-run
description: Check at startup, without sending or reading a record, that a Spring application in Java or Kotlin can use Kafka and the Confluent schema registry (Spring Boot 3.5 to 4.2, Confluent 7.9 and 8.x) - the login, the topics, READ and WRITE ACLs, the consumer group, the registered write schema and a read schema that reads every version. Use when a deployment should show a missing ACL, topic or schema at once, not at the first record, or when a listener stops on an authorization error. For producers and consumers, use kafka-code.
---

# Kafka dry run

**A listener without a permission stops for good:** without `spring.kafka.listener.auth-exception-retry-interval`, the
container logs one error and stops, and the application runs on without reading. **And a schema that is not registered
fails only at the first send,** when `auto.register.schemas` is `false`. A check at startup finds both, and the other
gaps of the table below, before the first record.

## Rules

- **Only read:** describe calls of the admin client and lookups in the registry. The check sends no record, creates no
  topic, registers no schema and joins no consumer group.
- **Log each check as `OK` or `FAILED`, and never stop the startup:** an `ApplicationRunner` that throws stops the
  application. Even `Admin.create` throws, when a bootstrap host does not resolve.
- **Bound the wait:** 10 seconds for Kafka and 5 seconds a call for the registry, without retries. Check the connection
  first and skip the rest when it fails. The registry client waits 60 seconds a call by default, and tries 3
  more times.
- **Check with the login of the client that uses it:** the check uses the admin client, which has the common
  `spring.kafka.*` settings.

## 1. Find what the application uses

| What | Where |
|---|---|
| Topics it reads, and its consumer group | `@KafkaListener(topics = ..., groupId = ...)`, `spring.kafka.consumer.group-id` |
| Topics it writes | `KafkaTemplate.send` calls, `app.*` topic properties |
| The Avro classes it reads and writes | Classes generated from `.avsc` files, the value serializer and deserializer |
| The logins | `spring.kafka.properties`, `spring.kafka.producer.properties`, `spring.kafka.consumer.properties` |
| The registry | `schema.registry.url` and `basic.auth.*` in those properties |

**A `@KafkaListener` with an `id` reads with the id as its group:** `id` wins over `spring.kafka.consumer.group-id`,
unless the listener sets `groupId` or `idIsGroup = false`. Check the group that the listener really uses.

## 2. What it checks

| What | How | When it fails |
|---|---|---|
| Kafka answers, the login works | `describeCluster`, first, with a timeout of 10 s | `TimeoutException` after 10 s; `SaslAuthenticationException`; the other Kafka checks are skipped |
| The topic exists | `describeTopics` | `UnknownTopicOrPartitionException` when the login has an ACL on the topic, `TopicAuthorizationException` when it has none |
| `READ` or `WRITE` on the topic | `includeAuthorizedOperations(true)` | `missing permission WRITE, has [READ, DESCRIBE]`. `ALL` lists each operation |
| `READ` on the consumer group | `describeConsumerGroups` with `includeAuthorizedOperations(true)` | `GroupAuthorizationException`; `missing permission READ, has [DESCRIBE]`. On kafka-clients 4, a group without members yet is not found: a warning, because that proves `DESCRIBE` only |
| The write schema is registered | `getId` on `<topic>-value`: the exact schema | `40403 Schema not found`; `40401 Subject not found` |
| The read schema reads every registered version | Avro `SchemaCompatibility` against each version, with references resolved | `reader type: STRING not compatible with writer type: INT`; `/name: expected: shop.Renamed` |
| The registry answers, the login works | Each lookup, 5 s, no retries | `ConnectException`, `SocketTimeoutException`, `401` |

## 3. Add the check

`references/startup-check.md` has the `ApplicationRunner` in Kotlin and Java, the dependency and `application.yaml`.

1. Replace the topics, the group and the Avro classes with those of the application; one `checkTopic` for each topic.
2. Put the registry URL and its login under `spring.kafka.properties`: the check and the serializers read them there.
   Under `spring.kafka.producer.properties` only, the check gets a `401`.
3. Set `spring.kafka.listener.auth-exception-retry-interval`, so that a listener retries after a permission is granted.
4. Set `auto.register.schemas: false` for the producer, so that it sends only with a registered schema, the one the
   check looks for.

## 4. Read the log

Search the log for `Startup check FAILED`. The checks run before the application is ready: when Kafka or the registry
does not answer, they hold it about 10 seconds each.

## Limits

- **Other logins:** the topic checks use the admin client's login. When the producer or the consumer logs in with
  another user, create an `Admin` with that user's settings for its checks.
- **Subject names:** `<topic>-value` is the default `TopicNameStrategy`. With `RecordNameStrategy` or
  `TopicRecordNameStrategy`, the subject is the record name, or the topic and the record name.
- **A new consumer group:** kafka-clients 3.9 (Spring Boot 3.5) shows its permissions before its first member;
  kafka-clients 4 reports it as not found, even with `describeClassicGroups`, so the check warns until the first member.
- **Old schema versions:** a version that fails is harmless when no record with it is left in the topic.
- **Tested with** the `StandardAuthorizer` of KRaft and SASL/PLAIN logins, on Apache Kafka 4.4.0 and Confluent Schema
  Registry 8.4.2.

## Verify

1. Start the application against each environment, and search the log for `Startup check FAILED`.
2. Start it once with a topic that does not exist: the log should have `FAILED: READ on topic`, and the application
   should keep running.

## Report

List the topics, the group and the subjects that the check covers, the checks that failed in each environment, and
what it does not cover, such as the logins of other clients.

## Sources

- [Kafka: authorization and ACLs](https://kafka.apache.org/documentation/)
- [Kafka Admin API](https://kafka.apache.org/44/javadoc/org/apache/kafka/clients/admin/Admin.html)
- [Spring for Apache Kafka: listener container properties](https://docs.spring.io/spring-kafka/reference/kafka/container-props.html)
- [Spring for Apache Kafka: @KafkaListener and the group id](https://docs.spring.io/spring-kafka/reference/kafka/receiving-messages/listener-annotation.html)
- [Confluent: serializer and registry client settings](https://docs.confluent.io/platform/current/schema-registry/fundamentals/serdes-develop/index.html)
- [Confluent Schema Registry API](https://docs.confluent.io/platform/current/schema-registry/develop/api.html)
- [Avro: schema resolution](https://avro.apache.org/docs/1.12.0/specification/)
