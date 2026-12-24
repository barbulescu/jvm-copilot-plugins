# JVM plugins for GitHub Copilot

A plugin marketplace for GitHub Copilot CLI with skills for Java and Kotlin projects: the languages, Maven and Gradle,
Spring Boot, Spring Security, Spring testing, Spring JDBC and Spring Data JDBC, Spring HTTP clients, Kafka, observability with
Micrometer and OpenTelemetry, JUnit, Testcontainers, WireMock, ArchUnit, Konsist, detekt and JSpecify, immutable types, Apache Camel and
Flowable with their migration to plain Spring Boot, and a plugin that simplifies code and Maven dependencies.

| Plugin | What it does |
|---|---|
| [`java`](plugins/java) | Writes and reviews Java with the features its version supports, and upgrades Java step by step from 8 to 25 |
| [`kotlin`](plugins/kotlin) | Writes and reviews Kotlin with the features its version supports, and upgrades Kotlin step by step from 1.4 to 2.5 |
| [`maven`](plugins/maven) | Writes and reviews Maven builds and the Maven Wrapper with the practices the project's Maven version supports, finds the pitfalls that pass silently, and upgrades Maven step by step from 3.6 to 3.10 and 4.0 |
| [`gradle`](plugins/gradle) | Writes and reviews Gradle builds in the Kotlin and Groovy DSL and the Gradle Wrapper with the practices the project's Gradle version supports, finds the pitfalls that pass silently, and upgrades Gradle step by step from 6 to 9 |
| [`spring-boot`](plugins/spring-boot) | Writes and reviews Spring Boot code with the features its version supports, and upgrades Spring Boot step by step from 2.0 to 4.2 |
| [`spring-security`](plugins/spring-security) | Writes and reviews Spring Security configuration in Java and Kotlin with the features its version supports, including OAuth2, token exchange and caching, and upgrades Spring Security step by step from 5.x to 7.2 |
| [`junit`](plugins/junit) | Writes and reviews JUnit tests in Java and Kotlin with the features the project's version supports, and migrates from JUnit 4 to 5 and from 5 to 6 |
| [`wiremock`](plugins/wiremock) | Writes and reviews WireMock tests in Java and Kotlin with JUnit and Spring Boot, finds the pitfalls that pass silently, and upgrades WireMock from 2.x to 3.x, from Spring Cloud Contract WireMock, and toward 4.0 |
| [`testcontainers`](plugins/testcontainers) | Writes and reviews Testcontainers tests in Java and Kotlin with JUnit and Spring Boot, finds the pitfalls that pass silently or fail only in the whole suite, and upgrades Testcontainers to 1.21.4 and from 1.21 to 2.0 |
| [`spring-test`](plugins/spring-test) | Writes and reviews Spring tests in Java and Kotlin with the smallest test for each behavior and few application contexts, finds the pitfalls that pass silently or slow the suite, and upgrades from `@MockBean` to `@MockitoBean` and the tests from Spring Boot 3.5 to 4.x |
| [`spring-jdbc`](plugins/spring-jdbc) | Writes and reviews data access with Spring JDBC and Spring Data JDBC in Java and Kotlin with `JdbcClient` and aggregates, finds the pitfalls that lose data silently or fail only in production, and upgrades from `JdbcTemplate` to `JdbcClient` and from Spring Boot 3.5 to 4.x |
| [`spring-http-clients`](plugins/spring-http-clients) | Writes and reviews HTTP clients in Spring applications in Java and Kotlin with `RestClient`, HTTP interfaces and `WebClient`, finds the pitfalls that hang threads or send the wrong request silently, and upgrades from `RestTemplate` and Feign to `RestClient` and from Spring Boot 3.5 to 4.x |
| [`kafka`](plugins/kafka) | Writes and reviews Apache Kafka code in Spring applications in Java and Kotlin with `KafkaTemplate`, `@KafkaListener`, dead-letter topics and retry topics, finds the pitfalls that lose records or stop a consumer silently, and upgrades from Spring Boot 3.5 to 4.x with Spring for Apache Kafka 4 and kafka-clients 4 |
| [`observability`](plugins/observability) | Writes and reviews metrics, traces and log correlation in Spring Boot applications in Java and Kotlin with Micrometer, the Observation API, Micrometer Tracing and OpenTelemetry, finds the pitfalls that lose traces or flood the metrics backend silently, and upgrades from Spring Boot 3.5 to 4.x with the new starters and the renamed properties |
| [`archunit`](plugins/archunit) | Writes and reviews ArchUnit rules for Java and Kotlin that can really fail, and upgrades ArchUnit from 0.x to 1.5 |
| [`konsist`](plugins/konsist) | Writes and reviews Konsist tests for Kotlin that can really fail, and upgrades Konsist from 0.13 to 1.0 |
| [`detekt`](plugins/detekt) | Configures detekt 2.x so that its rules really run, writes custom rules, and upgrades from detekt 1.23 to 2.x |
| [`jspecify`](plugins/jspecify) | Adds JSpecify null-safety annotations package by package, or migrates to them from JSR-305, Spring and others, and verifies them with NullAway |
| [`spring-boot-devcontainer-ci`](plugins/spring-boot-devcontainer-ci) | Sets up a Podman/devpod devcontainer and a GitLab CI pipeline without Docker-in-Docker |
| [`simplify`](plugins/simplify) | Finds unused Maven dependencies and unused code, and simplifies Java and Kotlin code with the patterns its version supports, without changing what the code does |
| [`immutability`](plugins/immutability) | Writes and reviews immutable types in Java and Kotlin and uses them with Spring Boot, finds the pitfalls that let state change silently, and makes existing code immutable step by step: records, data classes, collections, configuration properties, caches, Jackson, Spring Data JDBC and JPA |
| [`apache-camel`](plugins/apache-camel) | Writes and reviews Apache Camel routes on Spring Boot, finds the defaults that lose or duplicate messages silently, and replaces the routes with plain Spring Boot one by one: `@Scheduled`, `RestClient`, `@Retryable`, `@JmsListener`, `@KafkaListener` and tables, with a test that checks the route and then its replacement |
| [`flowable`](plugins/flowable) | Writes and reviews Flowable BPMN processes on Spring Boot, finds the behavior that surprises in transactions, async jobs, variables and versions, and replaces the processes with plain Spring Boot one by one: the state in a table, `@Transactional` and `@Scheduled`, the instances that wait moved with SQL, and the engine's tables dropped |
| [`architecture-tests`](plugins/architecture-tests) | Recommends and adds ArchUnit, Konsist and detekt rules |

