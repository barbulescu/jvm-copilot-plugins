---
name: camel-to-spring-boot
description: Migrate Apache Camel routes to plain Spring Boot route by route, without changing what the application does - timer routes to @Scheduled, direct and seda to method calls and @Async, rest to @RestController, http calls to RestClient, redelivery to @Retryable from Spring Framework 7 or Spring Retry, jms to @JmsListener, kafka to @KafkaListener, file polling to a scheduled method, idempotent consumers and aggregators to tables. Writes a test against each route first that then checks its replacement, and lists for each replacement what behaves differently, tested on Camel 4.18 with Spring Boot 3.5 and Camel 4.24 with Spring Boot 4.2 - a whole method retried instead of one step, JMS messages now delivered again, Kafka records now retried ten times, an unbounded task queue, one scheduler thread, a loop that stops at the first error, and an application that exits on virtual threads. Use when asked to remove Camel, replace routes, or plan such a migration. To write or review Camel routes, use camel-code.
---

# Replace Camel routes with plain Spring Boot

Four rules decide everything here:

1. **The behavior stays the same, or the difference is written down.** Each row of `references/mapping.md` says what
   behaves differently. Some differences are fixes, such as JMS messages that Camel lost and Spring Boot delivers again:
   they still change what users see, so name them.
2. **A test first.** Before a route changes, a test sends to it through the endpoint it starts from. The same test then
   checks the replacement.
3. **One route at a time.** Camel and the replacement run in the same application until the last route is gone.
4. **Plain Spring Boot** means Spring Framework and the Spring Boot starters for scheduling, `RestClient`, JMS, Kafka and
   JDBC: no Spring Integration and no other framework. When the routes use many patterns that need state, such as
   aggregators with timeouts across several systems, say that the plain code grows, and let the user decide.

## 1. Find the versions

As in step 1 of the camel-code skill: Camel, Spring Boot and Java. The replacement keeps the Spring Boot version.
Retries differ: Spring Boot 4 has `@Retryable` in Spring Framework 7, Spring Boot 3.5 needs Spring Retry.

## 2. List the routes

```bash
grep -rnE 'from\("|fromF\("|\.toD?\("|\.enrich\(|\.pollEnrich\(|\.wireTap\(|<route|<from |- from:|- route:|ProducerTemplate' --include='*.java' --include='*.kt' --include='*.xml' --include='*.yaml' src
```

For each route, write down its id, the endpoint it starts from, the endpoints it calls, the patterns it uses (`split`,
`aggregate`, `idempotentConsumer`, `choice`, `filter`, `wireTap`, `throttle`), its error handling, its `camel.*`
properties, and its tests. Show the list as a table and propose an order: first routes without state, such as a timer
that calls an HTTP service, then routes that other routes call through `direct:` or `seda:`, last aggregators.

## 3. Replace one route

1. **Test the route** through the endpoint it starts from, as step 3 of the camel-code skill shows. Run it: it passes.
2. **Move the logic into Spring beans,** called from the route with `.bean("name", "method")`. The test still passes.
3. **Replace the start and the calls** with the Spring Boot code of `references/mapping.md`. The beans stay.
4. **Point the test at the replacement:** it calls the scheduled method or sends to the same queue or folder, with the
   same assertions. It passes.
5. **Delete the route** and its `camel.*` properties.
6. **Write down the differences** of this route from `references/mapping.md`.

`references/examples.md` shows three routes and their replacements, each with its test before and after.

## 4. Remove Camel

After the last route, remove the Camel BOM and dependencies, the Camel test dependencies, the `camel.*` properties, and
each injection of `CamelContext` or `ProducerTemplate`. Then:

- An application without a web server stayed alive through `camel.main.run-controller=true`. Without Camel it stays
  alive while the scheduler or a listener runs on platform threads. With `spring.threads.virtual.enabled=true` they
  are virtual threads and it exits after the start: set `spring.main.keep-alive=true`.
- Search the whole repository for `camel`, also in properties, container files, deployment files and documentation.

## 5. Verify

1. Run all tests with the project's wrapper, `./mvnw verify` or `./gradlew build`.
2. For each route that you replaced, the test written against the route passes against the replacement.
3. Report each difference that remains, by route. If you could not run something, say so.

## Reviews

Report in this order, each with the file, the line and the consequence:

1. A difference in behavior that is not written down
2. State that moved from memory to memory, such as a set of seen keys in a field: still lost on a restart
3. `@Retryable` around more than the call that failed, or on a method called from the same bean
4. Listeners without a decision for the message that always fails: a dead letter queue or topic

## Sources

- [Resilience features of Spring Framework 7](https://docs.spring.io/spring-framework/reference/core/resilience.html),
  [Spring Retry](https://github.com/spring-projects/spring-retry)
- [Task execution and scheduling](https://docs.spring.io/spring-boot/reference/features/task-execution-and-scheduling.html),
  [`spring.main.keep-alive`](https://docs.spring.io/spring-boot/reference/features/spring-application.html)
- [JMS in Spring Boot](https://docs.spring.io/spring-boot/reference/messaging/jms.html),
  [Artemis: undelivered messages](https://activemq.apache.org/components/artemis/documentation/latest/undelivered-messages.html)
- [Spring Kafka error handling](https://docs.spring.io/spring-kafka/reference/kafka/annotation-error-handling.html)
