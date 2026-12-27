---
name: spring-boot-upgrade
description: Upgrade a Maven or Gradle project to a newer Spring Boot version (from 2.0 up to 4.2), including Spring Framework, Spring Security, Hibernate, Jackson 3, Spring Cloud and the move from javax to jakarta, one version at a time with a passing build after each step. Lists what stops compiling and, above all, what silently behaves differently. Use when asked to upgrade, migrate or raise Spring Boot, or when something broke after a Spring Boot change. To use newer features without changing the version, use spring-boot-code.
---

# Spring Boot upgrade

The compiler finds most of the work. The expensive problems are the ones it does not find: a database migration that no
longer runs, an endpoint that returns 403 instead of 404, a property that nobody reads any more. This skill puts those
first.

## Rules

- **One minor version at a time:** 2.7 → 3.0 → 3.1 → ... → 3.5 → 4.0. Deprecated code stays for about two minor versions, so
  each step gives you warnings for the next one.
- **Never skip 2.7 or 3.5.** They are the last stop before a major version, and most preparation happens there.
- **Use the last patch** of each version from the table below. Check for a newer patch of the target.
- **Fix all deprecation warnings before a major version.** 3.0 and 4.0 remove what was deprecated.
- **One kind of change per commit,** and the build passes after each commit. Java, Gradle and Kotlin upgrades are their own
  commits. Never mix an upgrade with refactoring.
- Never skip, delete or weaken a failing test to finish a step. A changed expectation is a decision for the user.
- Do not set versions of libraries that Spring Boot manages. Remove old overrides instead.

## 1. Inspect

1. Find the version: the parent or the `spring-boot-dependencies` BOM in Maven, the `org.springframework.boot` plugin or the
   version catalog in Gradle. Check all modules. Ask for the target if it was not given.
2. List what is tied to it: Spring Cloud, springdoc, Testcontainers, company starters and parent POMs, version
   overrides, and the server if the application is deployed as a WAR. **Company starters often decide whether the
   upgrade is possible at all.**
3. List what is used: Spring Security, JPA, Flyway or Liquibase, Batch, Session, Kafka, RabbitMQ, Actuator, JSON
   customization. You need only the matching parts of the guides.
4. Run the build on the current version. **If it fails now, tell the user and stop:** you could not tell old failures
   from new ones.
5. **Record the behavior** to compare later. Start the application and save:
   - `/actuator/conditions`, or the report printed with `--debug`: which auto-configurations are active
   - `/actuator/mappings`
   - status and JSON of the most important endpoints, including a missing page, an invalid request and a request without
     login

   Use a test environment, and do not store secrets or personal data from the responses.

Show the steps you plan and the risks you found, then start.

## 2. Versions

| Spring Boot | Last patch | Java | Framework | Security | Hibernate | Spring Cloud | Gradle |
|---|---|---|---|---|---|---|---|
| 2.0 | 2.0.9.RELEASE | 8 to 9 | 5.0 | 5.0 | 5.2 | Finchley | 4 |
| 2.1 | 2.1.18.RELEASE | 8 to 12 | 5.1 | 5.1 | 5.3 | Greenwich | 4.4, 5 |
| 2.2 | 2.2.13.RELEASE | 8 to 15 | 5.2 | 5.2 | 5.4 | Hoxton | 5, 6 |
| 2.3 | 2.3.12.RELEASE | 8 to 15 | 5.2 | 5.3 | 5.4 | Hoxton | 6.3 |
| 2.4 | 2.4.13 | 8 to 16 | 5.3 | 5.4 | 5.4 | 2020.0 | 6.3 |
| 2.5 | 2.5.15 | 8 to 18 | 5.3 | 5.5 | 5.4 | 2020.0 | 6.8, 7 |
| 2.6 | 2.6.15 | 8 to 19 | 5.3 | 5.6 | 5.6 | 2021.0 | 6.8, 7 |
| 2.7 | 2.7.18 | 8 to 21 | 5.3 | 5.7 | 5.6 | 2021.0 | 6.8, 7, 8 |
| 3.0 | 3.0.13 | 17 to 21 | 6.0 | 6.0 | 6.1 | 2022.0 | 7.5, 8 |
| 3.1 | 3.1.12 | 17 to 21 | 6.0 | 6.1 | 6.2 | 2022.0 | 7.5, 8 |
| 3.2 | 3.2.12 | 17 to 23 | 6.1 | 6.2 | 6.4 | 2023.0 | 7.5, 8 |
| 3.3 | 3.3.13 | 17 to 23 | 6.1 | 6.3 | 6.5 | 2023.0 | 7.5, 8 |
| 3.4 | 3.4.13 | 17 to 24 | 6.2 | 6.4 | 6.6 | 2024.0 | 7.6.4, 8.4 |
| 3.5 | 3.5.16 | 17 to 25 | 6.2 | 6.5 | 6.6 | 2025.0 | 7.6.4, 8.4 |
| 4.0 | 4.0.11 | 17 to 27 | 7.0 | 7.0 | 7.2 | 2025.1 | 8.14, 9 |
| 4.1 | 4.1.4 | 17 to 27 | 7.0 | 7.1 | 7.4 | 2025.1 | 8.14, 9 |
| 4.2 | 4.2.1 | 17 to 27 | 7.1 | 7.2 | 7.4 | 2026.0 | 8.14, 9 |

