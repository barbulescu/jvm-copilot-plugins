# JVM plugins for GitHub Copilot

A plugin marketplace for GitHub Copilot CLI with skills for Java and Kotlin projects: the languages, Maven and Gradle,
Spring Boot, Spring Security, cryptography, TLS with SSL bundles, Java Flight Recorder, Spring testing, Spring JDBC and Spring Data JDBC, Spring HTTP clients, Kafka,
observability with Micrometer and OpenTelemetry, JUnit, Testcontainers, WireMock, ArchUnit, Konsist, detekt and
JSpecify, immutable types, Apache Camel and Flowable with their migration to plain Spring Boot, OpenRewrite, mutation
testing with PIT, GitLab CI/CD pipelines, assessing and improving legacy designs, and a plugin that simplifies code and Maven dependencies.

| Plugin | What it does |
|---|---|
| [`java`](plugins/java) | Writes and reviews Java with the features its version supports, and upgrades Java step by step from 8 to 25 |
| [`kotlin`](plugins/kotlin) | Writes and reviews Kotlin with the features its version supports, and upgrades Kotlin step by step from 1.4 to 2.5 |
| [`ksp`](plugins/ksp) | Writes and reviews KSP2 symbol processors and their Gradle or Maven setup, tests them with kctfork, the KSP2 entry point and Gradle TestKit, finds the traps that generate nothing or lose output in incremental builds, and upgrades from kapt and KSP1 to KSP 2.3 |
| [`maven`](plugins/maven) | Writes and reviews Maven builds and the Maven Wrapper with the practices the project's Maven version supports, finds the pitfalls that pass silently, and upgrades Maven step by step from 3.6 to 3.10 and 4.0 |
| [`gradle`](plugins/gradle) | Writes and reviews Gradle builds in the Kotlin and Groovy DSL and the Gradle Wrapper with the practices the project's Gradle version supports, finds the pitfalls that pass silently, and upgrades Gradle step by step from 6 to 9 |
| [`spring-boot`](plugins/spring-boot) | Writes and reviews Spring Boot code with the features its version supports, and upgrades Spring Boot step by step from 2.0 to 4.2 |
| [`spring-security`](plugins/spring-security) | Writes and reviews Spring Security configuration in Java and Kotlin with the features its version supports, including OAuth2, client credentials and token exchange (on-behalf-of) from `RestClient`, `WebClient` and HTTP interfaces, tests with tokens signed by a key pair in memory, and caching, finds the traps that fetch a token on every request or send none, and upgrades Spring Security step by step from 5.x to 7.2 |
| [`crypto`](plugins/crypto) | Writes and reviews encryption, keys, hashing, password hashing, signatures and secure randomness with the JCA of JDK 8 to 25 and Spring Security Crypto, finds the misuses that run without an error and still leak, and fixes them in legacy code without losing the ciphertexts, password hashes and tokens already stored |
| [`ssl`](plugins/ssl) | Configures TLS in Spring Boot with SSL bundles in Java and Kotlin: keystores and truststores in PKCS12 and PEM, HTTPS servers and mutual TLS, `RestClient`, `WebClient`, HTTP interfaces, Kafka, Redis and the other connections, certificates that rotate without a restart and expire visibly, finds the settings that let clients in without a certificate or keep an old one without an error, and moves trust-all code, `javax.net.ssl` properties and `server.ssl` key stores to bundles and from Spring Boot 3.5 to 4.x |
| [`jfr`](plugins/jfr) | Records Java Flight Recorder data on JDK 8 to 25 so that it survives a restart, a SIGKILL and a container, with the settings that catch short locks and exceptions and without the secrets of the environment, writes custom events in Java and Kotlin with the field types, units and names that JFR keeps, records Spring startup steps and tests events, and analyses recordings by question with `jfr view`, `jfr print`, `jfr scrub` and `RecordingFile` |
| [`junit`](plugins/junit) | Writes and reviews JUnit tests in Java and Kotlin with the features the project's version supports, and migrates from JUnit 4 to 5 and from 5 to 6 |
| [`wiremock`](plugins/wiremock) | Writes and reviews WireMock tests in Java and Kotlin with JUnit and Spring Boot, finds the pitfalls that pass silently, and upgrades WireMock from 2.x to 3.x, from Spring Cloud Contract WireMock, and toward 4.0 |
| [`testcontainers`](plugins/testcontainers) | Writes and reviews Testcontainers tests in Java and Kotlin with JUnit and Spring Boot, finds the pitfalls that pass silently or fail only in the whole suite, and upgrades Testcontainers to 1.21.4 and from 1.21 to 2.0 |
| [`spring-test`](plugins/spring-test) | Writes and reviews Spring tests in Java and Kotlin with the smallest test for each behavior and few application contexts, adds Spring Boot tests step by step to legacy applications whose context does not start without their database, downstream services or middleware, finds the pitfalls that pass silently or slow the suite, and upgrades from `@MockBean` to `@MockitoBean` and the tests from Spring Boot 3.5 to 4.x |
| [`spring-jdbc`](plugins/spring-jdbc) | Writes and reviews data access with Spring JDBC and Spring Data JDBC in Java and Kotlin with `JdbcClient` and aggregates, finds the pitfalls that lose data silently or fail only in production, checks at startup the grants, columns and sequences of each statement on PostgreSQL without writing a row, and upgrades from `JdbcTemplate` to `JdbcClient` and from Spring Boot 3.5 to 4.x |
| [`spring-http-clients`](plugins/spring-http-clients) | Writes and reviews HTTP clients in Spring applications in Java and Kotlin with `RestClient`, HTTP interfaces and `WebClient`, finds the pitfalls that hang threads or send the wrong request silently, checks at startup the token, the scopes and the OpenAPI contract of each API without calling a write, and upgrades from `RestTemplate` and Feign to `RestClient` and from Spring Boot 3.5 to 4.x |
| [`kafka`](plugins/kafka) | Writes and reviews Apache Kafka code in Spring applications in Java and Kotlin with `KafkaTemplate`, `@KafkaListener`, dead-letter topics and retry topics, finds the pitfalls that lose records or stop a consumer silently, checks at startup the ACLs, topics and schema registry subjects without sending a record, and upgrades from Spring Boot 3.5 to 4.x with Spring for Apache Kafka 4 and kafka-clients 4 |
| [`observability`](plugins/observability) | Writes and reviews metrics, traces and log correlation in Spring Boot applications in Java and Kotlin with Micrometer, the Observation API, Micrometer Tracing and OpenTelemetry, finds the pitfalls that lose traces or flood the metrics backend silently, and upgrades from Spring Boot 3.5 to 4.x with the new starters and the renamed properties |
| [`archunit`](plugins/archunit) | Writes and reviews ArchUnit rules for Java and Kotlin that can really fail, and upgrades ArchUnit from 0.x to 1.5 |
| [`konsist`](plugins/konsist) | Writes and reviews Konsist tests for Kotlin that can really fail, and upgrades Konsist from 0.13 to 1.0 |
| [`detekt`](plugins/detekt) | Configures detekt 2.x so that its rules really run, writes custom rules, and upgrades from detekt 1.23 to 2.x |
| [`jspecify`](plugins/jspecify) | Adds JSpecify null-safety annotations package by package, or migrates to them from JSR-305, Spring and others, and verifies them with NullAway |
| [`spring-boot-devcontainer-ci`](plugins/spring-boot-devcontainer-ci) | Sets up a Podman/devpod devcontainer and a GitLab CI pipeline without Docker-in-Docker |
| [`gitlab-ci`](plugins/gitlab-ci) | Writes and reviews GitLab CI/CD pipelines for self-managed GitLab 17 and 18 with Kubernetes and shell runners, choosing the simplest feature for each need, finds the traps that run a pipeline twice, lose the cache or pass silently, and tests pipelines with `glab ci lint`, a dry run and a scratch merge request |
| [`simplify`](plugins/simplify) | Finds unused Maven dependencies and unused code, and simplifies Java and Kotlin code with the patterns its version supports, without changing what the code does |
| [`immutability`](plugins/immutability) | Writes and reviews immutable types in Java and Kotlin and uses them with Spring Boot, finds the pitfalls that let state change silently, and makes existing code immutable step by step: records, data classes, collections, configuration properties, caches, Jackson and Spring Data JDBC |
| [`apache-camel`](plugins/apache-camel) | Writes and reviews Apache Camel routes on Spring Boot, finds the defaults that lose or duplicate messages silently, and replaces the routes with plain Spring Boot one by one: `@Scheduled`, `RestClient`, `@Retryable`, `@JmsListener`, `@KafkaListener` and tables, with a test that checks the route and then its replacement |
| [`flowable`](plugins/flowable) | Writes and reviews Flowable BPMN processes on Spring Boot, finds the behavior that surprises in transactions, async jobs, variables and versions, and replaces the processes with plain Spring Boot one by one: the state in a table, `@Transactional` and `@Scheduled`, the instances that wait moved with SQL, and the engine's tables dropped |
| [`openrewrite`](plugins/openrewrite) | Runs OpenRewrite recipes on Maven and Gradle projects once or in CI, knows which releases resolve since they left Maven Central and what the licenses allow, and writes and tests your own recipes: declarative, Refaster and Java with `RewriteTest` |
| [`pitest`](plugins/pitest) | Sets up and runs PIT mutation testing in Maven and Gradle for the project's JUnit and Java version, on legacy code one package at a time with a threshold in CI, and writes the tests that kill the surviving mutants, in Java and Kotlin |
| [`clean-design`](plugins/clean-design) | Assesses the design of legacy Java and Kotlin applications with git hotspots, package cycles from jdeps and ArchUnit's coupling metrics, then improves it step by step without changing behavior: breaks cycles, pulls rules into pure functions, replaces static state, splits god classes, and grows a modular monolith that Spring Modulith verifies |
| [`approval-testing`](plugins/approval-testing) | Writes approval and snapshot tests in Java and Kotlin with ApprovalTests and Selfie, pins the output of legacy code as a golden master before a refactoring with inputs chosen from its conditions, keeps CI read-only, and checks with PIT that the golden master notices changes |
| [`flyway`](plugins/flyway) | Sets up Flyway in Spring Boot, Maven and Gradle and writes migrations that deploy without downtime, finds the PostgreSQL traps such as `create index concurrently` waiting forever on Flyway's lock, brings an existing database under Flyway with a baseline, and upgrades from Flyway 8 to 13 and Spring Boot 2.7 to 4.x |
| [`coverage`](plugins/coverage) | Sets up JaCoCo and Kover in Maven and Gradle so that unit and integration tests in all modules count and the threshold really fails the build, finds the traps that drop the agent or match nothing silently, and uses coverage on legacy code to rank the risky untested classes and raise the threshold step by step |
| [`resilience`](plugins/resilience) | Writes and reviews retries, circuit breakers, concurrency limits and fallbacks in Spring Boot with Spring Framework 7, Resilience4j and Spring Retry, with tests that count the calls, finds the traps that switch them off silently, and upgrades from Spring Retry and from Spring Boot 3.5 to 4.x |
| [`spring-cache`](plugins/spring-cache) | Writes and reviews caching with Spring and Caffeine: explicit keys, a size and a time to live for each cache, `sync` against stampedes, async results and `suspend` functions, evictions after the commit, metrics and tests that count the calls, finds the traps that cache nothing or return another method's value, and upgrades from Spring Boot 3.5 and from hand-made, Guava and Ehcache 2 caches |
| [`spring-web`](plugins/spring-web) | Writes and reviews REST controllers with Spring MVC: records, status codes, validation with the field errors in problem details, API versioning and CORS, finds the defaults that answer 200, 400 or 500 where nobody expects it, and upgrades the web layer from Spring Boot 2.7 and 3.5 to 4.x |
| [`spring-webflux`](plugins/spring-webflux) | Writes and reviews reactive APIs with Spring WebFlux and Kotlin coroutines, finds the code that blocks the event loop, never runs or loses its errors, upgrades from Spring Boot 3.5 to 4.x, and moves applications back to Spring MVC with virtual threads one step at a time |
| [`containers`](plugins/containers) | Builds images for JVM applications with a layered Dockerfile and an AOT cache or with Jib, and runs the JVM well in containers: heap and GC under limits, signals and PID 1, graceful shutdown and health probes |
| [`opentelemetry`](plugins/opentelemetry) | Adds OpenTelemetry to JVM applications with the Java agent, the Spring Boot starter or the SDK and a Collector, finds the port, protocol and flush traps that send nothing without an error, and upgrades the agent from 1.x to 2.x with the renamed attributes and metrics |
| [`grafana-lgtm`](plugins/grafana-lgtm) | Runs Grafana's LGTM stack for Spring Boot locally and in tests with Testcontainers, makes metrics, traces and logs arrive there, loads dashboards and alert rules as code, and writes PromQL, LogQL and TraceQL with the names that Spring Boot and the OpenTelemetry agent send |
| [`spring-ai`](plugins/spring-ai) | Writes and reviews Spring AI 2.1 in Kotlin: chat clients, structured output into data classes, tools, MCP server tools, streaming into a `Flow`, session memory and tests without a model, finds the Kotlin traps that change the JSON schema or fail every tool call without an error, and upgrades from Spring AI 1.1 to 2.0 and 2.1 |
| [`embabel`](plugins/embabel) | Writes and reviews Embabel Agent 1.5 agents in Kotlin: actions that the planner chains by type, typed model calls with validation, tools, goals over MCP and tests without a model, finds the Kotlin traps that leave a plan stuck or fail every tool call, and compares Embabel with Spring AI in features, recommended usage and maturity |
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

