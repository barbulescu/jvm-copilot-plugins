---
name: spring-test-legacy
description: Add Spring Boot tests step by step to a legacy application whose context does not start in a test because a database, a downstream service or middleware is not there, for Spring Boot 2.7 to 4.2 in Java and Kotlin. Reads the root cause and fixes one blocker at a time - the database with a Testcontainers container or a CI service, a remote call in @PostConstruct with @MockitoBean or @MockBean, Kafka and JMS listeners with their auto-startup properties, jobs and startup runners with a property - starting with the test slices, ending with one composed annotation. Knows the traps, each tested on Spring Boot 2.7, 3.5 and 4.2 - @EnableJpaRepositories or @ComponentScan on the main class that break @WebMvcTest, a Kafka host that does not resolve, ApplicationReadyEvent that still runs in tests, H2 that rejects Postgres migrations, lazy initialization that hides the failure. Use when an application has no Spring Boot tests or @SpringBootTest fails to start; otherwise use spring-test-code.
---

# Spring Boot tests for a legacy application

**A legacy application does not start in a test because it was never asked to.** It connects to a database, calls other
services and listens to queues as it starts, all with addresses that exist only on the servers. Do not try to fix it all
at once: **read the root cause, fix that one blocker, run again.** `references/steps.md` walks through an application
with five blockers, each step with the root cause it gives on Spring Boot 2.7, 3.5 and 4.2.

## Rules

- **One blocker at a time:** run the test, read the last `Caused by:`, fix it, run again. Never guess the next one.
- **Fix the test before the code:** replace or switch off what the test cannot reach. Change production code only in
  step 5, in small steps that keep production behavior, and say so.
- **Start with the slices:** a `@WebMvcTest` or `@DataJpaTest` needs no Kafka and no downstream service, and gives value
  while the full context still fails.
- **Use the real database engine:** a Postgres container for Postgres. H2 rejects or changes the migrations.
- **One composed annotation for all `@SpringBootTest` classes,** so that they share one context.
- Never switch off what the test is about, and never make a test pass with `spring.main.lazy-initialization`.

## 1. Find what the application needs at startup

| What | Where to look | What it does in a test |
|---|---|---|
| Spring Boot version | The parent POM, the Spring Boot plugin, the BOM | Decides the fixes, see the table below |
| A database and its migrations | `spring.datasource.*`, Flyway or Liquibase, `db/migration` | Fails the startup when the host does not resolve or answer |
| Remote calls as the application starts | `@PostConstruct`, `afterPropertiesSet`, constructors, `ApplicationReadyEvent` and `ApplicationRunner` that call HTTP or SOAP | Fail the startup |
| Kafka listeners | `@KafkaListener`, `spring.kafka.bootstrap-servers` | Fail the startup when no bootstrap host resolves |
| JMS listeners | `@JmsListener` | The context starts and logs a connection error, then retries |
| Scheduled jobs | `@EnableScheduling`, `@Scheduled` | Run during the tests, against the test database |
| Startup runners | `CommandLineRunner`, `ApplicationRunner` | Run before the first test |
| Configuration on the main class | `@EnableJpaRepositories`, `@EnableScheduling`, `@ComponentScan`, `@EntityScan` next to `@SpringBootApplication` | Break the test slices |

| Fix | Spring Boot | Before that |
|---|---|---|
| `@MockitoBean`, also on the class with `types` | 3.4 | `@MockBean`, removed in 4.0 |
| `@ServiceConnection` on a container `@Bean` | 3.1 | A static container with `@DynamicPropertySource` |
| `spring.kafka.listener.auto-startup` | 3.1 | `autoStartup` on each `@KafkaListener`, read from a property |
| `spring.jms.listener.auto-startup` | 2.7 | - |
| `MockMvcTester` | 3.4 | `MockMvc` with Hamcrest matchers |
| Test slices in their own modules, such as `spring-boot-webmvc-test` | 4.0 | `spring-boot-test-autoconfigure` |
| `spring.test.context.cache.pause=never` in `spring.properties` | 4.0.2 | Not needed before 4.0; 4.0.0 and 4.0.1 pause contexts without a way to stop it |

State the result in one line, for example "Spring Boot 3.5, Postgres with Flyway, a rates client called in
`@PostConstruct`, one Kafka and one JMS listener, a scheduled job, a startup runner, `@EnableJpaRepositories` on the main
class".

## 2. Start with the slices

1. **A controller:** `@WebMvcTest(OrderController.class)` with `@MockitoBean` for the services it calls. It fails while
   the main class carries `@EnableJpaRepositories` or `@ComponentScan`: move them as in step 5 first.
2. **A repository:** `@DataJpaTest`, or `@JdbcTest`, with the container configuration of step 3. Flyway runs the real
   migrations. With `@ServiceConnection`, no `@AutoConfigureTestDatabase(replace = NONE)` is needed.
