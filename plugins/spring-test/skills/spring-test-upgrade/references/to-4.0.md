# Spring tests from Spring Boot 3.5 to 4.x

Spring Boot 4.0 brings Spring Framework 7.0, 4.1 brings 7.0, and 4.2 brings 7.1. Replace `@MockBean` and `@SpyBean`
first, on Spring Boot 3.5: `mockito-bean.md`.

## Dependencies

Spring Boot 4 has a test starter for each technology. `spring-boot-starter-test` still brings JUnit, Mockito, AssertJ and
`@SpringBootTest`, but no slice of a technology.

| The tests use | Spring Boot 4 test starter |
|---|---|
| `@WebMvcTest`, `@AutoConfigureMockMvc`, `TestRestTemplate`, `RestTestClient` | `spring-boot-starter-webmvc-test` |
| `@WebFluxTest`, `WebTestClient` | `spring-boot-starter-webflux-test` |
| `@DataJdbcTest` | `spring-boot-starter-data-jdbc-test` |
| `@JdbcTest`, `@AutoConfigureTestDatabase` | `spring-boot-starter-jdbc-test` |
| `@DataJpaTest`, `TestEntityManager` | `spring-boot-starter-data-jpa-test` |
| `@RestClientTest`, `MockRestServiceServer` | `spring-boot-starter-restclient-test` |
| `@WithMockUser`, Spring Security in a slice | `spring-boot-starter-security-test` |

Each test starter brings the main starter, so a project with `spring-boot-starter-webmvc` adds
`spring-boot-starter-webmvc-test` with test scope. `TestRestTemplate` also needs `spring-boot-starter-restclient`, because
it is built with the `RestTemplateBuilder` of that module.

## Does not compile

| Error | Change |
|---|---|
| `package org.springframework.boot.test.mock.mockito does not exist` | `@MockitoBean` and `@MockitoSpyBean`: `mockito-bean.md` |
| `package org.springframework.boot.test.autoconfigure.web.servlet does not exist`, and the same for the other slices | The new package, from the table below, and its test starter |
| `package org.springframework.boot.test.web.client does not exist` | `TestRestTemplate` is in `org.springframework.boot.resttestclient`, in `spring-boot-resttestclient` |
| `package org.springframework.boot.webmvc.test.autoconfigure does not exist` | The test starter of the technology is missing |

## New packages

The slices of each technology are in `org.springframework.boot.<technology>.test.autoconfigure`, in the module
`spring-boot-<technology>-test`. The classes that most tests use:

| Spring Boot 3.5 | Spring Boot 4 | Module |
|---|---|---|
| `org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest` | `org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest` | `spring-boot-webmvc-test` |
| `org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc` | `org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc` | `spring-boot-webmvc-test` |
| `org.springframework.boot.test.autoconfigure.web.reactive.WebFluxTest` | `org.springframework.boot.webflux.test.autoconfigure.WebFluxTest` | `spring-boot-webflux-test` |
| `org.springframework.boot.test.autoconfigure.web.reactive.AutoConfigureWebTestClient` | `org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient` | `spring-boot-webtestclient` |
| `org.springframework.boot.test.autoconfigure.data.jdbc.DataJdbcTest` | `org.springframework.boot.data.jdbc.test.autoconfigure.DataJdbcTest` | `spring-boot-data-jdbc-test` |
| `org.springframework.boot.test.autoconfigure.jdbc.JdbcTest` | `org.springframework.boot.jdbc.test.autoconfigure.JdbcTest` | `spring-boot-jdbc-test` |
| `org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase` | `org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase` | `spring-boot-jdbc-test` |
| `org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest` | `org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest` | `spring-boot-data-jpa-test` |
| `org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager` | `org.springframework.boot.jpa.test.autoconfigure.TestEntityManager` | `spring-boot-jpa-test` |
| `org.springframework.boot.test.autoconfigure.web.client.RestClientTest` | `org.springframework.boot.restclient.test.autoconfigure.RestClientTest` | `spring-boot-restclient-test` |
| `org.springframework.boot.test.autoconfigure.web.client.AutoConfigureMockRestServiceServer` | `org.springframework.boot.restclient.test.autoconfigure.AutoConfigureMockRestServiceServer` | `spring-boot-restclient-test` |
| `org.springframework.boot.test.web.client.TestRestTemplate` | `org.springframework.boot.resttestclient.TestRestTemplate` | `spring-boot-resttestclient` |
| `org.springframework.boot.test.autoconfigure.properties.PropertyMapping` | `org.springframework.boot.test.context.PropertyMapping` | `spring-boot-test` |