## Install

Add the marketplace once, then install the plugins you want:

```bash
copilot plugin marketplace add barbulescu/jvm-copilot-plugins
copilot plugin install jspecify@jvm-copilot-plugins
```

Then ask Copilot for the task, for example "add jspecify annotations to this module".

To update later:

```bash
copilot plugin marketplace update jvm-copilot-plugins
copilot plugin update --all
```

## Add a plugin

1. Create `plugins/<plugin>/plugin.json` and `plugins/<plugin>/skills/<skill>/SKILL.md`. The `name` in `SKILL.md`
   must match its folder.
2. List the plugin in `.github/plugin/marketplace.json` with the same name, version and description.
3. Run `kotlin scripts/validate.main.kts`.
4. Try it locally: `copilot plugin marketplace add "$PWD"`, then install the plugin from it.

When you change a plugin, raise its version in both files.

## Run the checks

The checks below are Kotlin scripts in `tests`. Run them from the repository root with the `kotlin` command of Kotlin 2.2 or
newer. A script runs on the JDK that `JAVA_HOME` names, so "with JDK 21 to 24" means, for example:

```bash
JAVA_HOME=/path/to/jdk-21 kotlin tests/gradle/VerifyGradle.main.kts
```

A script stops at once with a message when the JDK does not fit.

## Update `java`

After a change to the feature table or an example, run the check with JDK 25 or newer:

