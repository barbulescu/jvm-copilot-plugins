# From Camel to plain Spring Boot

Tested on Spring Boot 3.5.16 and 4.2.1 against Camel 4.18.6 and 4.24.0, on Java 21, with the embedded Artemis broker of
Spring Boot and an embedded Kafka broker. "Rule" means no test: the replacement does the same thing by construction.

| Camel | Spring Boot | What behaves differently | Tested on |
|---|---|---|---|
| `from("timer:x?period=N")`, `quartz:`, `cron:` | `@Scheduled(fixedRate = N)` or `@Scheduled(cron = "...")`, with `@EnableScheduling` | All `@Scheduled` methods share one thread (`spring.task.scheduling.pool.size` is 1); each Camel timer has its own. A slow method delays the others | Spring Boot 3.5, Spring Boot 4.2 |
| `from("direct:x")`, `ProducerTemplate.sendBody("direct:x", body)` | A method call | Nothing: both run in the caller's thread and transaction | Rule |
| `from("seda:x")`, `.wireTap(...)` | An `@Async` method, or an `@Async @EventListener` | The executor of Spring Boot has 8 threads and a queue without a limit: it never answers "Queue full", and a backlog grows in memory. What is queued is lost when the process dies, as with seda | Spring Boot 3.5, Spring Boot 4.2 |
| `rest()`, `from("platform-http:...")`, `from("servlet:...")` | `@RestController` | Nothing that a test of the endpoint does not show | Rule |
| `.to("http:...")` | `RestClient` | Only the headers that the code sets are sent. A 4xx or 5xx status throws `HttpClientErrorException` or `HttpServerErrorException`, with `getStatusCode()` and `getResponseBodyAsString()` | Spring Boot 3.5, Spring Boot 4.2 |
| `onException(...).maximumRedeliveries(n)`, `defaultErrorHandler().maximumRedeliveries(n)` | Spring Boot 4: `@Retryable(maxRetries = n)` with `@EnableResilientMethods`. Spring Boot 3.5: Spring Retry, `@Retryable(maxAttempts = n + 1)` with `@EnableRetry` | `@Retryable` repeats the whole method, not only the step that failed: put the call in a bean of its own. A call from the same bean is not retried | Spring Boot 3.5, Spring Boot 4.2 |
| `from("jms:queue:x")` | `@JmsListener(destination = "x")` | The listener of Spring Boot is transacted: a message that fails is delivered again, 10 times on Artemis, then moved to `DLQ`. Camel acknowledged it and lost it | Spring Boot 3.5, Spring Boot 4.2 |
| `from("kafka:t")` | `@KafkaListener(topics = "t")` | Spring Kafka tries a record that fails 10 times, then logs it and goes on; Camel tried once. A `DefaultErrorHandler` with a `DeadLetterPublishingRecoverer` keeps the record | Spring Boot 3.5, Spring Boot 4.2 |
| `from("file:in?move=done&moveFailed=error")` | A `@Scheduled` method that lists the folder, skips hidden files, and moves each file to `done` or `error` | Nothing, if the method moves a file that fails. There is no read lock either: the writer still renames a file when it is complete | Spring Boot 3.5, Spring Boot 4.2 |
| `.idempotentConsumer(header("id"), MemoryIdempotentRepository.memoryIdempotentRepository())` | A table with the key as primary key: insert, and skip on `DuplicateKeyException` | A duplicate is found after a restart and after any number of other keys | Spring Boot 3.5, Spring Boot 4.2 |
| `.split(body())` | A loop | The loop stops at the first exception; Camel's split went on with the other parts and threw at the end | Camel 4.18, Camel 4.24 |
| `.aggregate(...)` | A table that collects the parts, and a `@Scheduled` method that completes the groups | The groups survive a restart | Rule |
| `.choice().when(...)`, `.filter(...)` | `if` and `switch` | Nothing | Rule |
| `.marshal().json()`, `.unmarshal().json(...)` | The `JsonMapper` of Spring Boot 4 or the `ObjectMapper` of Spring Boot 3 | The Jackson settings of Spring Boot apply instead of Camel's | Rule |
| `.transacted()` | `@Transactional` | Nothing | Rule |
| `camel.main.run-controller=true` in an application without a web server | Nothing while the scheduler or a listener runs on platform threads. With `spring.threads.virtual.enabled=true`: `spring.main.keep-alive=true` | With virtual threads and without `keep-alive`, the application exits after the start | Spring Boot 3.5, Spring Boot 4.2 |