After a change to `run-catching.md`, run its check with JDK 17 or newer:

```bash
kotlin tests/kotlin/VerifyRunCatching.main.kts
```

It compiles a probe for each row with Kotlin 2.5 and runs it with kotlinx.coroutines, with the fix of the row where it has
one, and compiles an unused `runCatching` with Kotlin 2.2 and 2.5 for the warning.

After a change to `coroutines.md`, run its check with JDK 17 or newer:

```bash
kotlin tests/kotlin/VerifyCoroutines.main.kts
```

It compiles a probe for each row with Kotlin 2.5 against kotlinx.coroutines 1.8.1 and 1.11.0, the versions of Spring Boot
3.5 and 4.2, runs it with the fix of the row, and compares both with the table.

After a change to `context-parameters.md`, run its check with JDK 17 or newer:

```bash
kotlin tests/kotlin/VerifyContextParameters.main.kts
```

It compiles and runs a probe for each trap with Kotlin 2.4.21 and 2.5.0, compiles the rules that end in a compiler error,
and compiles context receivers and context parameters with 2.2.21, 2.3.21, 2.4.21 and 2.5.0 for the migration table.

After a change to `expression-bodies.md`, run its check with JDK 17 or newer:

```bash
kotlin tests/kotlin/VerifyExpressionBodies.main.kts
```

