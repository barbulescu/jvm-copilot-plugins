---
name: wiremock-code
description: Write, review and fix WireMock tests in Java and Kotlin, with JUnit 5 or 6 and Spring Boot, for the WireMock version of the project (2.35, 3.x, 4.0 beta). Chooses the artifact that works with the project's Jetty and Spring Boot, one server per remote service on a dynamic port, stubs that match what the client must send, exact verification, and tests for errors, timeouts, faults and retries. Knows the pitfalls that pass silently, each tested on real WireMock versions - unmatched requests that do not fail the test, verify that accepts any count, the last stub winning, urlEqualTo and query parameters, templates returned as text, the static DSL talking to port 8080. Use when writing or reviewing tests that call HTTP services, when a WireMock test passes or fails unexpectedly, or when WireMock does not start. To change the WireMock version or leave Spring Cloud Contract, use wiremock-upgrade.
---

# WireMock tests

**A WireMock test can pass without testing anything.** A request that matches no stub gets a 404. If the code turns a 404
into "not found" or an empty list, the test passes. `@WireMockTest` does not fail such a test, although the WireMock
documentation says that it does. Look for this first, with `references/pitfalls.md`.

## Rules

- **Make unmatched requests fail the test:** use `WireMockExtension` with `failOnUnmatchedRequests(true)`. Stub a 404 on
  purpose when the test is about a missing resource.
- **One WireMock server per remote service,** on a dynamic port. The client gets the server's URL from the test, never a
  fixed `localhost:8080`.
- **Match what the client must send, and no more:** `urlPathEqualTo` with `withQueryParam`, `equalToJson` for bodies, the
  headers the service requires.
- **Verify requests that change something with an exact count:** `verify(exactly(1), postRequestedFor(...))`.
- **Test the failure paths:** 4xx and 5xx answers, slow answers against the client's timeout, broken connections, retries.
- Never make a test pass by loosening a stub until anything matches, or by removing a `verify`. Find out what the client sends.

## 1. Find the setup

| What | Where |
|---|---|
| WireMock version and artifact | `com.github.tomakehurst:wiremock-jre8` is 2.x. `org.wiremock:wiremock`, `-standalone` or `-jetty12` is 3.x or 4.0 |
| Integration | `@WireMockTest`, `WireMockExtension`, `WireMockServer`, `WireMockRule` (JUnit 4), `@EnableWireMock` (`wiremock-spring-boot`), `@AutoConfigureWireMock` (Spring Cloud Contract) |
| Spring Boot version | The parent POM, the Spring Boot plugin, or the BOM |
| Java version | The build, see the `java-code` skill |
| How clients get their URL | Properties such as `user-service.url`, `@DynamicPropertySource`, constructor arguments |

WireMock versions in December 2026:

| WireMock | Artifact | Runs on Java | Jetty | Status |
|---|---|---|---|---|
| 2.35.2 | `com.github.tomakehurst:wiremock-jre8`, `-standalone` | 8 | 9.4 | Old. Spring Cloud Contract 4.x still brings it |
| 3.13.3 | `org.wiremock:wiremock`, `-standalone` | 11 | 11 | Current |
| 3.13.3 | `org.wiremock:wiremock-jetty12` | 17 | 12.1 | Current, for Spring Boot 3 and 4 |
| 4.0.0-beta.47 | `org.wiremock:wiremock`, `-standalone`, with `wiremock-junit5` | 17 | 12.1 | Beta, with breaking changes between betas |

Choose the artifact:

| Project | Artifact |
|---|---|
| Spring Boot 3 or 4 | `org.wiremock.integrations:wiremock-spring-boot` 4.4.5, which brings `wiremock-jetty12`. Or `wiremock-jetty12` or `wiremock-standalone` alone |
| Other projects | `org.wiremock:wiremock` |
| Conflicts with the project's Jetty, Jackson or Guava | `org.wiremock:wiremock-standalone`, which shades them |

**`org.wiremock:wiremock` 3.x does not start under Spring Boot 3 or 4.** Spring Boot manages Jetty 12, and the test fails
with `Jetty 11 is not present and no suitable HttpServerFactory extension was found`.

## 2. Write or review the test

Read `references/patterns.md`. It has complete tests in Java and Kotlin, the failure paths, and Spring Boot with
`wiremock-spring-boot`. Check each test in this order:

1. Unmatched requests fail the test, or each call is verified.
2. The server runs on a dynamic port, and the client gets its URL from the test.
3. Stubs match the path, the query parameters, the body and the required headers, without matching any request.
4. Calls that change something are verified with `exactly(n)`.
5. Errors, timeouts and faults have their own tests.

## 3. Check the pitfalls

Read `references/pitfalls.md`. Search the tests for each one and report which apply. Each one was tested on the versions
in the last column.

## 4. Verify

- Run the tests and count them.
- Break one stub on purpose, for example its path, and check that the test fails. If it still passes, the test does not
  check the call.
- Read the WireMock log of a failing test. It shows the closest stub and the difference.

## Report

List the tests you changed, the pitfalls you found, and what you could not check.

## Sources

- [JUnit 5+ Jupiter](https://wiremock.org/docs/junit-jupiter/), [Stubbing](https://wiremock.org/docs/stubbing/),
  [Request matching](https://wiremock.org/docs/request-matching/), [Verifying](https://wiremock.org/docs/verifying/),
  [Response templating](https://wiremock.org/docs/response-templating/)
- [Spring Boot integration](https://wiremock.org/docs/spring-boot/), [Jetty 12](https://wiremock.org/docs/jetty-12/)
