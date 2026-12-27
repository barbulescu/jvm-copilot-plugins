---
name: spring-webflux-migrate
description: Upgrade Spring WebFlux applications in Java and Kotlin from Spring Boot 3.5 to 4.x, or move them back to Spring MVC with virtual threads, step by step and one endpoint at a time. Knows what changes without a compile error, each tested over HTTP on Spring Boot 3.5 and 4.2 - spring.codec.max-in-memory-size that 4.x ignores, server-sent events with a space after the colon of data, Content Too Large instead of Payload Too Large, Jackson 3 that rejects null for primitives, and the new test starter and packages. For the move to Spring MVC - Mono and Flux handlers that keep working on Tomcat, @RequestBody Mono that does not, WebFilter beans that stop running, WebTestClient tests that keep running over MockMvc, and handlers on virtual threads. Use when upgrading a WebFlux application, when a team wants to leave WebFlux because the code is hard to read or blocks anyway, or when simplifying a reactive application. For new WebFlux code, use spring-webflux-code; for WebClient, spring-http-clients.
---

# Upgrade WebFlux, or move to Spring MVC

**Record the answers first.** Before either change, record the answers of the important endpoints for valid and invalid
requests, with tests or a golden master (see the approval-testing skills), and compare after each step.

## Spring Boot 3.5 to 4.x

The Jackson 3 changes of spring-web-upgrade apply to WebFlux too: `null` for an `int` and JSON after the body answer
400 instead of being accepted. Then:

| Change | Spring Boot 3.5 | Spring Boot 4.2 | What to do |
|---|---|---|---|
| `spring.codec.max-in-memory-size` | Works, deprecated | Ignored: a body over 256 KB answers 413 again | `spring.http.codecs.max-in-memory-size`, which 3.5 already reads |
| Server-sent events | `data:{"n":1}` | `data: {"n":1}` | Parsers that follow the specification drop the space; hand-written ones that cut after `data:` must trim |
| `error` of a 413 | `Payload Too Large` | `Content Too Large` | Clients that compare the text |
| Test starter | `spring-boot-starter-test` | `spring-boot-starter-webflux-test` | Add it |
| `@WebFluxTest` | `org.springframework.boot.test.autoconfigure.web.reactive` | `org.springframework.boot.webflux.test.autoconfigure` | Change the import |
| Kotlin module | `com.fasterxml.jackson.module` | `tools.jackson.module` | Change the group |

## Move to Spring MVC with virtual threads

Worth it when the application calls JDBC, JPA or other blocking code, or when the team reads Reactor with difficulty.
Keep WebFlux for streaming to many clients at once.

| Step | What | Tested result |
|---|---|---|
| 1 | Replace `spring-boot-starter-webflux` with `spring-boot-starter-webmvc` (`-web` on 3.5); keep `reactor-core`, and `spring-webflux` while `WebClient` is used | `Tomcat started on port` |
| 2 | `spring.threads.virtual.enabled=true` | Handlers run on `VirtualThread[#75,tomcat-handler-0]` |
| 3 | Keep the handlers that return `Mono` and `Flux` | They answer as before, a `Flux` with `application/x-ndjson` still streams |
| 4 | Replace `@RequestBody Mono<T>` with `@RequestBody T` | Before: 500 with `Type definition error: [simple type, class reactor.core.publisher.Mono]` |
| 5 | Rewrite each `WebFilter` as a `OncePerRequestFilter` | Spring MVC does not run `WebFilter` beans |
| 6 | Keep the `WebTestClient` tests, over MockMvc | 3.5: `@AutoConfigureMockMvc` with `spring-webflux` in test scope; 4.2: also `spring-boot-webtestclient` and `@AutoConfigureWebTestClient`, else `No qualifying bean of type 'org.springframework.test.web.reactive.server.WebTestClient'` |
| 7 | One handler at a time, replace `Mono<T>` with `T` and `Flux<T>` with `List<T>`, and reactive repositories with JDBC | Each step a small commit with green tests |
| 8 | Replace `WebClient` with `RestClient`, see spring-http-clients; R2DBC with JDBC, see spring-jdbc | `spring-webflux` and `reactor-core` gone |

The test over MockMvc on Spring Boot 4.2:

```java
// migrate: test
package com.acme.shop;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.test.web.reactive.server.WebTestClient;

@SpringBootTest
@AutoConfigureMockMvc
@AutoConfigureWebTestClient
class ItemsTest {
    @Autowired
    WebTestClient client;

    @Test
    void readsAnItem() {
        client.get().uri("/items/1").exchange().expectStatus().isOk().expectBody().jsonPath("$.name").isEqualTo("tea");
    }
}
```

```xml
<!-- migrate: test dependencies -->
<dependency>
  <groupId>org.springframework.boot</groupId>
  <artifactId>spring-boot-starter-webmvc-test</artifactId>
  <scope>test</scope>
</dependency>
<dependency>
  <groupId>org.springframework.boot</groupId>
  <artifactId>spring-boot-webtestclient</artifactId>
  <scope>test</scope>
</dependency>
<dependency>
  <groupId>org.springframework</groupId>
  <artifactId>spring-webflux</artifactId>
  <scope>test</scope>
</dependency>
```

## Verify

1. The recorded answers match, or each difference is in the tables above and accepted.
2. After an upgrade: no `spring.codec.` properties, and the log shows `Netty started`.
3. After a move: the log shows `Tomcat started`, a handler logs a virtual thread, and no `WebFilter` is left.

## Sources

- [Spring Boot 4.0 migration guide](https://github.com/spring-projects/spring-boot/wiki/Spring-Boot-4.0-Migration-Guide)
- [Spring Framework: reactive types in Spring MVC](https://docs.spring.io/spring-framework/reference/web/webmvc/mvc-ann-async.html#mvc-ann-async-reactive-types)
- [Spring Boot: virtual threads](https://docs.spring.io/spring-boot/reference/features/task-execution-and-scheduling.html)
- [Server-sent events specification](https://html.spec.whatwg.org/multipage/server-sent-events.html#event-stream-interpretation)