It compiles and runs a probe for each trap with Kotlin 2.2.21 and 2.5.0, compiles the callers that each fix stops, and
compiles the inferred and the declared return types with `-Xexplicit-api=strict`.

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

After a change to `coroutines.md`, run its check with JDK 25 and JDK 21 in `JAVA_HOME_21_X64` or `~/.sdkman`:

```bash
kotlin tests/spring-security/VerifyCoroutines.main.kts
```

It builds a Kotlin MVC application with `suspend` handlers, HTTP Basic and method security on Spring Boot 3.5 and 4.2, with
`SecurityContextElement` as the page shows it, and calls it as users with and without the role: without context propagation,
with it, and on 4.2 also without `spring-boot-reactor`. It compares each row with what the application did.

## Update `crypto`

After a change to a version, an example or a pitfall, run the check with JDK 25:

```bash
kotlin tests/crypto/VerifyCrypto.main.kts
```

It needs JDK 8, 11, 17 and 21 as well, from `JAVA_HOME_<n>_X64` or `~/.sdkman/candidates/java`. It reads the providers
of each JDK for the table of versions, and runs a probe for each pitfall on the JDKs that its row names, in Kotlin with
the `kotlin` command, and with Spring Security Crypto 6.5 and 7.2, whose releases it reads with `javap`. It compiles the
examples of `patterns.md` and `migrations.md`, runs their tests with JUnit and a driver that uses each of them on JDK 25
and, for the Java 8 ones, on JDK 8, and checks that the Kotlin and the Java `Aead` read each other's messages. It runs the
grep commands of `migrations.md` on code with each misuse and on the examples, and SpotBugs with find-sec-bugs in Maven
as `crypto-legacy` configures it. It compares the versions with Maven Central and the Spring Boot BOMs, checks every
link, and prints a NOTE when a newer Spring Security Crypto, Bouncy Castle, SpotBugs plugin or find-sec-bugs is out. It
needs no Docker. It downloads Maven into `$TMPDIR/verify-crypto`, with its own local Maven repository.

