# Spring Boot features by version

"Since" is the first Spring Boot version that has the feature. `tests/spring-boot/VerifyVersions.main.kts` in the repository
of this plugin checks it against the published artifacts.

## Configuration and runtime

| Feature | Since | Before that |
|---|---|---|
| Immutable configuration properties | 2.2 | Class with setters |
| `@ConfigurationPropertiesScan` | 2.2 | `@EnableConfigurationProperties(X.class)` |
| `spring.config.import` | 2.4 | `spring.config.additional-location` |
| SSL bundles | 3.1 | Key store settings for each client and server |
| Graceful shutdown | 2.3 | Own shutdown hook |
| Virtual threads | 3.2 | Thread pool with a fixed size |

- Immutable properties need `@ConstructorBinding` on the class from 2.2 to 2.7. Records do not need it from 2.6, and
  nothing needs it from 3.0, unless there are several constructors.
- Graceful shutdown is off by default until 3.3: `server.shutdown=graceful`.
- Virtual threads need Java 21 and `spring.threads.virtual.enabled=true`. Connection pools stay limited: more threads
  only wait there. Before Java 24, a `synchronized` block around blocking calls holds the real thread.

## Web and HTTP clients

| Feature | Since | Before that |
|---|---|---|
| `ProblemDetail` | 3.0 | Own error class |
| `@HttpExchange` interfaces | 3.0 | Own client class, or OpenFeign |
| `RestClient` | 3.2 | `RestTemplate` |
| Constraints on controller parameters | 3.2 | `@Validated` on the class, and a handler for `ConstraintViolationException` |
| `@ImportHttpServices` | 4.0 | Create each proxy with `HttpServiceProxyFactory` |
| API versioning | 4.0 | Version in the path or a header condition |
| Block requests to internal addresses | 4.1 | Check the address yourself before the request |

`RestTemplate` is deprecated from 4.2. Use `RestClient` for new code from 3.2. Use `WebClient` only in reactive
applications. **Always set a connect and a read timeout.** Build clients from the injected builder, because only then
metrics and tracing work. From 4.0 it needs `spring-boot-starter-restclient`.

## Data and messaging

| Feature | Since | Before that |
|---|---|---|
| `JdbcClient` | 3.2 | `NamedParameterJdbcTemplate` |
| `JmsClient` | 4.0 | `JmsTemplate` |

## Beans and resilience

| Feature | Since | Before that |
|---|---|---|
| `@Fallback` beans | 3.4 | `@Primary` on the other bean |
| `BeanRegistrar` | 4.0 | `BeanDefinitionRegistryPostProcessor` |
| `@Retryable`, `@ConcurrencyLimit` | 4.0 | Spring Retry or Resilience4j |
| gRPC | 4.1 | Spring gRPC, or a community starter |

The new `@Retryable` is in `org.springframework.resilience.annotation` and needs `@EnableResilientMethods`. Retry only
operations that can run twice without harm.

## Security

| Feature | Since | Before that |
|---|---|---|
| `SecurityFilterChain` bean | 2.4 | `WebSecurityConfigurerAdapter`, removed in 3.0 |
| `authorizeHttpRequests` | 2.5 | `authorizeRequests`, removed in 4.0 |
| `csrf.spa()` | 4.0 | `CsrfTokenRequestAttributeHandler`, see the upgrade guide to 3.0 |

`requestMatchers("/path")` needs 3.0. Before that, write `antMatchers` or `mvcMatchers`.

## Tests

| Feature | Since | Before that |
|---|---|---|
| `@DynamicPropertySource` | 2.2 | `ApplicationContextInitializer` |
| `@ServiceConnection` | 3.1 | `@DynamicPropertySource` |
| `@MockitoBean` | 3.4 | `@MockBean`, removed in 4.0 |
| `MockMvcTester` | 3.4 | `MockMvc` with Hamcrest matchers |
| `RestTestClient` | 4.0 | `TestRestTemplate`, or `WebTestClient` |

`@DynamicPropertySource` needs 2.2.6 or newer.

## Operation

| Feature | Since | Before that |
|---|---|---|
| Liveness and readiness | 2.3 | Own health endpoints |
| `Observation` API | 3.0 | Micrometer `Timer`, and Spring Cloud Sleuth for traces |
| Docker Compose at development time | 3.1 | Start the containers by hand |
| Structured logging | 3.4 | Logstash encoder |

## Traps

All of these compile and start. Tested on 2.7.18, 3.1.12, 3.2.12 and 4.2.1, jspecify on 3.5.16
and 4.0.11:

| Code | What really happens |
|---|---|
| A method calls another method of the **same class** that has `@Transactional`, `@Async`, `@Cacheable` or `@PreAuthorize` | The annotation is ignored. Move the method to another bean |
| `@Transactional` method throws a **checked** exception | The changes are **committed**. Use unchecked exceptions, or `rollbackFor = Exception.class` |
| `@Transactional` on a package-private method | Ignored before 3.0. Make the method public there |
| `@Async` without `@EnableAsync` | Runs on the caller's thread. The same applies to `@Scheduled`, `@Cacheable` and `@Retryable` without their `@Enable` annotation |
| `final` method of a class with a proxy | Runs on the proxy, where all fields are `null`. In Kotlin, use the `plugin.spring` compiler plugin |
| `@RequestBody` without `@Valid` | Constraints are ignored |
| `@Min` on a controller parameter | Ignored before 3.2, unless the class has `@Validated` |
| `@Validated` on a controller class | A violation returns **500**, until you handle `ConstraintViolationException` |
| `@Configuration(proxyBeanMethods = false)`, and one `@Bean` method calls another | Creates a second object. Take the bean as a method parameter |
| `@Nullable` from jspecify on a request parameter | Ignored before 4.0: a request without it gets **400**. Use `org.springframework.lang.Nullable` there. An injected dependency has the same problem, but stops the start |
| `@ConfigurationProperties` with a nested object without `@Valid` | From 3.4, its constraints are ignored |

From the documentation, not tested here:

- `@Scheduled` methods share one thread by default. A slow one delays all others: `spring.task.scheduling.pool.size`.
- `spring.jpa.open-in-view` is on by default. It keeps a database connection for the whole request and hides lazy
  loading in the controller. Set it to `false` in new applications. In existing ones, propose it as a separate change.
- A `@TransactionalEventListener` runs after the commit. Its own database changes need `@Transactional(propagation =
  REQUIRES_NEW)`.
- Unknown keys in `application.yml` are ignored without a warning. A typing error means the default value is used.
