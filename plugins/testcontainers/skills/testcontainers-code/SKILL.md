---
name: testcontainers-code
description: Write, review and fix tests with Testcontainers in Java and Kotlin, with JUnit 5 or 6 and Spring Boot, for the Testcontainers version of the project (1.21 or 2.0). Chooses how containers live - Spring beans with @ServiceConnection, static fields shared by @ImportTestcontainers, or the JUnit extension - pinned images, the Docker environment (Docker, Podman, CI), and data that does not leak between tests. Knows the pitfalls that pass silently or fail late, each tested on real Testcontainers and Spring Boot versions - a static @Container under Spring's context cache, a container per test method, tests skipped without Docker, @DataJdbcTest on H2 instead of the container, GenericContainer beans without a name, one container per Spring context. Use when writing or reviewing integration tests with real databases, brokers or services, when a Testcontainers test fails only in a suite or only in CI, or when it does not find Docker. To change the Testcontainers version, use testcontainers-upgrade.
---

# Testcontainers tests

**A Testcontainers suite can be green without running a test,** and it can fail only when the tests run together.
`@Testcontainers(disabledWithoutDocker = true)` skips every test on a CI agent without Docker. A static `@Container` in a
base class stops after the first test class, while Spring keeps the context that points to it. Look for both first, with
`references/pitfalls.md`.

## Rules

- **Pin the image to the version production runs:** `postgres:17-alpine`, never `latest` and never a name without a tag.
- **In Spring Boot tests, let Spring own the containers:** `@Bean` methods with `@ServiceConnection` in a
  `@TestConfiguration`, or static fields imported with `@ImportTestcontainers`. Use the JUnit extension
  (`@Testcontainers`, `@Container`) for tests without Spring.
- **Never a fixed host port.** Use `getMappedPort`, `getHost`, `getJdbcUrl`, or `@ServiceConnection`.
- **One container per service, shared by many tests.** Clean the data between tests, not the container.
- **Do not hide a missing Docker:** no `disabledWithoutDocker = true` in tests that the CI must run.
- Use the module class of the service (`PostgreSQLContainer`, `KafkaContainer`) before `GenericContainer`. It knows the
  ports, the wait strategy and the connection details.
- Never make a failing test pass by adding a sleep or a retry. Find out what the container was not ready for.

## 1. Find the setup

| What | Where |
|---|---|
| Testcontainers version | `org.testcontainers:testcontainers-*` is 2.0. `org.testcontainers:postgresql`, `junit-jupiter` and other names without the prefix are 1.x |
| Spring Boot version | The parent POM, the Spring Boot plugin, or the BOM. It manages the Testcontainers version |
| Integration | `@ServiceConnection` and `spring-boot-testcontainers` (Spring Boot 3.1+), `@DynamicPropertySource`, `@Testcontainers` and `@Container`, `start()` by hand |
| Docker environment | Docker Desktop, Docker Engine, Podman, Colima, Testcontainers Cloud; `DOCKER_HOST` and `~/.testcontainers.properties` |
| Where the tests run in CI | An agent with Docker, a GitLab service, or Docker-in-Docker, see the `spring-boot-devcontainer-ci` skill |

Versions in December 2026:

| Testcontainers | Java | Spring Boot that manages it | Status |
|---|---|---|---|
| 1.21.4 | 8 | 3.5 | Last 1.x. Older 1.x versions do not work with Docker Engine 29 |
| 2.0.5 | 8 | 4.0, 4.1, 4.2 | Current. Works on Spring Boot 3.5, too |

Spring Boot 3.3 manages 1.19.8.

**Docker environment:** Docker Desktop and Docker Engine on Linux work without settings. For Podman on macOS, set
`DOCKER_HOST` to the socket of the Podman machine and `TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock`. In
rootless mode, set `TESTCONTAINERS_RYUK_DISABLED=true`. Without Ryuk, containers of a killed test JVM keep running. When
Testcontainers finds no Docker, the test fails with `Could not find a valid Docker environment`.

## 2. Choose how the containers live

| Situation | Use |
|---|---|
| Spring Boot tests | A `@TestConfiguration` with `@Bean @ServiceConnection` methods, imported by the tests. Spring starts the container once per context and stops it with the context |
| Spring Boot tests with many different contexts | Static fields in an interface, imported with `@ImportTestcontainers`: one container for all contexts. Container beans start one per context |
| A service with no `ConnectionDetails` | A container bean and a `DynamicPropertyRegistrar` bean (Spring Boot 3.4+), or `@DynamicPropertySource` |
| Running the application locally with containers | A `TestApplication` in the tests that calls `SpringApplication.from(Application::main).with(TestcontainersConfiguration.class)` |
| Tests without Spring | `@Testcontainers` with a static `@Container` field |

`references/patterns.md` has complete tests in Java and Kotlin for each row. In Kotlin, a property in the
`companion object` works with `@Container` and `@ServiceConnection`; `@JvmStatic` is not needed.

## 3. Write or review the tests

Check each test in this order:

1. The image has a fixed tag.
2. The containers live as long as the Spring context that uses them, or longer: no static `@Container` with `@SpringBootTest`.
3. Connection settings come from the container: `@ServiceConnection`, `getJdbcUrl`, `getMappedPort`.
4. The tests do not depend on data that other tests left.
5. The test fails when the service is wrong. Change the image to another major version, or stop the container: the test must fail.

## 4. Check the pitfalls

Read `references/pitfalls.md`. Search the tests for each one and report which apply. Each one was tested on the versions
in the last column.

## 5. Verify

- Run the whole suite, not only one class: several pitfalls show only when test classes share a JVM.
- Compare the number of tests that ran with the number that exist. Skipped tests are a finding.
- Count the containers that start: `docker ps` during the run, or the log lines `Container ... is starting`.

## Report

List the tests you changed, the pitfalls you found, the number of tests that ran and were skipped, and what you could not check.

## Sources

- [Testcontainers for Java](https://java.testcontainers.org/), [Supported Docker environments](https://java.testcontainers.org/supported_docker_environment/),
  [Reusable containers](https://java.testcontainers.org/features/reuse/)
- [Spring Boot: Testcontainers](https://docs.spring.io/spring-boot/reference/testing/testcontainers.html),
  [Testcontainers at development time](https://docs.spring.io/spring-boot/reference/features/dev-services.html#features.dev-services.testcontainers)