```bash
kotlin tests/java/VerifyFeatures.main.kts
```

It compiles each feature against every Java version from 8 up to the JDK you run it with, and compares the result with
`features.md`. To make it compile an example, start the Java block with `// release: <version>`.

## Update `kotlin`

After a change to the feature table or an example, run the check with JDK 17 to 24:

```bash
kotlin tests/kotlin/VerifyFeatures.main.kts
```

It downloads three Kotlin compilers from Maven Central, compiles each feature with every language version from 1.4 to 2.5,
and compares the result with `features.md`. To make it compile an example, start the Kotlin block with
`// kotlin: <version>`.

## Update `spring-boot`

After a change to the version table, the feature table or an example, run the check with JDK 21 or newer:

```bash
kotlin tests/spring-boot/VerifyVersions.main.kts
```

It reads the published Spring artifacts from Maven Central and compares them with the tables in the skills. It does not check the
behavior described in the guides. To make it compile an example, start the Java block with `// boot: <version>`.

## Update `spring-security`

After a change to the version table, the feature table or an example, run the check with JDK 21 or newer:

```bash
kotlin tests/spring-security/VerifyFeatures.main.kts
```

It reads the published Spring Security, Spring Authorization Server and Spring Boot artifacts from Maven Central, and compares
them with the tables in the skills and with what the upgrade guides call removed, new or changed in a patch. It compiles the Java
and Kotlin examples. It does not check the behavior described in the guides; the guides say which versions that was tested on.
To make it compile an example, start the block with `// security: <version>`, or `// security: <version> to <version>` for
code that only works up to a version.

## Update `junit`

After a change to the feature tables or an example, run the check with JDK 21 or newer:

```bash
kotlin tests/junit/VerifyFeatures.main.kts
```

It downloads JUnit 5.3 to 6.1 and a Kotlin compiler from Maven Central, compares the published classes with `features.md`, and
runs the tests in the examples. It does not check the behavior described in the guides. To make it run an example, start the Java
or Kotlin block with `// junit: <version>`.

## Update `wiremock`

After a change to a table or an example, run the check with JDK 21 or newer:

```bash
kotlin tests/wiremock/VerifyWireMock.main.kts
```

It reads WireMock, `wiremock-spring-boot`, Spring Cloud Contract and the Spring Cloud release trains from Maven Central and
compares them with the skills. It runs the examples in `patterns.md` on WireMock 3.13 and 4.0 beta, and a test for each
pitfall and upgrade entry on WireMock 2.35, 3.13 and 4.0 beta. Then it builds Spring Boot 3.5 and 4.2 projects with Maven: the
WireMock artifacts, the Spring Boot example, and Spring Cloud Contract next to WireMock 3. It also checks every link. It prints
a NOTE when a newer version is out. It downloads WireMock, JUnit, a Kotlin compiler and Maven into `$TMPDIR/verify-wiremock`,
with its own local Maven repository.

## Update `testcontainers`

After a change to a table or an example, run the check with JDK 21 or newer and a Docker environment:

```bash
kotlin tests/testcontainers/VerifyTestcontainers.main.kts
```

It reads Testcontainers and the Spring Boot BOMs from Maven Central and compares them with the skills, and it reads the
Testcontainers JARs: the module classes, their type parameters, constructors and deprecations, JUnit 4, the Ryuk image and the
Docker API version. Then it builds Maven projects: the examples in `patterns.md` in Java and Kotlin on Spring Boot 4.2 and 3.5
with Testcontainers 2.0 and 1.21, a probe for each pitfall on Spring Boot 3.3, 3.5 and 4.2, and the build and compile errors of
`to-2.0.md`. It also checks every link. It prints a NOTE when a newer version is out. It needs Docker, or Podman with
`DOCKER_HOST` set, and pulls `postgres:17-alpine`, `redis:7-alpine` and `nginx:1.29-alpine`. It downloads Maven into
`$TMPDIR/verify-testcontainers`, with its own local Maven repository.

## Update `spring-test`

After a change to a table or an example, run the check with JDK 21 or newer:

```bash
kotlin tests/spring-test/VerifySpringTest.main.kts
```

It reads the Spring Boot BOMs from Maven Central and compares them with the skills, and it reads the Spring Framework and
Spring Boot test JARs: the version in which each feature came, the packages of the test slices in Spring Boot 3.5, 4.0 and
4.2, the test starters, the annotation attributes and the deprecations. Then it builds Maven projects: the examples in
`patterns.md` in Java and Kotlin on Spring Boot 4.2 and 3.5, a probe for each pitfall and each change in behavior on Spring
Boot 3.5 and 4.2, and the compile errors of `to-4.0.md`. It also checks every link. It prints a NOTE when a newer version is
out. It downloads Maven into `$TMPDIR/verify-spring-test`, with its own local Maven repository.

## Update `spring-jdbc`

After a change to a table or an example, run the check with JDK 21 or newer and a Docker environment:

```bash
kotlin tests/spring-jdbc/VerifySpringJdbc.main.kts
```

It reads the Spring Boot and Spring Data BOMs from Maven Central and compares them with the skills, and it reads the Spring
JDBC, Spring Data JDBC and Spring Boot JARs: the version in which each feature came and the packages of Spring Boot 3.5,
4.0 and 4.2. Then it builds Maven projects against PostgreSQL in a container: the examples in `patterns.md` and
`to-jdbc-client.md` in Java and Kotlin on Spring Boot 4.2 and 3.5, a probe for each pitfall on Spring Boot 3.5 and 4.2,
and Flyway and Liquibase with and without their starters. It also checks every link. It prints a NOTE when a newer version
is out. It needs Docker, or Podman with `DOCKER_HOST` set, and pulls `postgres:17-alpine`. It downloads Maven into
`$TMPDIR/verify-spring-jdbc`, with its own local Maven repository.

## Update `spring-http-clients`

After a change to a table or an example, run the check with JDK 21 or newer:

```bash
kotlin tests/spring-http-clients/VerifySpringHttpClients.main.kts
```

It reads the Spring Boot BOMs from Maven Central and compares them with the skills, and it reads the Spring Framework and
Spring Boot JARs and their configuration metadata: the version in which each feature came, the properties and the
packages of Spring Boot 3.5, 4.0 and 4.2. Then it builds Maven projects: the examples in `patterns.md` and
`to-rest-client.md` in Java and Kotlin on Spring Boot 4.2 and 3.5, against `MockRestServiceServer` and WireMock, a probe
for each pitfall on Spring Boot 3.5 and 4.2 against a JDK `HttpServer`, and a probe for each change of the upgrade. It
also checks every link. It prints a NOTE when a newer version is out. It downloads Maven into
`$TMPDIR/verify-spring-http-clients`, with its own local Maven repository.

## Update `kafka`

After a change to a table or an example, run the check with JDK 21 or newer:

```bash
kotlin tests/kafka/VerifyKafka.main.kts
```

It reads the Spring Boot BOMs from Maven Central and compares them with the skills, and it reads the Spring for Apache
Kafka, kafka-clients and Spring Boot JARs: the version in which each feature came, the classes and the properties of
Spring Boot 3.5 and 4.2, and the defaults of the producer. Then it builds Maven projects against an embedded broker:
the examples in `patterns.md` in Java and Kotlin on Spring Boot 4.2 and 3.5, a probe for each pitfall on Spring Boot
3.5 and 4.2, and a probe for each change of the upgrade. It also checks every link. It prints a NOTE when a newer
version is out. It downloads Maven into `$TMPDIR/verify-kafka`, with its own local Maven repository.

## Update `observability`

After a change to a table or an example, run the check with JDK 21 or newer:

```bash
kotlin tests/observability/VerifyObservability.main.kts
```