`@SpringBootTest`, `@TestConfiguration`, `@JsonTest`, `@LocalServerPort`, `OutputCaptureExtension` and
`ApplicationContextRunner` keep their packages. `@AutoConfigureObservability` is gone: use `@AutoConfigureMetrics` from
`spring-boot-micrometer-metrics-test` and `@AutoConfigureTracing` from `spring-boot-micrometer-tracing-test`.

## Behaves differently

| Change | What happens | Fix | Tested on |
|---|---|---|---|
| `@Mock` and `@Captor` fields in a Spring test | Spring Boot 3.5 set them, Spring Boot 4 leaves them null, and the test fails with a `NullPointerException` | `@ExtendWith(MockitoExtension.class)` on the class, or `@MockitoBean` if the mock should be a bean | Boot 3.5, 4.2 |
| `TestRestTemplate` in a `@SpringBootTest` | No bean without an annotation: `No qualifying bean of type 'org.springframework.boot.resttestclient.TestRestTemplate'` | `@AutoConfigureTestRestTemplate`, or better `RestTestClient` with `@AutoConfigureRestTestClient`: `TestRestTemplate` is deprecated for removal in Spring Boot 4.2 | Boot 3.5, 4.2 |
| `@AutoConfigureTestRestTemplate` without `spring-boot-starter-restclient` | The context does not start: `java.lang.NoClassDefFoundError: org/springframework/boot/restclient/RestTemplateBuilder` | Add `spring-boot-starter-restclient` with test scope, or use `RestTestClient` | Boot 4.2 |
| `RestTestClient` in a `@SpringBootTest` | No bean without `@AutoConfigureRestTestClient`: `No qualifying bean of type 'org.springframework.test.web.servlet.client.RestTestClient'` | Add `@AutoConfigureRestTestClient` | Boot 4.2 |
| A `@WebMvcTest` that imports a `SecurityFilterChain`, with `spring-security-test` but without `spring-boot-starter-security-test` | The context does not start: `No qualifying bean of type 'org.springframework.security.config.annotation.web.builders.HttpSecurity'` | Add `spring-boot-starter-security-test` | Boot 4.2 |
| Contexts in the cache | Spring Framework 7 pauses a context that tests do not use: its message listeners and schedulers stop, and start again when a test needs the context | Nothing, unless a test relies on a listener of another context | Boot 3.5, 4.2 |
| `@AutoConfigureMockMvc(webClientEnabled = false, webDriverEnabled = false)` | Does not compile: the HtmlUnit settings moved | `@AutoConfigureMockMvc(htmlUnit = @AutoConfigureMockMvc.HtmlUnit(webClient = false, webDriver = false))` | Boot 4.2 |
| `SpringRunner` and `SpringJUnit4ClassRunner` | Deprecated in Spring Framework 7.0 | Move the tests to JUnit Jupiter: the `junit-upgrade` skill | Spring Framework 6.2, 7.0 |
| `SpringExtension` and the `ExtensionContext` | Spring Framework 7.0 uses the `ExtensionContext` of the test method, so that `@Nested` classes get the right beans. A `TestExecutionListener` that relied on the old scope can break | `@SpringExtensionConfig(useTestClassScopedExtensionContext = true)` on the class | Release notes |