## Update `ssl`

After a change to a version, a property, an example or a pitfall, run the check with JDK 21 or newer:

```bash
kotlin tests/ssl/VerifySsl.main.kts
```

It reads the configuration metadata and the classes of Spring Boot 3.0 to 4.2 from Maven Central and compares them with
the version of each feature and with every property and YAML key that the skills name. It makes certificates with
`keytool` and runs a probe for each pitfall on Spring Boot 3.5 and 4.2: Tomcat with mutual TLS, the `RestClient` of
Spring Boot on the JDK client and on Apache HttpClient against JDK HTTPS servers, bundles that reload from files and from
the symbolic links of a Kubernetes secret, the `ssl` health and the metric `ssl.chain.expiry`, and the TLS settings of
Kafka, Redis, RabbitMQ and MongoDB without their servers. It builds the examples in Java and Kotlin with the certificates
that the script of `certificates.md` makes, runs the other commands of `certificates.md`, the openssl ones only with
OpenSSL 3, and the grep of `ssl-upgrade` on legacy code, and checks every link. It needs no Docker. It downloads Maven
into `$TMPDIR/verify-ssl`, with its own local Maven repository.

## Update `jfr`

After a change to a JDK, a setting, an example or a pitfall, run the check with JDK 25:

```bash
kotlin tests/jfr/VerifyJfr.main.kts
```

It needs JDK 8, 11, 17 and 21 as well, from `JAVA_HOME_<n>_X64` or `~/.sdkman/candidates/java`, and the `kotlin` and
`kotlinc` commands. It fills the table of JDK versions of `jfr-record` from probes on each JDK, reads `default.jfc`,
`profile.jfc` and `jfr help configure` for the settings, and runs a probe for each pitfall on the JDKs that its row
names: what a JVM writes at exit, after SIGTERM, SIGKILL and `ExitOnOutOfMemoryError`, typos in options, thresholds,
stack depth, the secrets in a recording, a jlink image without `jdk.jfr` and the tools of the Temurin 25 JRE, which it
downloads once a week. It runs the commands of the skills, with `jcmd` against running JVMs, compiles and runs the
custom events of `patterns.md` with their JUnit tests on JDK 8 and 25 and in Kotlin, records the startup of Spring Boot
3.5 and 4.2 in Java and Kotlin, and runs every recipe of `jfr-analyze` on recordings of a workload with a known hot
method, allocation site, lock, socket read, exceptions, leak and pinned virtual thread. CPU-time sampling is checked as
recorded on Linux and as refused elsewhere. It checks every link, with `curl` for bugs.openjdk.org, which refuses the
Java HTTP client. It needs no Docker. It downloads Maven into `$TMPDIR/verify-jfr`, with its own local Maven repository.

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

After a change to `spring-test-legacy`, run its check with JDK 21 and Docker, or Podman with `DOCKER_HOST` set:

```bash
kotlin tests/spring-test/VerifyLegacy.main.kts
```

It reads from the Spring Boot JARs the version in which each fix of the skill came and the configuration properties of
each version. Then it builds a legacy application whose context does not start in a test - Postgres with Flyway, a remote
call in `@PostConstruct`, a Kafka and a JMS listener on hosts that do not resolve, a scheduled job, a startup runner and
configuration on the main class - and runs each step of `steps.md` on it on Spring Boot 3.5 and 4.2, and the steps for 2.7
on 2.7, comparing the root cause or the log with the skill. It runs a probe for each pitfall and the final tests in Java
and Kotlin, and checks every link. It downloads Maven into `$TMPDIR/verify-legacy`, with its own local Maven repository.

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

After a change to `coroutines.md`, run its check with JDK 25 and JDK 21 in `JAVA_HOME_21_X64` or `~/.sdkman`, and Docker:

```bash
kotlin tests/spring-jdbc/VerifyCoroutines.main.kts
```

It tests a Kotlin application on Spring Boot 3.5 and 4.2 against PostgreSQL: `@Transactional` on `suspend` functions,
statements on other threads inside a transaction, calls to other services inside and outside a transaction with a pool of
2 connections, and a second `DataSource` with and without `defaultCandidate`. It builds the code blocks of the page as they
are, and reads `Bean.class` of Spring Framework 6.1 and 6.2 for `defaultCandidate`.

After a change to `spring-jdbc-dry-run`, run its check with JDK 21 or newer and docker or podman:

```bash
kotlin tests/spring-jdbc/VerifyJdbcDryRun.main.kts
```

