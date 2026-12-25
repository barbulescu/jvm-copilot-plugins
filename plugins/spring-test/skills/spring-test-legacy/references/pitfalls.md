# Pitfalls of tests on a legacy application

Each row was tested on the application of `steps.md` with the Spring Boot versions in the last cell, on JDK 21: Boot 2.7
is Spring Boot 2.7.18, Boot 3.5 is 3.5.16, Boot 4.2 is 4.2.1.

| Trap | What happens | What to do | Tested on |
|---|---|---|---|
| `@EnableJpaRepositories` on the main class | `@WebMvcTest` fails with `No bean named 'entityManagerFactory' available` | Move it to a `@Configuration` class, or drop it | Boot 3.5, Boot 4.2 |
| `@ComponentScan` on the main class | `@WebMvcTest` loads every component; here the scheduled job fails with `No qualifying bean of type 'com.acme.legacy.PurchaseOrderRepository'` | Drop it, or move the packages under the main class | Boot 3.5, Boot 4.2 |
| A Kafka host that does not resolve | The startup fails with `No resolvable bootstrap urls given in bootstrap.servers` | `spring.kafka.listener.auto-startup=false` | Boot 3.5, Boot 4.2 |
| `spring.kafka.listener.auto-startup` before Spring Boot 3.1 | Ignored: the startup still fails | `autoStartup = "${app.kafka.auto-startup:true}"` on each `@KafkaListener` | Boot 2.7 |
| An Artemis broker that does not resolve | The context starts; the log shows a `JMSException` with `AMQ219007: Cannot connect to server(s)`, and the listener retries | `spring.jms.listener.auto-startup=false` | Boot 3.5, Boot 4.2 |
| A test slice between two full tests on Spring Boot 4 | The paused context starts again with its JMS listeners, despite `spring.jms.listener.auto-startup=false`: `AMQ219007` comes back. Which tests run in between depends on the order of the test classes, which differs between macOS and Linux | `spring.test.context.cache.pause=never` in `src/test/resources/spring.properties` | Boot 4.2 |
| `@Scheduled` jobs | They run during the tests, on the test database | `@EnableScheduling` on a configuration class with a property | Boot 3.5, Boot 4.2 |
| `CommandLineRunner` | Runs before the first test of each context | `@ConditionalOnProperty` on the runner | Boot 3.5, Boot 4.2 |
| A remote call moved to `ApplicationReadyEvent` | The test still fails: tests publish the event too | Load on first use, or mock the client | Boot 3.5, Boot 4.2 |
| `@MockitoBean` or `@MockBean` of a client that calls out in `@PostConstruct` | The real bean is never created, so the call never happens | Mock the client, not what it calls | Boot 2.7, Boot 3.5, Boot 4.2 |
| H2 in place of Postgres | The migration fails with `Unknown data type: "JSONB"` | A Postgres container | Boot 3.5, Boot 4.2 |
| `@DataJpaTest` with a `@ServiceConnection` container | Uses the container, without `@AutoConfigureTestDatabase(replace = NONE)` | Import the container configuration | Boot 3.5, Boot 4.2 |
| `spring.main.lazy-initialization=true` | The context starts without a mock of the client, and the first request that needs it fails | Use it only to find out which beans a test needs | Boot 3.5, Boot 4.2 |
| `test.database.container=false` without a database URL | The startup fails on the address from `application.properties` again | Pass `spring.datasource.url` of the CI service | Boot 3.5, Boot 4.2 |
