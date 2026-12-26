---
name: spring-webflux-code
description: Write and review reactive APIs with Spring WebFlux in Spring Boot 3.5 and 4.x, Java and Kotlin - Mono, Flux, coroutines, blocking code moved off the event loop, streaming with NDJSON and server-sent events, validation with the field errors in problem details, and WebTestClient tests. Knows the traps that fail without an error, each tested over HTTP on Spring Boot 3.5 and 4.2 - a blocking call that stalls its event loop thread, block() that answers 500, a Mono that is never returned and never runs, subscribe() that answers before the work is done and loses its error, Mono.just(load()) that calls load() on every request, an empty Mono that answers 200, bodies over 256 KB, a Flux sent as one JSON array at the end, ThreadLocal and MDC values lost after a thread switch, both web starters that start Spring MVC, and coroutines without kotlinx-coroutines-reactor. Use when writing or reviewing WebFlux code. For WebClient, use spring-http-clients-code; to upgrade or move to Spring MVC, spring-webflux-migrate.
---

# Write reactive APIs with Spring WebFlux

**Nothing happens until something subscribes, and a blocked event loop stops everyone.** Most WebFlux bugs are
code that runs too early, never runs, or runs on the wrong thread, and none of them fails a build. Read
`references/pitfalls.md` before writing a handler, and `references/patterns.md` for the code.

## When WebFlux, when not

| Situation | Choice |
|---|---|
| Streams to many clients at once, server-sent events, long-lived connections, backpressure | WebFlux |
| A reactive stack end to end: R2DBC, reactive clients, no blocking libraries | WebFlux |
| JDBC, JPA, blocking SDKs, or a team new to Reactor | Spring MVC with virtual threads, see spring-webflux-migrate |

## Rules

- **Return the publisher.** Every `Mono` and `Flux` that a handler creates is returned or composed into the returned one;
  a handler never calls `subscribe()` or `block()`.
- **Nothing blocks the event loop.** Blocking calls go through `Mono.fromCallable(...).subscribeOn(Schedulers.boundedElastic())`.
- **Lazy fallbacks:** `Mono.fromCallable` or `Mono.defer` in `switchIfEmpty` and `onErrorResume`, never `Mono.just(call())`.
- **Explicit status codes:** an empty result becomes 404 with `switchIfEmpty(Mono.error(...))`, a creation 201 with
  `Location`.
- **Streams have a streaming type:** `application/x-ndjson` or `text/event-stream`, never `application/json`.
- **One error format:** problem details from one `@RestControllerAdvice` that extends the reactive
  `ResponseEntityExceptionHandler`.

## 1. Find the state

| What | Where |
|---|---|
| Server | `Netty started on port` in the log; `Tomcat started` means Spring MVC runs, even with WebFlux on the classpath |
| Event loop threads | Named `webflux-http-epoll-*` on Linux x86-64, where Reactor Netty brings the native epoll transport, and `webflux-http-nio-*` elsewhere, such as macOS or Linux on ARM; `reactor.netty.ioWorkerCount` sets how many, at least 4 by default |
| Blocking calls | JDBC, JPA, `RestTemplate`, `Thread.sleep`, file I/O, SDKs without a reactive API, `block()` |
| Body limit | `spring.http.codecs.max-in-memory-size`, 256 KB by default |
| Kotlin | `kotlinx-coroutines-reactor` for `suspend` and `Flow`; `jackson-module-kotlin` for data classes |
| Context propagation | `spring.reactor.context-propagation=auto` and `io.micrometer:context-propagation` for MDC and `ThreadLocal` |

## 2. Write the handler

| Case | How |
|---|---|
| Read one | `orders.find(id).switchIfEmpty(Mono.error(new OrderNotFound(id)))` |
| Create | `@Valid @RequestBody`, then `map` to `ResponseEntity.created(location).body(...)` |
| A blocking library | `Mono.fromCallable(() -> legacy.load(id)).subscribeOn(Schedulers.boundedElastic())` |
| Side effect after the answer is computed | Compose it: `save(order).then(audit(order)).thenReturn(response)` |
| Stream | `Flux` with `produces = MediaType.APPLICATION_NDJSON_VALUE` or `TEXT_EVENT_STREAM_VALUE` |
| Kotlin | `suspend fun` and `Flow`, with `kotlinx-coroutines-reactor` |

## 3. Review

| Look for | Why |
|---|---|
| `.subscribe()` or `.block()` in a controller or service | Lost errors, or 500 on the event loop |
| A method call whose `Mono` result is ignored | It never runs |
| `Mono.just(...)` around a call in `switchIfEmpty` or `onErrorResume` | The call runs on every request |
| JDBC, `RestTemplate` or `Thread.sleep` without `subscribeOn` | Stalls other requests on that event loop thread |
| `Flux` without a `produces` streaming type | The whole result is buffered and sent at the end |
| `ThreadLocal` or `MDC` read in a handler | Empty after the first thread switch, unless context propagation is on |
| Both `spring-boot-starter-webmvc` (`-web`) and `-webflux` | Spring MVC on Tomcat runs, not WebFlux |

## Verify

1. `@WebFluxTest` with `WebTestClient` checks each endpoint with a valid and an invalid request, see `references/patterns.md`.
2. A test with `reactor.netty.ioWorkerCount=1` and a slow downstream shows that a second request still answers fast.
3. The log shows `Netty started`, and no `ErrorCallbackNotImplemented` or `block()/blockFirst()/blockLast() are blocking`.

## Sources

- [Spring Framework: WebFlux](https://docs.spring.io/spring-framework/reference/web/webflux.html)
- [Spring Framework: WebFlux codecs](https://docs.spring.io/spring-framework/reference/web/webflux/reactive-spring.html#webflux-codecs)
- [Spring Framework: coroutines](https://docs.spring.io/spring-framework/reference/languages/kotlin/coroutines.html)
- [Reactor: which operator do I need?](https://projectreactor.io/docs/core/release/reference/apdx-operatorChoice.html)
- [Spring Boot: reactive web applications](https://docs.spring.io/spring-boot/reference/web/reactive.html)