It starts PostgreSQL 19 and 15 in containers, with a user for each gap: no `INSERT`, no `USAGE` on a sequence, a
read-only user, privileges through a group role, and databases with a renamed column or a new `NOT NULL` column. It
probes the traps with plain JDBC on both versions: `has_table_privilege` with two privileges, `getTablePrivileges` and
group roles, a describe without the privilege, `EXPLAIN` for a read-only user, the sequence and the deferred foreign key
of a rolled-back insert, and a lock without `lock_timeout`. Then it builds the startup check of `startup-check.md` in
Kotlin and Java on Spring Boot 4.2 and 3.5, runs the application once for each row of the table in `SKILL.md`, compares
the log with the skill, and checks that no row was written and no sequence used. It checks every link, and prints a NOTE
when a newer Spring Boot or PostgreSQL is out. It downloads Maven into `$TMPDIR/verify-jdbc-dry-run`, with its own local
Maven repository.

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

After a change to `coroutines.md`, run its check with JDK 25 and JDK 21 in `JAVA_HOME_21_X64` or `~/.sdkman`:

```bash
kotlin tests/spring-http-clients/VerifyCoroutines.main.kts
```

It calls a JDK `HttpServer` that answers after 2 seconds from coroutines with a timeout of 300 ms, in Kotlin on Spring Boot
3.5 and 4.2: `RestClient` with Reactor Netty, Apache HttpClient 5, the JDK client and `SimpleClientHttpRequestFactory`,
`WebClient`, and HTTP interfaces with `suspend` methods. It compares each row with the time and the exception of the call.

After a change to `spring-http-clients-dry-run`, run its check with JDK 21 or newer:

```bash
kotlin tests/spring-http-clients/VerifyHttpDryRun.main.kts
```

It builds the startup check of `startup-check.md` in Kotlin and Java on Spring Boot 4.2 and 3.5. Its test starts, in one
JVM, Spring Authorization Server, an orders API as a resource server with method security and an OpenAPI document, and
a fake token endpoint. It runs the application once for each row of the table in `SKILL.md`: a wrong secret, scope or
audience, a token endpoint or an API that does not answer, a wrong base URL, and an OpenAPI document with a field or an
operation that changed, and compares the log with the skill. It also probes the traps: an invalid body that gets 400
without the permission, the token client of Spring Security without a read timeout, and that the checks store nothing.
It needs no Docker. It checks every link. It downloads Maven into `$TMPDIR/verify-http-dry-run`, with its own local
Maven repository.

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

After a change to `kafka-dry-run`, run its check with JDK 21 or newer and docker or podman:

```bash
kotlin tests/kafka/VerifyKafkaDryRun.main.kts
```

It starts Apache Kafka 4.4 with SASL/PLAIN logins and ACLs, and Confluent Schema Registry 8.4, creates topics, ACLs and
schemas, and builds the startup check of `startup-check.md` in Kotlin and Java, on Spring Boot 4.2 with Confluent 8.4 and
on Spring Boot 3.5 with Confluent 7.9. It runs the application once for each row of the table in `SKILL.md`: a wrong
password, a missing topic, ACL or schema, an old version that the read schema cannot read, a schema with a reference, a
broker or registry that does not answer, and a listener without a permission, and compares the log with the skill. It
also reads the defaults of the registry client from its JARs and checks every link. It prints a NOTE when a newer
Confluent version is out. It downloads Maven into `$TMPDIR/verify-kafka-dry-run`, with its own local Maven repository.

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

After a change to `coroutines.md`, run its check with JDK 21 or newer:

```bash
kotlin tests/detekt/VerifyCoroutines.main.kts
```

It compares the table with the coroutines rule set of detekt 2.0.0-alpha.8, and runs detekt on code that breaks each rule and on
code that follows them: with each rule on, with the default configuration and with the YAML block that starts with
`# detekt: coroutines`, in light and full mode. Each rule must report the line that breaks it.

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
each pitfall, and Spring Boot 3.5 and 4.2 projects on H2 with the Spring examples and probes, also without `-parameters` and without
`jackson-module-kotlin`. It runs the search of `immutability-refactor` on samples and checks every link. It prints a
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

## Update `openrewrite`

After a change to a table, a command or an example, run the check with JDK 25:

```bash
kotlin tests/openrewrite/VerifyOpenRewrite.main.kts
```

It reads from Maven Central and the Gradle Plugin Portal which OpenRewrite releases are public and which of them resolve
without an account, their licenses and the parameters of the Maven plugin, and checks that the Code Genome Project
repository asks for credentials. Then it builds a sample project with Java and Kotlin sources for Maven and for Gradle,
and runs on it the commands, the init script and the build configurations of `openrewrite-run`, with a probe for each
pitfall. It builds the recipe module of `openrewrite-recipes` with its tests and a probe for each mistake, and runs the
module's recipe on the sample from its coordinates. It checks every link and prints a NOTE when a newer version is out. It
needs no Docker and no account. It downloads Maven and Gradle into `$TMPDIR/verify-openrewrite`, with its own local Maven
repository and Gradle home.

After a change to an OpenRewrite recipe in any skill, run the second check with any JDK from 17:

```bash
kotlin tests/openrewrite/VerifyRecipeNames.main.kts
```

It reads the newest release of each recipe module on Maven Central, which is what a command with `RELEASE` takes, and
checks every recipe that a skill names: that it exists, that its command names the module that has it, that the recipes
said to include others do, that the versions named as tested exist, and the licenses. It prints a NOTE when a module has
a newer release than the one a skill names.

## Update `pitest`

