---
name: spring-http-clients-code
description: Write, review and fix HTTP clients in Spring applications in Java and Kotlin - RestClient, HTTP interfaces with @HttpExchange and @ImportHttpServices, WebClient and RestTemplate - with the features of the project's Spring Boot version (3.2 to 4.2). Builds clients from the RestClient.Builder of Spring Boot, with timeouts, URI templates and error handling, tested with MockRestServiceServer or WireMock. Knows the pitfalls that hang threads or send the wrong request without an error, tested on Spring Boot 3.5 and 4.2 - RestClient.create() that ignores the timeouts and redirects of Spring Boot, retrieve() that sends nothing, query strings built by concatenation, a plus sign that the server reads as a space, the 5 connections per host of Apache HttpClient, error bodies in exception messages, withTimeout that does not stop a RestClient call. Use when writing or reviewing code that calls HTTP services, or when a call hangs or sends wrong data. For WireMock, use wiremock-code; to upgrade, spring-http-clients-upgrade.
---

# HTTP clients in Spring

**A client from `RestClient.create()` has no read timeout.** It ignores the timeouts and the redirects that Spring Boot
configures, so a slow service blocks the calling thread for as long as it likes. **And `retrieve()` alone sends
nothing:** the request goes out with `body()`, `toEntity()` or `toBodilessEntity()`. Look for both first, with
`references/pitfalls.md`.

## Rules

- **Build clients from the `RestClient.Builder` that Spring Boot provides** (Spring Boot 3.2+), never with
  `RestClient.create()`, `RestClient.builder()` or `new RestTemplate()`. Only the builder of Spring Boot applies the
  properties, the customizers, the JSON settings and the observations.
- **Set a connect and a read timeout for every client:** `spring.http.clients.connect-timeout` and `read-timeout` on
  Spring Boot 4, `spring.http.client.*` on 3.4 and 3.5.
- **Put values in URI templates:** `uri("/search?q={q}", query)`, never `"/search?q=" + query`.
- **End each request with a terminal call,** and decide what a 4xx or 5xx means: `onStatus`, `exchange`, or the exception.
- **Use an HTTP interface for a remote API with several endpoints:** `@HttpExchange` methods, registered with
  `@ImportHttpServices` on Spring Boot 4.
- **Test each client against a fake server:** `MockRestServiceServer` with `@RestClientTest`, or WireMock with the
  `wiremock-code` skill.

## 1. Find the setup

| What | Where |
|---|---|
| Spring Boot and Spring Framework version | The parent POM, the Spring Boot plugin, or the BOM |
| The clients | `RestClient`, `RestTemplate`, `WebClient`, `@HttpExchange`, `@FeignClient` in the code |
| The HTTP library | Spring Boot picks one from the class path: Apache HttpClient, Jetty, Reactor Netty, or the JDK client |
| Timeouts and redirects | `spring.http.clients.*` (Spring Boot 4), `spring.http.client.*` (3.4 and 3.5), or a `ClientHttpRequestFactory` bean |

Features by version:

| Feature | Spring Boot | Spring Framework | Before that |
|---|---|---|---|
| `RestClient`, and a `RestClient.Builder` bean | 3.2 | 6.1 | `RestTemplate`, or `WebClient` with `block()` |
| HTTP interfaces on `RestClient`: `RestClientAdapter` | 3.2 | 6.1 | HTTP interfaces on `WebClient` (Spring Framework 6.0) |
| `spring.http.client.connect-timeout`, `read-timeout`, `redirects`, `factory` | 3.4 | 6.2 | A `ClientHttpRequestFactory` bean |
| `spring.http.clients.connect-timeout`, `read-timeout`, `redirects`, `imperative.factory` | 4.0 | 7.0 | `spring.http.client.*` |
| `@ImportHttpServices`, and `spring.http.serviceclient.<group>.*` | 4.0 | 7.0 | `HttpServiceProxyFactory` by hand |
| `@Retryable` and `@EnableResilientMethods` in Spring Framework | 4.0 | 7.0 | Spring Retry |
| `RestTemplate` deprecated for removal | 4.2 | 7.1 | - |

## 2. Choose the client

| Need | Use |
|---|---|
| Calls from a servlet application, also with virtual threads | `RestClient` |
| A remote API with several endpoints | An HTTP interface on `RestClient` |
| A reactive application, or many calls in parallel without threads | `WebClient`, and never `block()` on an event loop thread |
| Existing `RestTemplate` code | Move it to `RestClient`: the `spring-http-clients-upgrade` skill |
| Kotlin coroutines | `WebClient` with `awaitBody()`, or `RestClient` in `runInterruptible(Dispatchers.IO)`: read `references/coroutines.md` |

`references/patterns.md` has complete examples in Java and Kotlin, with their tests.

## 3. Handle errors

`retrieve()` throws `HttpClientErrorException` for 4xx and `HttpServerErrorException` for 5xx, with subclasses such as
`HttpClientErrorException.NotFound`, also for HTTP interfaces. Choose per call:

- `onStatus(HttpStatusCode::is4xxClientError, handler)` turns a status into your own exception.
- `exchange((request, response) -> ...)` gives the status and the body without an exception.
- Catch `HttpClientErrorException.NotFound` where a missing resource is a normal answer, and return an `Optional`.
- Retry only what is safe to repeat: `GET`, or calls with an idempotency key.

## 4. Check the pitfalls

Read `references/pitfalls.md`. Search the code for each one and report which apply. Each one was tested on the versions
in the last column. In Kotlin coroutines, read `references/coroutines.md` too: `withTimeout` does not stop a blocking call.

## 5. Verify

- Run the tests of the clients against a fake server, with the cases of errors and of slow answers.
- Check the timeouts with a slow answer: WireMock `withFixedDelay`, or a delay in the fake server.
- Read the requests that the fake server received: the path, the query string and the body.

## Report

List the clients you changed, the pitfalls you found, and what you could not check.

## Sources

- [Spring Framework: REST clients](https://docs.spring.io/spring-framework/reference/integration/rest-clients.html)
- [Spring Boot: Calling REST services](https://docs.spring.io/spring-boot/reference/io/rest-client.html)
- [Spring Framework: URI encoding](https://docs.spring.io/spring-framework/reference/web/webmvc/mvc-uri-building.html#uri-encoding)
