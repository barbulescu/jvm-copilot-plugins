---
name: spring-test-code
description: Write, review and fix Spring tests in Java and Kotlin - the Spring TestContext Framework and Spring Boot's test support - for the Spring Boot version of the project (2.7 to 4.2). Chooses the smallest test that covers the behavior (a unit test, a slice such as @WebMvcTest, or @SpringBootTest), keeps the application contexts few, replaces beans with @MockitoBean only where needed, and tests HTTP with MockMvcTester, RestTestClient or a real server. Knows the pitfalls that pass silently or slow the suite, each tested on real Spring Boot versions - a new context for each set of mocks, a mock declared as @Bean that keeps its calls, @MockitoBean ignored in a @TestConfiguration, error bodies that MockMvc does not render, security filters switched off, a failure threshold that hides the cause. Use when writing or reviewing Spring tests, when the suite is slow, or when a Spring test passes or fails unexpectedly. For JUnit use junit-code, for containers testcontainers-code, to upgrade use spring-test-upgrade.
---

# Spring tests

**A Spring test suite gets slow one annotation at a time.** Each test class with another set of `@MockitoBean` fields,
properties, profiles or imports starts its own application context, with its own connection pools and containers. **And
MockMvc is not a server:** a test can see a 404 with an empty body where the application answers with a JSON error. Look
for both first, with `references/pitfalls.md`.

## Rules

- **Choose the smallest test that covers the behavior:** a plain unit test for logic, a slice for one layer, and
  `@SpringBootTest` for the wiring, transactions and a request through all filters.
- **Give Spring test classes the same setup,** so that they share one context: one composed annotation, mocks declared on
  the class with `@MockitoBean(types = ...)`, no `@DirtiesContext`.
- **Replace only what the test cannot use,** such as a remote system. Prefer WireMock and Testcontainers to mocks. Never
  mock the class under test.
- **Declare mocks with `@MockitoBean`** (Spring Boot 3.4+), on the test class or a composed annotation. Never as a
  `Mockito.mock(...)` `@Bean`.
- **Keep the security filters on in web tests,** and authenticate in the test, see the `spring-security-code` skill.
- Never make a test pass with `@DirtiesContext`, a sleep, or a looser assertion. Find the state that leaks.

## 1. Find the setup

| What | Where |
|---|---|
| Spring Boot and Spring Framework version | The parent POM, the Spring Boot plugin, or the BOM |
| Test dependencies | Spring Boot 4: one `spring-boot-starter-<technology>-test` per technology. Before: `spring-boot-starter-test` |
| JUnit version | See the `junit-code` skill. It also covers constructor injection and `@Transactional` in tests |
| Shared setup | Base classes, composed annotations, `@TestConfiguration` classes, `src/test/resources/application*.properties` |
| Number of contexts | `logging.level.org.springframework.test.context.cache=debug` logs `Spring test ApplicationContext cache statistics` with `missCount`: the number of contexts started |

Features by version:

| Feature | Spring Boot | Spring Framework | Before that |
|---|---|---|---|
| `@MockitoBean`, `@MockitoSpyBean`, `@TestBean` | 3.4 | 6.2 | `@MockBean`, `@SpyBean`, removed in 4.0 |
| `@MockitoBean(types = ...)` on the class | 3.4.2 | 6.2.2 | One field for each mock |
| `MockMvcTester` with AssertJ | 3.4 | 6.2 | `MockMvc` with Hamcrest matchers |
| `DynamicPropertyRegistrar` beans | 3.4 | 6.2 | Static `@DynamicPropertySource` methods |
| `RestTestClient` | 4.0 | 7.0 | `TestRestTemplate`, deprecated in 4.2, and `WebTestClient` |
| Unused contexts pause | 4.0 | 7.0 | Contexts keep running while other tests run |

## 2. Choose the test

| Behavior | Test | Spring Boot 4 test starter |
|---|---|---|
| Logic | A plain JUnit test, without Spring | - |
| A controller: mapping, validation, JSON, status codes, security rules | `@WebMvcTest(OrderController.class)` with `MockMvcTester` | `spring-boot-starter-webmvc-test` |
| JSON mapping of a class | `@JsonTest` | `spring-boot-starter-test` |
| JDBC queries and repositories | `@DataJdbcTest` or `@JdbcTest` with Testcontainers, see `spring-jdbc-code` | `spring-boot-starter-data-jdbc-test` |
| An HTTP client | `@RestClientTest`, or WireMock, see `spring-http-clients-code` | `spring-boot-starter-restclient-test` |
| Wiring, transactions, a request through all filters | `@SpringBootTest` with `@AutoConfigureMockMvc` | The test starters of the technologies |
| Error responses, server settings, real HTTP | `@SpringBootTest(webEnvironment = RANDOM_PORT)` with `RestTestClient` | `spring-boot-resttestclient` |

`references/patterns.md` has complete tests in Java and Kotlin for the main rows.

## 3. Keep the contexts few

Spring caches each context by its configuration: the classes and imports, the set of bean overrides such as
`@MockitoBean`, the properties, the profiles, `@DynamicPropertySource` methods, and the web environment. Any difference is
another context. The cache keeps 32 contexts (`spring.test.context.cache.maxSize`) and closes the oldest.

- Put the shared setup in one composed annotation, and the mocks on it with `@MockitoBean(types = ...)`.
- Clean data and reset state after a test, instead of `@DirtiesContext`.
- From Spring Boot 4.0, a context that tests do not use pauses: its `SmartLifecycle` beans, such as message listeners and
  schedulers, stop while another context runs, and start again when a test needs the context.

## 4. Check the pitfalls

Read `references/pitfalls.md`. Search the tests for each one and report which apply. Each one was tested on the versions
in the last column.

## 5. Verify

- Run the whole suite and read the cache statistics: the number of contexts should be close to the number of setups you meant.
- Break the code on purpose, for example the status code of an endpoint, and check that a test fails.
- Compare the number of tests before and after.

## Report

List the tests you changed, the pitfalls you found, the number of contexts before and after, and what you could not check.

## Sources

- [Spring Framework: Testing](https://docs.spring.io/spring-framework/reference/testing.html),
  [Context caching](https://docs.spring.io/spring-framework/reference/testing/testcontext-framework/ctx-management/caching.html),
  [Bean overriding](https://docs.spring.io/spring-framework/reference/testing/testcontext-framework/bean-overriding.html),
  [MockMvcTester](https://docs.spring.io/spring-framework/reference/testing/mockmvc/assertj.html),
  [RestTestClient](https://docs.spring.io/spring-framework/reference/testing/resttestclient.html)
- [Spring Boot: Testing](https://docs.spring.io/spring-boot/reference/testing/index.html)