After a change to a version, a setup block, a pitfall or an example, run the check with JDK 25:

```bash
kotlin tests/pitest/VerifyPitest.main.kts
```

It reads from Maven Central and the Gradle Plugin Portal the newest releases of PIT, its JUnit plugin and the Gradle
plugin, the Java version that each PIT line is compiled for, and the parameters of the Maven plugin. Then it runs PIT on
sample projects in Java and Kotlin with the setup blocks and commands of `pitest-run`, for Maven and for Gradle, with a
probe for each pitfall, and on each example of `pitest-improve-tests`, comparing the mutants that survive with the table
on the page. With JDK 11 and JDK 8 in `JAVA_HOME_11_X64` and `JAVA_HOME_8_X64`, or in `~/.sdkman`, it also runs the PIT
releases for older Java. It checks every link and prints a NOTE when a newer version is out. It needs no Docker. It
downloads Maven and Gradle into `$TMPDIR/verify-pitest`, with its own local Maven repository and Gradle home.

## Update `clean-design`

After a change to a command, a test, a move or a value on a page, run the check with JDK 21:

```bash
kotlin tests/clean-design/VerifyCleanDesign.main.kts
```

It reads the newest ArchUnit, Spring Modulith and Spring Boot releases from Maven Central and the Spring Boot version that
each Spring Modulith line builds on. It runs the hotspot command and the command for files that change together of
`clean-design-assess` on git repositories with a known history, and `jdeps` and the metrics test in Java and Kotlin on a
sample shop with two package cycles, and compares the output with `measure.md`. It builds the shop before the moves of
`clean-design-refactor`, after the first move and after all moves, with the same characterization test on each, and checks
that the `NCCD` limit fails when it is set too low. It builds the sample of `knowledge.md` before and after its moves with
its characterization test, the metrics test, the guard rule and the search for status numbers. It runs the PMD commands
of `clean-design-assess` with the PMD distribution on a generated module, at each limit of GodClass and on the sample of
`knowledge.md`, and the Maven and Gradle setups of `pmd-guard.md` with the known findings, a new god class and a new
copy. On Spring Boot 3.5 and 4.2 it runs the Spring Modulith test before and after the moves, and starts contexts with
bean cycles for each Spring trap. It checks every link and prints a NOTE when a newer version is out. It needs no Docker.
It downloads Maven into `$TMPDIR/verify-clean-design`, with its own local Maven repository, and PMD and Gradle into
`$TMPDIR/verify-clean-design-tools`, which CI does not cache. The GitHub release of PMD has no checksums: for a new PMD
version, set `pmdSha256` in the check to the digest that `gh api repos/pmd/pmd/releases/tags/pmd_releases/<version>`
shows for `pmd-dist-<version>-bin.zip`.

## Update `approval-testing`

After a change to a version, a setup block, a pitfall or an example, run the check with JDK 25:

```bash
kotlin tests/approval-testing/VerifyApprovalTesting.main.kts
```

It compares the versions in the skills with Maven Central, and reads the reporters of ApprovalTests from its sources and the
modes of Selfie from its classes. It builds the examples of `patterns.md` in Java and Kotlin with Maven, approves them as
the skill says and runs them again, and switches Selfie between its modes. It runs a probe for each pitfall, the golden
master of `golden-master.md` with PIT, the endpoint on Spring Boot 3.5 and 4.2, and a Gradle build with a German default
locale, and checks every link. The tests never open a diff tool. It needs no Docker. It downloads Maven and Gradle into
`$TMPDIR/verify-approval-testing`, with its own local Maven repository and Gradle home.

## Update `flyway`

After a change to a version, a setup block, a migration or a pitfall, run the check with JDK 25 and Docker, or Podman:

```bash
kotlin tests/flyway/VerifyFlyway.main.kts
```

It compares the versions in the skills with Maven Central and the Spring Boot BOMs, reads the Flyway properties and starter
of Spring Boot 3.5 and 4.2, and reads the release notes of PostgreSQL for the `\restrict` lines of `pg_dump`. It starts one
PostgreSQL 17 container with the `docker` or `podman` command and runs against it a probe for each pitfall with the Java
API of Flyway 8 to 13, the examples of `patterns.md` on Spring Boot 3.5 and 4.2 and with the Maven and Gradle plugins,
and the baseline of `baseline.md` with `pg_dump` in the container. It checks every link and prints a NOTE when a newer
Flyway is out. It downloads Maven and Gradle into `$TMPDIR/verify-flyway`, with its own local Maven repository and Gradle
home, and stops the container at the end.

## Update `coverage`

After a change to a version, a setup block, a pitfall or a legacy command, run the check with JDK 25:

```bash
kotlin tests/coverage/VerifyCoverage.main.kts
```

It compares the versions in the skills with Maven Central, the Gradle Plugin Portal and the change history of JaCoCo, and
reads the change log of Lombok. It builds sample projects with each block of `patterns.md` - JaCoCo in Maven with one and
with several modules, JaCoCo and Kover in Gradle, Kover in Maven - with a probe for each pitfall, and compares the messages
and the numbers of the reports with the pages. It runs the commands of `steps.md` on a git repository with a known
history. With JDK 21 in `JAVA_HOME_21_X64` or in `~/.sdkman`, it also compares Lombok 1.18.32 and 1.18.34. It checks every
link and prints a NOTE when a newer version is out. It needs no Docker. It downloads Maven and Gradle into
`$TMPDIR/verify-coverage`, with its own local Maven repository and Gradle home.