Gradle shows the lowest release for each major version.

- **Free support** ended for 3.5 in June 2026. It ends for 4.0 in December 2026, for 4.1 in July 2027 and for 4.2 at the
  end of 2027. Tell the user when the target is close to its end. Check the current dates at
  `https://spring.io/projects/spring-boot#support`.
- **Upgrade Java first,** on the old Spring Boot version: to 17 while on 2.7.
- Spring Boot 4 needs Kotlin 2.2 or newer. Spring Boot also sets the Kotlin version, see the `kotlin` plugin if it is
  installed.
- springdoc has one major version for each: 1 for Spring Boot 2, 2 for Spring Boot 3, 3 for Spring Boot 4. **Springfox
  does not work with Spring Boot 3.** Replace it with springdoc while you are on 2.7.

## 3. Upgrade

Read only the guides for your steps:

| Step | Guide |
|---|---|
| 2.0 to 2.7 | [references/to-2.7.md](references/to-2.7.md) |
| 2.7 → 3.0: jakarta, Security 6, Hibernate 6 | [references/to-3.0.md](references/to-3.0.md) |
| 3.0 to 3.5 | [references/to-3.5.md](references/to-3.5.md) |
| 3.5 → 4.0: modules, Jackson 3, Framework 7, Security 7 | [references/to-4.0.md](references/to-4.0.md) |
| 4.0 → 4.1 → 4.2 | [references/to-4.2.md](references/to-4.2.md) |

The guides cover what most applications meet. For each part that the project uses, a topic skill lists the changes that
give no error; use it in the same step when it is installed:

| The project uses | Skill | Covers |
|---|---|---|
| Java, Kotlin, Gradle or Maven older than the target needs | java-upgrade, kotlin-upgrade, gradle-upgrade, maven-upgrade | Their own step, before this one |
| Spring Security, OAuth2, Keycloak adapters | spring-security-upgrade | Security 5 → 6 → 7 |
| Spring MVC controllers | spring-web-upgrade | 2.7 → 3.5 → 4.x |
| WebFlux | spring-webflux-migrate | 3.5 → 4.x, or back to Spring MVC |
| `RestTemplate`, `WebClient`, OpenFeign | spring-http-clients-upgrade | 3.5 → 4.x, `RestClient`, HTTP interfaces |
| JDBC, Spring Data JDBC | spring-jdbc-upgrade | 3.5 → 4.x, `JdbcClient` |
| Flyway | flyway-legacy | Flyway 8 → 13 with Spring Boot 2.7 → 4.x |
| Kafka | kafka-upgrade | 3.5 → 4.x |
| Micrometer, tracing | observability-upgrade | 3.5 → 4.x |
| The OpenTelemetry Java agent or Collector | opentelemetry-upgrade | Agent 1.x → 2.x |
| Spring Retry, Resilience4j | resilience-upgrade | 3.5 → 4.x, Spring Retry → Spring Framework 7 |
| `@Cacheable`, Caffeine, hand-made caches | spring-cache-upgrade | 3.5 → 4.x |
| Keystores, truststores, `server.ssl.*` | ssl-upgrade | 3.5 → 4.x, SSL bundles |
| Spring AI | spring-ai-upgrade | Spring AI 1.1 → 2.x with Spring Boot 4.1 and 4.2 |
| Apache Camel, Flowable | camel-code, flowable-code | Their versions for Spring Boot 3.5 and 4.2 |
| `@MockBean`, test slices, `TestRestTemplate` | spring-test-upgrade | 3.5 → 4.x |
| JUnit 4 or 5 | junit-upgrade | JUnit 6, which Spring Boot 4 brings |
| Testcontainers | testcontainers-upgrade | 1.x → 2.0 |
| WireMock, `@AutoConfigureWireMock` | wiremock-upgrade | The Jetty of Spring Boot, wiremock-spring-boot |
| A Dockerfile with `-Djarmode=layertools` | containers-build | Spring Boot 4 rejects it |
| Spring's `@Nullable`, `@NonNullApi` | jspecify-annotate | After the upgrade to 4.x, as its own change |