It reads the Spring Boot BOMs from Maven Central and compares them with the skills, and it reads the Spring Boot JARs
and POMs: the version in which each feature came, the classes, the starters and the properties of Spring Boot 3.5 and
4.2. Then it builds Maven projects: the examples in `patterns.md` in Java and Kotlin on Spring Boot 4.2 and 3.5, a
probe for each pitfall on Spring Boot 3.5 and 4.2, and a probe for each change of the upgrade. It also checks every
link. It prints a NOTE when a newer version is out. It downloads Maven into `$TMPDIR/verify-observability`, with its
own local Maven repository.

## Update `archunit`

After a change to the feature tables or an example, run the check with JDK 21 or newer:

```bash
kotlin tests/archunit/VerifyFeatures.main.kts
```

It downloads ArchUnit 0.22 to 1.5 from Maven Central, compares the published classes with `features.md`, and checks which Java
versions each one can read. It runs the rules in the examples twice: they must pass for clean code, and each one must fail for
broken code. It does not check the behavior described in the guides. To make it run an example, start the Java block with
`// archunit: <version>`.

## Update `konsist`

After a change to the feature tables or an example, run the check with JDK 21 or newer:

```bash
kotlin tests/konsist/VerifyFeatures.main.kts
```

It downloads Konsist 0.15 to 1.0 from Maven Central and compares the published classes with `features.md`. It compiles the examples
with each Konsist version from the marked one on, and runs the tests twice: they must pass for clean code, and each one must fail for
broken code. To make it run an example, start the Kotlin block with `// konsist: <version>`.

## Update `detekt`

After a change to a table for `detekt.yml` or an example, run the check with JDK 21 or newer:

```bash
kotlin tests/detekt/VerifyConfig.main.kts
```

It compares the tables in `to-2.0.md` with the default configurations of detekt 1.23.8 and 2.0.0-alpha.8. It runs the YAML examples
and the custom rules: each active rule must report something for broken code, and nothing for clean code. To make it run an example,
start the block with `# detekt: 2` or `// detekt: 2`. For a new version of detekt, change the versions and checksums in the file.

## Update `simplify`

After a change to a table or an example, run the three checks. The first runs on JDK 21 or newer, the second needs JDK 25 or
newer, and the third JDK 21 to 24, because the Kotlin 1.9 compiler fails on 25:

```bash
kotlin tests/simplify/VerifyDependencies.main.kts
kotlin tests/simplify/VerifyJava.main.kts
kotlin tests/simplify/VerifyKotlin.main.kts
```

`VerifyDependencies` reads the published maven-dependency-plugin, ASM, Spring Boot and OpenRewrite artifacts from Maven Central,
and compares them with the tables in `simplify-dependencies`: which Java versions each plugin version reads, which Spring Boot
parent manages it, and when each parameter came. It does not run Maven; the analysis results in the skill say which versions they
were tested on.

`VerifyJava` compiles a probe for each row of the pattern tables in `java.md` and `libraries.md` with `--release` of the "Since"
column and of the release before: the first must compile and the second must not. It runs each entry in "Behaves differently" and
compares the result, with Guava, Commons Lang and Commons IO for the library rows. It also checks the OpenRewrite recipes, PMD rules
and Error Prone checks that the skill names. To make it compile an example, start the Java block with `// java: <release>`.

`VerifyKotlin` does the same for `kotlin.md` and the Kotlin rows of `libraries.md`, with each language version from 1.4 to 2.5,
and runs the claims with a Turkish default locale. It checks the compiler warnings for unused code and the detekt rules. For a new
library or compiler version, change the versions and checksums in the files.

## Update `immutability`

After a change to a table or an example, run the check with JDK 25 or newer:

```bash
kotlin tests/immutability/VerifyImmutability.main.kts
```

It reads the Spring Boot BOMs and the Kotlin standard library from Maven Central, and JEP 500 and the Jackson 3 migration guide,
and compares them with the skills. It compiles a probe for each Java feature with `--release` of its version and of the one
before. Then it builds Maven projects: plain Java with Lombok and plain Kotlin with the examples in `patterns.md` and a probe for
each pitfall, and Spring Boot 3.5 and 4.2 projects on H2 with the Spring examples and probes, also without `-parameters`, without
`jackson-module-kotlin`, and with JPA. It runs the search of `immutability-refactor` on samples and checks every link. It prints a
NOTE when a newer version is out. It needs no Docker. It downloads Maven into `$TMPDIR/verify-immutability`, with its own local
Maven repository.

