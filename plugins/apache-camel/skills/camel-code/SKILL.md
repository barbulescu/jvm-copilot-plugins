---
name: camel-code
description: Write, review and upgrade Apache Camel routes on Spring Boot for the project's Camel and Spring Boot versions - Java DSL routes, error handling and redelivery, the aggregator, the idempotent consumer, seda, file, HTTP, JMS and Kafka endpoints, and tests that call the routes through their endpoints. Knows the defaults that lose or duplicate messages silently, each tested on Camel 4.18 with Spring Boot 3.5 and Camel 4.24 with Spring Boot 4.2 - no redelivery by default, redelivery that repeats only the failing step, aggregates and idempotent keys kept in memory, a seda queue of 1000, files read while being written and retried forever, message headers sent as HTTP headers, JMS messages lost on an error, Kafka records skipped or retried forever, and an application that exits without a web server. Use when writing, reviewing or upgrading Camel routes. To replace Camel with plain Spring Boot, use camel-to-spring-boot.
---

# Apache Camel routes on Spring Boot

**Camel's defaults lose messages without a word.** A JMS message that fails is acknowledged and gone, a Kafka record
that fails is skipped, an aggregate that is not complete waits in memory, and the idempotent consumer forgets a key
after 1000 others. Read `references/pitfalls.md` before you write or review a route.

## Rules

- **Each route has an id** (`routeId`) **and states its error handling:** the error handler, `onException` for the
  exceptions it expects, and a dead letter channel where a message must not be lost.
- **Redelivery repeats only the step that failed,** not the route. The step must be safe to repeat.
- **Logic lives in Spring beans,** called with `.bean("name", "method")`. The route connects endpoints. The beans are then
  tested without Camel, and kept as they are when the route is replaced.
- **State that must survive a restart does not stay in memory:** aggregates, idempotent keys and seda queues. Use a
  persistent aggregation or idempotent repository, or a broker.
- **Remove the message headers before calling another system:** `removeHeaders("*")` before `.to("http:...")`.
- **JMS consumers that must not lose a message use `transacted=true`.** Kafka consumers that must not skip a record
  send it to a dead letter channel.
- **A timer route only calls a `direct:` route** that does the work, so a test can call the work without waiting.

## 1. Find the versions

| What | Where |
|---|---|
| Camel | the version of `camel-spring-boot-bom` or `camel-bom`, often the property `camel.version` |
| Spring Boot | the `spring-boot-starter-parent` or the `org.springframework.boot` plugin |
| Java | `java.version`, `maven.compiler.release`, or the Gradle toolchain |

Each Camel line is built and tested on one Spring Boot line. Use them together:

| Camel | Spring Boot | Java | LTS |
|---|---|---|---|
| 4.14 | 3.5 | 17, 21 | yes |
| 4.18 | 3.5 | 17, 21 | yes |
| 4.22 | 4.1 | 17, 21, 25 | yes |
| 4.24 | 4.2 | 21, 25 | no |

State the result in one line, for example "Camel 4.18 on Spring Boot 3.5 and Java 21, from `pom.xml`".

## 2. Write the route

- Start each route with `from(...).routeId(...)`, and set the error handling in the `RouteBuilder` that holds it.
- Name the bean and the method: `.bean("rateStore", "save")`. Pass headers as arguments:
  `.bean("orderStore", "save(${header.orderId}, ${body})")`. The bean then needs no Camel annotations.
- Put endpoint options in properties: `from("file:{{stock.inbox}}?move=done&moveFailed=error")`.
- For files, set `move` and `moveFailed`, and let the writer write to a temporary name and rename it when done.
- For a server that answers with an error, Camel throws `HttpOperationFailedException` with the status code and the
  response body.
- An application without a web server sets `camel.main.run-controller=true`, or it exits right after the start.

## 3. Test the route

Test the route through the endpoint it starts from, so the test keeps working when the route is replaced:

- `ProducerTemplate.sendBody("direct:...", body)` for a `direct:` route. A timer route calls a `direct:` route, so the
  test calls that one.
- The real folder for `file:` and the embedded broker for JMS, with a loop that waits for the result.
- A fake server for HTTP, started before the Spring context, with its URL in `@DynamicPropertySource`.

The "before" examples of the camel-to-spring-boot skill are tests of this kind.

## 4. Upgrade

Upgrade Camel and Spring Boot together, to the next row of the table, and read the
[upgrade guide](https://camel.apache.org/manual/camel-4x-upgrade-guide.html) for each Camel version in between. Camel
4.24 needs Java 21. Run the tests of each route after each step.

## 5. Verify

1. Run the tests with the project's wrapper, `./mvnw verify` or `./gradlew build`.
2. For each route that you wrote or changed, name its error handling and where a failed message goes.
3. Report what you ran and the result. If you could not run something, say so.

## Reviews

Report in this order, each with the file, the line and what happens to the message:

1. Messages that are lost or skipped on an error: JMS without `transacted=true`, Kafka without a dead letter channel,
   in-memory aggregates and seda queues
2. Duplicates: in-memory idempotent repositories, redelivery of a step that is not safe to repeat
3. Headers that reach another system: `.to("http:...")` without `removeHeaders`
4. Files read before they are complete, files that fail at every poll
5. Logic in processors and lambdas instead of beans

## Sources

- [Error handler](https://camel.apache.org/manual/error-handler.html),
  [dead letter channel](https://camel.apache.org/components/latest/eips/dead-letter-channel.html)
- [Aggregate](https://camel.apache.org/components/latest/eips/aggregate-eip.html),
  [idempotent consumer](https://camel.apache.org/components/latest/eips/idempotentConsumer-eip.html),
  [split](https://camel.apache.org/components/latest/eips/split-eip.html)
- [SEDA](https://camel.apache.org/components/latest/seda-component.html),
  [File](https://camel.apache.org/components/latest/file-component.html),
  [HTTP](https://camel.apache.org/components/latest/http-component.html),
  [JMS](https://camel.apache.org/components/latest/jms-component.html),
  [Kafka](https://camel.apache.org/components/latest/kafka-component.html)
- [Camel Spring Boot](https://camel.apache.org/camel-spring-boot/latest/spring-boot.html)
- Releases: [4.14.0](https://camel.apache.org/releases/release-4.14.0/),
  [4.18.0](https://camel.apache.org/releases/release-4.18.0/),
  [4.22.0](https://camel.apache.org/releases/release-4.22.0/),
  [4.24.0](https://camel.apache.org/releases/release-4.24.0/)