## Update `resilience`

After a change to a version, an example or a pitfall, run the check with JDK 25:

```bash
kotlin tests/resilience/VerifyResilience.main.kts
```

It compares the versions in the skills with Maven Central and the Spring Boot BOMs, and reads with `javap` the release of
Spring Framework in which each resilience feature came and the attributes of the annotations that `resilience-upgrade`
maps. It builds Spring Boot projects with Maven: the examples of `patterns.md` in Java and Kotlin on Spring Boot 4.2,
Resilience4j on 3.5 and 4.2 and Spring Retry on 3.5, with a probe for each pitfall that counts the calls. It reads the
README of Spring Retry and checks every link, and prints a NOTE when a newer Resilience4j is out. It needs no Docker. It
downloads Maven into `$TMPDIR/verify-resilience`, with its own local Maven repository.

## Update `spring-cache`

After a change to a version, an example or a pitfall, run the check with JDK 25:

```bash
kotlin tests/spring-cache/VerifySpringCache.main.kts
```

It builds Spring Boot projects with Maven for Spring Boot 3.5 and 4.2 whose tests count how often each cached method
really runs, with a probe for each pitfall: Caffeine, the simple cache manager, transactions on H2 and Micrometer. The
blocks of `patterns.md` are built into them and run as they are; the Kotlin block runs on Spring Boot 4.2 only. It reads
from the JARs and with `javap` what `spring-cache-upgrade` says moved or went, checks every link, and prints a NOTE when a
newer Spring Boot is out. It needs no Docker. It downloads Maven into `$TMPDIR/verify-spring-cache`, with its own local
Maven repository.

## Update `spring-web`

After a change to a version, an example or a pitfall, run the check with JDK 25:

```bash
kotlin tests/spring-web/VerifySpringWeb.main.kts
```

It reads the Spring Boot POMs and the configuration metadata for the starters and properties that the skills name, and
compares `HttpHeaders` of Spring Framework 6.2 and 7.1 with `javap`. It builds Spring Boot applications with Maven and
calls them over HTTP: the examples of `patterns.md` on Spring Boot 3.5 and 4.2, a probe application for each pitfall
and each upgrade row on 2.7, 3.5 and 4.2, API versions, builds without `-parameters`, and Kotlin with and without
`jackson-module-kotlin`. Spring Boot 2.7 and Kotlin on 3.5 run on JDK 21, from `JAVA_HOME_21_X64` or `~/.sdkman`. It
checks every link. It needs no Docker. It downloads Maven into `$TMPDIR/verify-spring-web`, with its own local Maven
repository.

After a change to `coroutines.md`, run its check with JDK 25 and JDK 21 in `JAVA_HOME_21_X64` or `~/.sdkman`:

```bash
kotlin tests/spring-web/VerifyCoroutines.main.kts
```

It builds a Kotlin application with `suspend` handlers on Spring Boot 3.5 and 4.2 and calls it over HTTP: with and without
`kotlinx-coroutines-reactor`, and with context propagation, with and without `spring-boot-reactor`. It builds the code blocks
of the page as they are, and compares each row with what the application did.

## Update `spring-webflux`

After a change to a version, an example or a pitfall, run the check with JDK 25:

```bash
kotlin tests/spring-webflux/VerifySpringWebFlux.main.kts
```

It reads the Spring Boot POMs and the configuration metadata for the starters and properties that the skills name, and
the default worker count of Reactor Netty with `javap`. It builds Spring Boot applications with Maven and calls them over
HTTP with one event loop thread: the examples of `patterns.md` on Spring Boot 3.5 and 4.2, a probe application for each
pitfall and each upgrade row, both web starters together, each step of the move to Spring MVC with virtual threads, and
Kotlin coroutines with and without `kotlinx-coroutines-reactor`. Kotlin on 3.5 runs on JDK 21, from `JAVA_HOME_21_X64`
or `~/.sdkman`. It checks every link and anchor. It needs no Docker. It downloads Maven into
`$TMPDIR/verify-spring-webflux`, with its own local Maven repository.

## Update `containers`

After a change to a version, an example or a pitfall, run the check with JDK 25 and the `docker` or `podman` command:

```bash
kotlin tests/containers/VerifyContainers.main.kts
```

It runs `eclipse-temurin:25-jre` with memory and CPU limits and reads the heap and GC that the JVM chooses, fills the heap
past the limit, and stops containers with each `ENTRYPOINT` form. It builds Spring Boot 3.5 and 4.2 jars with Maven and
images from the Dockerfile of `patterns.md`, and checks the user, the heap, the AOT cache, graceful shutdown and the
health probes over HTTP. It builds Jib images with and without the configuration of `patterns.md`. It reads the
configuration metadata of Spring Boot, checks every link and anchor, and prints a NOTE when a newer Jib is out. The
images keep their `verify-containers` tags for the next run. It downloads Maven into `$TMPDIR/verify-containers`, with
its own local Maven repository.

## Update `opentelemetry`

After a change to a version, an example or a pitfall, run the check with JDK 25, JDK 21 and the `docker` or `podman`
command:

```bash
kotlin tests/opentelemetry/VerifyOpenTelemetry.main.kts
```