For each step:

1. **Prepare on the old version.** Do everything the guide lists under "Before". Build, test, commit.
2. **Search the project for each entry** in the guide and in the topic skills that apply. Report which ones apply before
   you change the version.
3. **Raise the version** together with Spring Cloud and the other tied libraries. Fix the compile errors.
4. **Find renamed properties.** Add `org.springframework.boot:spring-boot-properties-migrator` with runtime scope, start
   the application with each profile, and fix what it reports. Then remove it. Spring Boot ignores unknown properties
   silently, so this is the only warning you get. It does not see keys read with `@Value`, or properties of modules that
   are not on the classpath.
5. Run all tests, then start the application.
6. **Compare the behavior** with what you recorded in step 1. An auto-configuration that is missing in `conditions` is
   the most important sign.
7. Read the deprecation warnings and fix them now. Commit.

### OpenRewrite

OpenRewrite does much of the routine work. **Ask the user first:** newer recipes have their own license (Moderne Source
Available License). Run it without changing the build, and review the whole diff:

```bash
./mvnw org.openrewrite.maven:rewrite-maven-plugin:run \
  -Drewrite.recipeArtifactCoordinates=org.openrewrite.recipe:rewrite-spring:RELEASE \
  -Drewrite.activeRecipes=org.openrewrite.java.spring.boot3.UpgradeSpringBoot_3_5
```

`RELEASE` takes the last release on Maven Central; newer ones need an account and a Moderne subscription, see the
openrewrite-run skill.

The recipe for 4.0 is `org.openrewrite.java.spring.boot4.UpgradeSpringBoot_4_0`. `rewrite-spring` 6.37.1, the last on Maven
Central, has no recipe for 4.1 or newer. Tested with version 6.37.1 on a small 2.7
application:

- It changed imports, Jackson 3 classes, starters, renamed properties, `@MockBean` and most of the Security configuration.
- It left `extends WebSecurityConfigurerAdapter`, so the project did not compile. Convert that by hand first.
- It added `@Valid` in many places that do not need it. Remove those.
- The recipe for 4.0 also replaces Spring's `@Nullable` with the one from jspecify. Check varargs, see the guide.
- **It did not warn about changed behavior:** Hibernate sequences, trailing slashes, changed JSON. Use the guides for these.

## 4. Finish the step

Report: the old and new version, what you changed, every behavior that is different now, temporary settings and when
they can go, remaining deprecation warnings, and what was not checked. Continue with the next step only when the user
wants it.

New features are optional and come last, as their own change. Use `spring-boot-code` for that.

## Sources

- [Release notes and migration guides](https://github.com/spring-projects/spring-boot/wiki), with a configuration
  changelog for each version that lists all renamed properties
- [Spring Framework](https://github.com/spring-projects/spring-framework/wiki),
  [Spring Security](https://docs.spring.io/spring-security/reference/migration/index.html),
  [Hibernate](https://hibernate.org/orm/documentation/)

Read the release notes of the target version when a problem is not listed here. The guides list what affects typical
applications, not every change.
