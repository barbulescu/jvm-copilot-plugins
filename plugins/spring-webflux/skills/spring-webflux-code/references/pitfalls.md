# Pitfalls of Spring WebFlux

Each row was tested over HTTP on Java 25 with Spring Boot 3.5.16 (Boot 3.5) or 4.2.1 (Boot 4.2), with Netty.

| Trap | What happens | What to do | Tested on |
|---|---|---|---|
| A blocking call in a handler, such as JDBC, `RestTemplate` or `Thread.sleep` | No error, but it holds an event loop thread: with one worker thread, a fast request waits about 0.8 s while a call of 1 s blocks | `Mono.fromCallable(...).subscribeOn(Schedulers.boundedElastic())`: the fast request then answers in a few milliseconds | Boot 3.5, Boot 4.2 |
| `block()` in a handler | 500, and the log says `block()/blockFirst()/blockLast() are blocking, which is not supported in thread webflux-http-nio-2`, or `webflux-http-epoll-2` on Linux x86-64 | Return the `Mono` and compose with `map` and `flatMap` | Boot 3.5, Boot 4.2 |
| A `Mono` that the handler creates but does not return, such as `save(order); return Mono.just("ok");` | 200, and the save never runs | Return it: `return save(order).thenReturn("ok");` | Boot 3.5, Boot 4.2 |
| `subscribe()` inside a handler | 200 before the work is done; an error only reaches the log as `ErrorCallbackNotImplemented` | Return the `Mono` | Boot 3.5, Boot 4.2 |
| `Mono.just(load())` as the fallback of `switchIfEmpty` | `load()` runs on every request, also when the value is there | `Mono.fromCallable(() -> load())` or `Mono.defer` | Boot 3.5, Boot 4.2 |
| A handler that returns an empty `Mono` | 200 with an empty body | `switchIfEmpty(Mono.error(...))` with an exception that the advice maps to 404 | Boot 3.5, Boot 4.2 |
| `@RequestBody` without `@Valid` | The constraints of the record do not run: `{"sku":"","quantity":0}` is accepted | `@Valid @RequestBody` | Boot 3.5, Boot 4.2 |
| Validation errors with the defaults | 400 without the field names | Add the field errors in `handleWebExchangeBindException` | Boot 3.5, Boot 4.2 |
| A request body over 256 KB | 413 | `spring.http.codecs.max-in-memory-size` | Boot 3.5, Boot 4.2 |
| A `Flux` sent as `application/json` | One JSON array, written after the last element: a `Flux` that does not end never answers | `produces = MediaType.APPLICATION_NDJSON_VALUE` or `TEXT_EVENT_STREAM_VALUE`: the first element arrives at once | Boot 3.5, Boot 4.2 |
| A `ThreadLocal` or the MDC read after an operator that switches threads | Empty: a value written to the Reactor context in a `WebFilter` reads as `null` | `spring.reactor.context-propagation=auto` with `io.micrometer:context-propagation` and a `ThreadLocalAccessor` | Boot 3.5, Boot 4.2 |
| Both the Spring MVC and the WebFlux starter, for example to get `WebClient` | Spring MVC starts on Tomcat; `Mono` handlers still answer, on Tomcat threads, and `WebFilter` beans do not run | Remove one starter; `spring.main.web-application-type=reactive` runs WebFlux | Boot 3.5, Boot 4.2 |
| Kotlin `suspend` handlers without `kotlinx-coroutines-reactor` | 500 with `NoClassDefFoundError: kotlinx/coroutines/reactor/MonoKt`, and a `Flow` answers `{}` | `kotlinx-coroutines-reactor` | Boot 3.5, Boot 4.2 |
