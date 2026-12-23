# WireMock pitfalls

Each entry was tested on the versions in the last column. The test of this skill repeats them. 2 is 2.35.2, 3 is 3.13.3,
4 is 4.0.0-beta.47.

## Tests that pass without testing

| Pitfall | What happens | Fix | Tested on |
|---|---|---|---|
| A request that matches no stub, with `@WireMockTest` or a default `WireMockExtension` | WireMock answers 404. If the code turns 404 into "not found", the test passes. **The extension does not fail the test**, although the WireMock documentation says it does | `WireMockExtension` with `failOnUnmatchedRequests(true)`: the test fails with `A request was unmatched by any stub mapping` | 2, 3, 4 |
| A request that matches no stub, with a `WireMockServer` started by hand or `wiremock-spring-boot` | The same 404, and nothing checks it | `server.checkForUnmatchedRequests()` in `@AfterEach` | 2, 3, 4, Spring Boot 3.5.16, 4.2.1 |
| `verify(postRequestedFor(...))` | Passes for one request or more: a client that sends the order three times passes | `verify(exactly(1), postRequestedFor(...))` | 2, 3, 4 |
| `{{...}}` in a body without `withTransformers("response-template")` | WireMock 3 and 4 return the template text | `withTransformers("response-template")`, or `globalTemplating(true)` for all stubs | 3, 4 |
| `withTransformers("response-template")` on WireMock 2 | Without the registered transformer, the template text is returned | `wireMockConfig().extensions(new ResponseTemplateTransformer(false))` | 2 |

## The wrong stub answers

| Pitfall | What happens | Fix | Tested on |
|---|---|---|---|
| Two stubs match the same request | The stub added last wins: a general stub added after a specific one hides it | `atPriority(1)` on the specific stub. 1 is the highest priority | 2, 3, 4 |
| `urlEqualTo("/users")` and a query | `urlEqualTo` compares path and query: `/users?page=2` gets a 404 | `urlPathEqualTo("/users")` with `withQueryParam("page", equalTo("2"))` | 2, 3, 4 |
| `equalToJson` and a field that the stub does not name | No match | `equalToJson(json, false, true)`, if the extra field does not matter | 2, 3, 4 |
| `equalToJson` and an array in another order | No match | `equalToJson(json, true, false)`, if the order does not matter | 2, 3, 4 |

Spaces and line breaks in JSON do not matter for `equalToJson`.

## Setup

| Pitfall | What happens | Fix | Tested on |
|---|---|---|---|
| The static `stubFor(...)` with a `WireMockExtension` | The static DSL talks to `localhost:8080`: `Connection refused`, or another WireMock that runs there | `userService.stubFor(...)` on the extension, or `configureStaticDsl(true)` | 2, 3, 4 |
| `org.wiremock:wiremock` 3 with Spring Boot 3 or 4 | Spring Boot manages Jetty 12, WireMock needs Jetty 11: `Jetty 11 is not present and no suitable HttpServerFactory extension was found` | `wiremock-spring-boot`, `org.wiremock:wiremock-jetty12` or `org.wiremock:wiremock-standalone` | Spring Boot 3.5.16, 4.2.1 |
| Spring Cloud Contract WireMock 4.x | It brings WireMock 2.35.2. Next to WireMock 3, the classes of both are on the class path and the context fails: `NoSuchMethodError: 'void com.github.tomakehurst.wiremock.extension.responsetemplating.ResponseTemplateTransformer.<init>(boolean)'` | Replace it with `wiremock-spring-boot`, see `wiremock-upgrade` | Spring Boot 3.5.16 |
| One `WireMockServer` in a static field for all tests | Stubs and requests of one test stay for the next, so the result depends on the order | `server.resetAll()` in `@BeforeEach`, or `WireMockExtension`, which resets before each test | 2, 3, 4 |
