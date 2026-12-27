---
name: spring-boot-code
description: Write, review or refactor Spring Boot code using only what the project's Spring Boot version (2.0 to 4.2) supports, with strong design rules (single responsibility, high cohesion, low coupling). Covers services, transactions, configuration and the traps that fail silently, and the basics of controllers, security, HTTP clients and tests, for which it names the deeper skills. Use when writing or reviewing Spring code in Java or Kotlin, or when asking whether a Spring feature is available. To raise the Spring Boot version itself, use spring-boot-upgrade.
---

# Spring Boot code

Three rules decide everything here:

1. **The project's Spring Boot version limits what you may use.** Never use a newer feature, and never raise a version
   as a side effect of another task.
2. **Design comes before annotations.** Spring makes it easy to inject anything anywhere. That is how services with ten
   responsibilities grow.
3. **Spring often fails silently.** A missing `@Valid`, a call inside the same class, an annotation on the wrong method:
   the code compiles, starts, and does not do what it says. Check for this every time.

This skill covers what every Spring Boot application has. For these topics a skill goes deeper; when it is installed, use
it for that part of the task:

| Topic | Skill |
|---|---|
| Controllers, validation, error responses | spring-web-code; WebFlux: spring-webflux-code |
| Security configuration, OAuth2 | spring-security-code |
| `RestClient`, `WebClient`, HTTP interfaces | spring-http-clients-code |
| `JdbcClient`, Spring Data JDBC | spring-jdbc-code; migrations: flyway-code |
| Spring tests | spring-test-code; a context that does not start in a test: spring-test-legacy |
| `@Cacheable` | spring-cache-code |
| Retries, circuit breakers | resilience-code |
| Kafka | kafka-code |
| Metrics, tracing | observability-code, opentelemetry-code |
| TLS, keystores | ssl-code |
| Records, immutable configuration | immutability-code |

## 1. Find the versions

| Build | Look for |
|---|---|
| Maven | `spring-boot-starter-parent`, or the `spring-boot-dependencies` BOM. Check parent POMs: companies often have their own |
| Gradle | The `org.springframework.boot` plugin, the BOM, or the version catalog `gradle/libs.versions.toml` |

Find the Java or Kotlin version too, and note which starters are present: MVC or WebFlux, JPA or JDBC, Security.

- Versions without a number in the build come from Spring Boot. **Do not add a version** to a dependency that it manages.
- Never mix `javax` and `jakarta`: `javax` up to 2.7, `jakarta` from 3.0.
- Do not add a starter, a broker, a cache or a database without asking.

State the result in one line, for example: "Spring Boot 3.5.16, Java 21, MVC with JPA, from `pom.xml`."

## 2. Pick features

Read [references/features.md](references/features.md). It lists each feature with the first version that supports it and
what to use before that. **Read the traps at its end** before you use `@Transactional`, `@Async`, validation or
`@Configuration`.

Follow the style of the surrounding code. Do not modernize code outside the task.

## 3. Design

Read [references/design.md](references/design.md) before you add a class, split one, or review a design. In short:

- **Single responsibility:** a controller translates HTTP, a service carries out one use case, a repository stores data.
  Business rules live in plain classes without Spring.
- **High cohesion:** package by feature, and keep classes package-private. One small configuration class for each topic.
- **Low coupling:** constructor injection, few dependencies, no access to another feature's repository, no entities in
  the API. Each rule and status value has one home; another feature gets a contract type, not your model.
- **Transactions** belong to the use case, are short, and contain no remote calls.

## 4. Verify

1. Compile and run the tests with the project's own wrapper (`./mvnw`, `./gradlew`), for the changed module first.
2. Write the smallest test that can fail for the right reason. See "Tests" in `design.md`.
3. For anything that depends on a proxy, a filter or auto-configuration, a unit test proves nothing. Test it with a
   Spring context.
4. Report what you ran and the result. If you could not run it, say so.

## Reviews

Report problems in this order, each with the file, the line and the consequence:

1. Security: missing authorization, open endpoints, secrets in the configuration, entities bound directly to requests
2. Wrong behavior, above all the silent traps at the end of `features.md`
3. Code that does not work on the project's version
4. Responsibility, cohesion and coupling
5. Older style where a supported feature would be clearly better

Mark suggestions that need a newer version as "after upgrading to Spring Boot N". Do not mix them with the rest.