It runs the OpenTelemetry Collector with the configuration of `patterns.md` and the debug exporter, and reads the spans,
logs and metrics that arrive. It builds Spring Boot 3.5 and 4.2 applications with Maven and runs them with the Java
agent, with the OpenTelemetry Spring Boot starter and with Spring Boot's own tracing, runs jobs with the SDK, and probes
each pitfall. It compares agent 1.33.6 with the current agent on Java 21 and runs it on Java 25, forwards spans through
the Collector of `patterns.md`, and starts older Collectors for their defaults. It checks the documentation and every
link, and prints a NOTE when a newer agent or SDK is out. The Collector images keep their `verify-otel` tags for the next
run. It downloads Maven and the agents into `$TMPDIR/verify-opentelemetry`, with its own local Maven repository.

After a change to `coroutines.md`, run its check with JDK 25 and JDK 21 in `JAVA_HOME_21_X64` or `~/.sdkman`:

```bash
kotlin tests/opentelemetry/VerifyCoroutines.main.kts
```

It runs a Kotlin application with `suspend` handlers on Spring Boot 3.5 and 4.2 with the agent, with and without
`add-baggage`, and with the Spring Boot starter. The spans go to the log with the `logging-otlp` exporter, so it needs no
Collector and no Docker. It compares the parents of the spans and the trace IDs of the log lines with the table, and
builds the starter on Spring Boot 3.5 with its Kotlin 1.9.

## Update `grafana-lgtm`

After a change to a version, an example, a query or a pitfall, run the check with JDK 25, the `docker` or `podman`
command and a Docker environment for Testcontainers:

```bash
kotlin tests/grafana-lgtm/VerifyGrafanaLgtm.main.kts
```

It reads the `grafana/otel-lgtm` image: its versions, start scripts, data sources and dashboards. It builds a Spring
Boot 3.5 and a 4.2 application with the code of `patterns.md`, runs its `TelemetryTest` and a probe for each pitfall
against the container, each in its own JVM, and runs every query of `queries.md`. It runs a Spring Boot 4.2 application
with the OpenTelemetry Java agent against the image and runs the same queries. It checks the documentation and every
link, and prints a NOTE when a newer image, agent or appender is out. It downloads Maven and the agent into
`$TMPDIR/verify-grafana-lgtm`, with its own local Maven repository.

## Update `spring-ai`

After a change to a version, an example or a pitfall, run the check with JDK 25 and JDK 21:

```bash
kotlin tests/spring-ai/VerifySpringAi.main.kts
```

It reads the Spring AI and Spring Boot POMs for the versions, and the Spring AI jars with `javap`, their configuration
metadata and the Javadoc for the classes, methods, properties and annotation defaults that the skills name. It builds
Kotlin projects with Maven and runs them: a probe for each pitfall with a scripted chat model, again without the Jackson
3 Kotlin module, with the one of Jackson 2, without `kotlin-reflect`, without `-java-parameters` and with Kotlin 2.3; a
stateless MCP server with the same traps, called over HTTP; the examples of `patterns.md` and their tests against a
local server that answers like the OpenAI Chat Completions API; and each upgrade row on Spring AI 1.1.8 with Spring Boot
3.5 and Kotlin 1.9 against 2.1.1. Kotlin 1.9 runs on JDK 21, from `JAVA_HOME_21_X64` or `~/.sdkman`. It checks every
link. It needs no Docker and no API key. It downloads Maven into `$TMPDIR/verify-spring-ai`, with its own local Maven
repository.

## Update `embabel`

After a change to a version, an example or a pitfall, run the check with JDK 25:

```bash
kotlin tests/embabel/VerifyEmbabel.main.kts
```

It reads the Embabel, Spring AI and Spring Boot POMs for the versions and the dates of the comparison, the Embabel jars
with `javap`, their configuration metadata and the model catalog, and the Embabel guide for what the skills say about
it. It builds Kotlin projects with Maven and runs them on Embabel 1.5.6 with Spring Boot 4.1.1: a probe for each pitfall,
with planning tests that mock the model, and against a local server that answers like the OpenAI API through the
`openai-custom` and the OpenAI starters, again on Spring Boot 4.2.1 with Kotlin 2.4.21 and the Spring AI 2.1.1 BOM; the
examples of `patterns.md` with their tests and an MCP client over HTTP, and the same with the defaults that the pitfalls
name. It checks every link, and the GitHub numbers of the comparison when the GitHub API answers. It needs no Docker and
no API key. It downloads Maven into `$TMPDIR/verify-embabel`, with its own local Maven repository.

## Update `ksp`

After a change to a version, an example or a pitfall, run the check with JDK 25:

```bash
kotlin tests/ksp/VerifyKsp.main.kts
```

It builds the builder and registry processors of `ksp-processor` with Gradle, runs the tests of `ksp-test` (kctfork,
`ServiceLoader`, KSP2's entry point and Gradle TestKit) and the application, and runs the processor from Maven with the
Maven block. Copies of the processor with one mistake each show which test catches it. A probe processor runs one trap
per Gradle module, and separate builds probe KSP 2.3.12 to 2.3.16, the Kotlin Gradle plugin 2.2.0 to 2.5.0, kapt and
KSP with Moshi, Dagger and Spring Boot's configuration processor, and Kotlin Multiplatform. It reads from the JARs what
the skills say about the KSP API, kctfork and the old Maven plugin, checks every link, and prints a NOTE when a newer
KSP, kctfork, KotlinPoet, Kotlin or Gradle is out. It needs no Docker. It downloads Gradle and Maven into
`$TMPDIR/verify-ksp`, with their own Gradle home and local Maven repository.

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
