# Testcontainers 1.21 to 2.0

Testcontainers 2.0.5 in December 2026. Spring Boot 4.0 to 4.2 manage it; on Spring Boot 3.5, set `testcontainers.version`.

## Does not build

| Change in 2.0 | What you see | What to do |
|---|---|---|
| The modules have the prefix `testcontainers-`: `postgresql` is `testcontainers-postgresql`, `junit-jupiter` is `testcontainers-junit-jupiter` | Under a parent or BOM of 2.0: `'dependencies.dependency.version' for org.testcontainers:postgresql:jar is missing`. With a version: `Could not find artifact org.testcontainers:postgresql:jar:2.0.5` | Rename the artifacts. `org.testcontainers:testcontainers` and `testcontainers-bom` keep their names |
| The new module classes have no type parameter | Java: `type org.testcontainers.postgresql.PostgreSQLContainer does not take parameters`. Kotlin: `No type arguments expected` | `PostgreSQLContainer`, not `PostgreSQLContainer<?>`, `<>` or `<Nothing>` |
| The new module classes have no constructor without an image | `no suitable constructor found for PostgreSQLContainer(no arguments)` | `new PostgreSQLContainer("postgres:17-alpine")`, the image that production runs |
| No JUnit 4: `GenericContainer` is no longer a JUnit 4 rule, and `testcontainers` no longer brings `junit:junit` | JUnit 4 tests that got JUnit through Testcontainers: `package org.junit does not exist`. `@Rule` and `@ClassRule` on containers do not work | Move the tests to JUnit 5 with the `junit-upgrade` skill. Until then, add `junit:junit` and start the containers in `@BeforeClass` |

The old classes in `org.testcontainers.containers` still exist in 2.0.5, deprecated, with their type parameter and their
constructor without an image. So the imports can move in their own commit, after the artifacts.

## New packages

| 1.x, deprecated in 2.0 | 2.0 | Artifact |
|---|---|---|
| `org.testcontainers.containers.PostgreSQLContainer` | `org.testcontainers.postgresql.PostgreSQLContainer` | `testcontainers-postgresql` |
| `org.testcontainers.containers.MySQLContainer` | `org.testcontainers.mysql.MySQLContainer` | `testcontainers-mysql` |
| `org.testcontainers.containers.MariaDBContainer` | `org.testcontainers.mariadb.MariaDBContainer` | `testcontainers-mariadb` |
| `org.testcontainers.containers.MSSQLServerContainer` | `org.testcontainers.mssqlserver.MSSQLServerContainer` | `testcontainers-mssqlserver` |
| `org.testcontainers.containers.MongoDBContainer` | `org.testcontainers.mongodb.MongoDBContainer` | `testcontainers-mongodb` |
| `org.testcontainers.containers.RabbitMQContainer` | `org.testcontainers.rabbitmq.RabbitMQContainer` | `testcontainers-rabbitmq` |
| `org.testcontainers.containers.localstack.LocalStackContainer` | `org.testcontainers.localstack.LocalStackContainer` | `testcontainers-localstack` |
| `org.testcontainers.containers.KafkaContainer`, with `confluentinc/cp-kafka` | `org.testcontainers.kafka.ConfluentKafkaContainer`, or `org.testcontainers.kafka.KafkaContainer` with `apache/kafka` | `testcontainers-kafka` |

`org.testcontainers.kafka.KafkaContainer` exists since 1.19.8 and `ConfluentKafkaContainer` since 1.20.2, so Kafka tests
can move on 1.21 already.

## Behaves differently

| Change | What to check |
|---|---|
| The new `MySQLContainer` and `MariaDBContainer` do not copy the default configuration file of the module | Tests that depend on those server settings. Set them with `withConfigurationOverride` |
| Ryuk is `testcontainers/ryuk:0.14.0`; 1.21.4 uses `0.12.0` | With a registry mirror or `hub.image.name.prefix`, mirror the new image first |
| Docker API 1.44 first, then 1.32 for Docker Engines older than 25 (from 2.0.3) | 2.0.0 to 2.0.2 fail on old engines. Use 2.0.3 or newer |

## Sources

- [2.0.0 release notes](https://github.com/testcontainers/testcontainers-java/releases/tag/2.0.0), the sections
  "Main changes" and "Breaking API changes"
- [2.0.2](https://github.com/testcontainers/testcontainers-java/releases/tag/2.0.2),
  [2.0.3](https://github.com/testcontainers/testcontainers-java/releases/tag/2.0.3) and
  [2.0.4](https://github.com/testcontainers/testcontainers-java/releases/tag/2.0.4) release notes

Tested on 1.21.4 and 2.0.5 with Spring Boot 3.5.16 and 4.2.1: the artifact names, the compile errors, the old and new
classes in the JARs, `junit:junit` and the JUnit 4 rule, the Ryuk image, the Docker API version, and Testcontainers 2 on
Spring Boot 3.5. The configuration file of MySQL and MariaDB comes from the release notes.