3. **Logic:** plain unit tests without Spring, see the `junit-code` skill.

## 3. Make the full context start, one blocker at a time

Start from the test that Spring Initializr generates: `@SpringBootTest` with an empty `contextLoads`. Run it alone:

```bash
./mvnw -B test -Dtest=LegacyApplicationTests
```

Read the last `Caused by:` in the output, find it in the table, apply the fix, run again:

| Last `Caused by:` | What blocks | Fix in the tests |
|---|---|---|
| `java.net.UnknownHostException: db.invalid` after `Unable to obtain connection from database` | The database, through Flyway | A Postgres container with `@ServiceConnection`, imported by the test |
| `java.net.UnknownHostException: rates.invalid` after `Invocation of init method failed` | A remote call in `@PostConstruct` | `@MockitoBean(types = RatesClient.class)`: Spring never creates the real bean, so its `@PostConstruct` never runs |
| `No resolvable bootstrap urls given in bootstrap.servers` | A `@KafkaListener` | `spring.kafka.listener.auto-startup=false` in `application-test.properties` |
| None, but the log has a `JMSException` with `AMQ219007: Cannot connect to server(s)` | A `@JmsListener` on Artemis | `spring.jms.listener.auto-startup=false` |
| None, but `AMQ219007` comes back on Spring Boot 4 after a test slice ran between two full tests | Spring Framework 7 starts the paused test context again, and with it the JMS listeners | `spring.test.context.cache.pause=never` in `src/test/resources/spring.properties` |
| None, but a job or a runner prints during the tests | `@Scheduled`, `CommandLineRunner` | A property that switches them off, see step 5 |

When a fix does not hold, such as a slice that still fails or a test that passes for the wrong reason, read
`references/pitfalls.md`: each trap with what happens, what to do, and the Spring Boot versions it applies to.

For `@RabbitListener`, `spring.rabbitmq.listener.simple.auto-startup=false` switches the listeners off, from Spring Boot
2.7; the check does not run RabbitMQ. The addresses in the table are the ones of the example in `references/steps.md`. Put the properties in
`src/test/resources/application-test.properties` and activate the profile `test` in the composed annotation.

**CI without Docker:** start the database as a CI service, and switch the container off with a property, as in
`references/steps.md`:

```bash
./mvnw -B test -Dtest.database.container=false -Dspring.datasource.url=jdbc:postgresql://postgres:5432/shop
```

## 4. Put it in one composed annotation

`references/steps.md` has the annotation, a test through MockMvc, and the slices, in Java and Kotlin. A test class
then needs one line: `@LegacyApplicationTest`. Add a new mock to the annotation, not to one test class, or the class
starts a context of its own.

## 5. Make the application easier to test

Each change keeps production behavior: the new properties default to what the application did before.

| Change | Why |
|---|---|
| Move `@EnableJpaRepositories` and `@EntityScan` to a `@Configuration` class; drop `@ComponentScan` from the main class | Test slices leave out `@Configuration` classes; an explicit `@ComponentScan` loads every component in a slice |
| Move `@EnableScheduling` to a `@Configuration` class with `@ConditionalOnProperty(name = "app.scheduling.enabled", matchIfMissing = true)` | The tests switch jobs off with `app.scheduling.enabled=false` |
| Give startup runners `@ConditionalOnProperty(..., matchIfMissing = true)` | The tests switch them off |
| Load remote data on first use instead of in `@PostConstruct` | The context starts without the remote service; moving the call to `ApplicationReadyEvent` does not help, it runs in tests too |
| Read every address from a property | WireMock or a container can take its place, see the `wiremock-code` skill |

## 6. Verify

1. Run all tests: `./mvnw -B verify`.
2. With `logging.level.org.springframework.test.context.cache=debug`, the cache statistics show one context for all
   `@LegacyApplicationTest` classes, see the `spring-test-code` skill.
3. Report the blockers found, the fix for each, the production changes, and what the tests do not cover yet.

## Reviews

Report in this order, each with the file, the line and the consequence:

1. H2 in place of the production database engine
2. `spring.main.lazy-initialization=true` in tests
3. Mocks or properties declared on single test classes instead of the composed annotation
4. A production change that changes the default behavior
5. `@EnableJpaRepositories`, `@EnableScheduling` or `@ComponentScan` on the main class

## Sources

- [Testing Spring Boot applications](https://docs.spring.io/spring-boot/reference/testing/spring-boot-applications.html)
- [User configuration and slicing](https://docs.spring.io/spring-boot/reference/testing/spring-boot-applications.html#testing.spring-boot-applications.user-configuration-and-slicing)
- [Testcontainers service connections](https://docs.spring.io/spring-boot/reference/testing/testcontainers.html)