## Update `apache-camel`

After a change to a table or an example, run the check with JDK 21:

```bash
JAVA_HOME=/path/to/jdk-21 kotlin tests/apache-camel/VerifyApacheCamel.main.kts
```

It reads the Camel releases and the Spring Boot version of each line from Maven Central, and the supported Java versions and LTS
lines from the Camel release notes, and compares them with the version table. Then it builds Maven projects for Camel 4.18 on
Spring Boot 3.5 and Camel 4.24 on Spring Boot 4.2: the routes in `examples.md` with a probe for each pitfall, the replacements
without Camel with a probe for each difference, and an application without a web server, run with and without the run controller
and on virtual threads. It runs the search of `camel-to-spring-boot` on samples and checks every link. It prints a NOTE when a
newer version is out. It needs no Docker: the brokers are the embedded Artemis of Spring Boot and the embedded Kafka of
`spring-kafka-test`. It downloads Maven into `$TMPDIR/verify-apache-camel`, with its own local Maven repository.

## Update `flowable`

After a change to a table, a query or an example, run the check with JDK 21:

```bash
JAVA_HOME=/path/to/jdk-21 kotlin tests/flowable/VerifyFlowable.main.kts
```

It reads the Flowable releases and the Spring Boot and Java versions they are built on from Maven Central, and compares them
with the version table. Then it builds Maven projects for Flowable 7.2 on Spring Boot 3.5 and Flowable 8.0 on Spring Boot 4.2,
on H2: a probe for each pitfall, with the queries of `inventory.md` on running instances; the full starter, to count and drop its
tables; and the process in `examples.md` with its tests, its replacement, and the SQL that moves the instances that wait, and the
replacement once more without Flowable. It runs the searches of `flowable-to-spring-boot` and checks every link. It prints a
NOTE when a newer version is out. It needs no Docker. It downloads Maven into `$TMPDIR/verify-flowable`, with its own local
Maven repository.

## Update `maven`

After a change to a table or an example, run the check with JDK 21 or newer:

```bash
kotlin tests/maven/VerifyMaven.main.kts
```

It reads Maven and its plugins from Maven Central and compares them with the skills: the Java each Maven version needs, the
plugin versions Maven uses when the POM names none, and the Maven version each plugin needs. Then it runs real builds with
Maven 3.6 to 4.0: the complete POM in `pom.md`, each pitfall, the upgrade steps and the wrapper. It also checks every link. It
prints a NOTE when a newer Maven or plugin is out; for a new version, change the versions at the top of the file and in the
skills. It downloads about 80 MB of Maven distributions into `$TMPDIR/verify-maven`, with its own local repository.

## Update `gradle`

Run the check with JDK 21 to 24, because Gradle 8.14 does not run on newer Java:

```bash
kotlin tests/gradle/VerifyGradle.main.kts
```

It compares the skills with the Gradle versions, the compatibility matrix, the upgrade guides and the release notes, and checks
every link. Then it runs real builds with Gradle 8.14 and 9.9: the complete build in `practices.md`, twice for the
configuration cache, each pitfall, the changes of the step to Gradle 9, and the wrapper. Gradle 6.9 and 7.6 need an older JDK;
the entries tested on them say so, and the check does not repeat them. It downloads about 260 MB of Gradle distributions into
`$TMPDIR/verify-gradle`, uses its own Gradle user home there, and stops its daemons at the end.

## Update `architecture-tests`

Its skill is a copy from [archtests](https://github.com/barbulescu/archtests), taken at commit
[`1bb3719`](https://github.com/barbulescu/archtests/tree/1bb371989ffafba84b341900945d4f850fc07722/skills/architecture-tests). Change it there, then
copy `skills/architecture-tests` here again, update this commit and raise the plugin version.

## License

[Apache-2.0](LICENSE)
