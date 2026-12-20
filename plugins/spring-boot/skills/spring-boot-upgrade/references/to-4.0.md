# Spring Boot 3.5 to 4.0

Spring Boot is now split into many small modules, JSON uses Jackson 3, and Spring Framework 7, Security 7 and Hibernate
7 come with it. Finish the list at the end of [to-3.5.md](to-3.5.md) first.

## The most dangerous change: features that turn off

Auto-configuration now comes from a module for each technology. A library alone does not activate it any more. **There
is no error.** Tested on 4.0.11: with only `flyway-core` as a dependency, the application starts and the database
migrations do not run.

| You have | Replace it with |
|---|---|
| `flyway-core` | `spring-boot-starter-flyway`. Keep the database module, such as `flyway-database-postgresql` |
| `liquibase-core` | `spring-boot-starter-liquibase` |
| `spring-kafka` | `spring-boot-starter-kafka` |
| `spring-boot-starter-batch` | `spring-boot-starter-batch-jdbc`. The old name now keeps the job data **only in memory** |
| `RestClient.Builder` or `RestTemplateBuilder` from `spring-boot-starter-web` | Add `spring-boot-starter-restclient`. The web starter no longer brings them. This one fails visibly |
| `spring-security-test` | `spring-boot-starter-security-test`. Without it, `@WithMockUser` can have no effect |
| `spring-boot-starter-aop` | `spring-boot-starter-aspectj`, only if you write aspects yourself or use annotations such as `@Timed` |
| `spring-boot-starter-tomcat` as `provided` in a WAR | `spring-boot-starter-tomcat-runtime` |
| `spring-boot-starter-web`, `-web-services`, `-oauth2-*` | They still work, but are deprecated: `-webmvc`, `-webservices`, `-security-oauth2-*` |

Two safe ways:

1. **In two commits,** best for large applications. First add `spring-boot-starter-classic` and
   `spring-boot-starter-test-classic`, which bring all modules as before. Fix the code and release. Then remove both and
   add the starters one by one.
2. Directly, for small applications.

In both cases compare `/actuator/conditions` with the report from 3.5. Every auto-configuration that is missing needs an
explanation.

Test starters follow the same pattern: for each `spring-boot-starter-<name>` there is a `spring-boot-starter-<name>-test`.

## Does not compile

| Change | What to do |
|---|---|
| Classes moved to the packages of their modules, such as `EntityScan`, `AutoConfigureMockMvc`, `TestRestTemplate` | Fix the imports: `org.springframework.boot.persistence.autoconfigure.EntityScan`, `org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc`, `org.springframework.boot.resttestclient.TestRestTemplate` |
| `@MockBean`, `@SpyBean` removed | `@MockitoBean`, `@MockitoSpyBean` |
| `@SpringBootTest` provides no `MockMvc`, `WebClient` or `TestRestTemplate` | Add `@AutoConfigureMockMvc`, `@AutoConfigureTestRestTemplate` or `@AutoConfigureRestTestClient` |
| `@Mock` and `@Captor` fields are `null` | Add `@ExtendWith(MockitoExtension.class)` |
| Testcontainers 2: `postgresql`, `junit-jupiter` | `testcontainers-postgresql`, `testcontainers-junit-jupiter`. JUnit 4 support is gone |
| Undertow, Spock and the launch script in the JAR are gone | Tomcat or Jetty. Spock works again from 4.1. Start with `java -jar` |
| Spring Retry and REST Assured have no managed version | Use `@Retryable` from `org.springframework.resilience.annotation` with `@EnableResilientMethods`, or set a version |
| `HttpHeaders` is not a `MultiValueMap` | Use its own methods |
| Spring's own null annotations changed to jspecify | Kotlin code can stop compiling: handle the `null`. Actuator endpoint parameters need `org.jspecify.annotations.Nullable`. For your own code, see below |
| Security: `.and()`, `authorizeRequests`, `AntPathRequestMatcher` removed | See the preparation list |
| Hibernate: `Session.save`, `update`, `delete`, `load` removed | `persist`, `merge`, `remove`, `getReference` |
| `hibernate-jpamodelgen` | `hibernate-processor` |

## Jackson 3

The packages change from `com.fasterxml.jackson` to `tools.jackson`. **Exception:** the annotations in
`com.fasterxml.jackson.annotation`, such as `@JsonProperty`, stay.

| Jackson 2 | Jackson 3 |
|---|---|
| `ObjectMapper` bean, `new ObjectMapper()` | `JsonMapper`, built with `JsonMapper.builder()`. It cannot be changed later. **Declare your bean as `JsonMapper`:** Spring Boot ignores a bean of type `ObjectMapper` |
| `Jackson2ObjectMapperBuilderCustomizer` | `JsonMapperBuilderCustomizer` |
| `JsonSerializer`, `SerializerProvider` | `ValueSerializer`, `SerializationContext` |
| `JsonProcessingException`, checked | `JacksonException`, unchecked. Check every `catch` |
| `@JsonComponent`, `@JsonMixin` | `@JacksonComponent`, `@JacksonMixin` |
| `spring.jackson.read.*`, `write.*` | `spring.jackson.json.read.*`, `write.*` |

**Trap:** `@JsonSerialize`, `@JsonDeserialize` and `@JsonNaming` are in `com.fasterxml.jackson.databind.annotation`, so
they change. If some library still brings Jackson 2, the old import compiles, and **Jackson 3 ignores it silently.**
Search for all imports of `com.fasterxml.jackson.databind` and `.core`. None may be left, except on purpose.

The JSON itself also changes. Tested on 3.5.16 and 4.0.11:

| | 3.5 | 4.0 |
|---|---|---|
| Order of the properties | As in the class | **Alphabetical** |
| Enum with its own `toString()` | `"RED"` | **The text from `toString()`** |
| `java.util.Date` | `1970-01-01T00:00:00.000+00:00` | `1970-01-01T00:00:00.000Z` |
| `null` for an `int` in a request | 0 | **400** |
| Extra text after the JSON in a request | Accepted | **400** |

`spring.jackson.use-jackson2-defaults=true` restores all five. For a public API, set it during the upgrade. Then decide
about each change with the owners of the clients. Data that was stored as JSON, in a database, cache or queue, needs the
same check.

If a library still needs Jackson 2, add `spring-boot-jackson2` and set
`spring.http.converters.preferred-json-mapper=jackson2`. This keeps the old annotations working too. It is deprecated,
so write down when it must go.

## Null annotations

The null annotations in `org.springframework.lang` are deprecated: `@Nullable`, `@NonNull`, `@NonNullApi` and
`@NonNullFields`. They still work on 4.0 to 4.2, so migrate them to jspecify after the upgrade, as a separate change.
**Not before:** Spring Boot 3 does not see the jspecify `@Nullable`, and a request without an optional parameter gets 400.

**With OpenRewrite this happens during the upgrade,** because `UpgradeSpringBoot_4_0` includes the recipe for it. Tested
on a small application:

| Code | After the recipe | What to do |
|---|---|---|
| `@Nullable` on fields, parameters, results, arrays and nested types | Correct | Nothing |
| `@Nullable String... parts` | Import changed, position not. **It now means that the elements can be null, not the array** | Write `String @Nullable ... parts`. List all varargs before you run the recipe |
| `@NonNullApi`, `@NonNullFields` in `package-info.java` | Unchanged | Replace both with `@NullMarked`. It also covers generic types, so check the result with NullAway |

The `jspecify` plugin, if it is installed, describes the whole migration and the setup of NullAway.

## Behaves differently: the rest

| Change | What to check |
|---|---|
| **`javax.annotation.PostConstruct` and `javax.inject.Inject` are ignored** | Search for them, also in libraries. The method is simply not called |
| **Properties renamed: `server.error.*` to `spring.web.error.*`,** `server.servlet.encoding.*` to `spring.servlet.encoding.*` | Without the new name, error responses lose the message and other fields |
| Tracing properties renamed: `management.otlp.tracing.*`, `management.zipkin.tracing.*`, `management.tracing.enabled` | Traces are not exported. The new names start with `management.opentelemetry` and `management.tracing.export` |
| RabbitMQ retries: `max-attempts` is now `max-retries`, and **the first delivery does not count** | Set the old value minus 1. The default of 3 now means 4 deliveries |
| Properties renamed: `spring.data.mongodb.uri`, `host` and others to `spring.mongodb.*`, `spring.session.redis` to `spring.session.data.redis` | Without the new name, the application connects to `localhost`. Use the properties migrator of the latest patch |
| MongoDB has no default for `UUID` and `BigDecimal` | Set `spring.mongodb.representation.uuid` and `spring.data.mongodb.representation.big-decimal` to what the stored data uses |
| `/actuator/health` contains the groups `liveness` and `readiness` | Scripts that compare the JSON |
| `HttpMessageConverter` beans are not supported | `ServerHttpMessageConvertersCustomizer` and `ClientHttpMessageConvertersCustomizer` |
| `server.forward-headers-strategy` has no effect in a WAR | Register `ForwardedHeaderFilter` yourself |
| Optional Maven dependencies are not in the JAR | `includeOptional` in the plugin, if you need them |
| DevTools live reload is off | `spring.devtools.livereload.enabled=true` |
| Redirects to the login page are relative | Tests that compare the `Location` header |
| CORS preflight requests are not rejected when the configuration is empty | Security tests |
| Native queries return `java.time` types, not `java.sql` | `ClassCastException` on `Timestamp`. `hibernate.query.native.prefer_jdbc_datetime_types=true` for a short time |
| An entity that refers to a detached one with cascade `PERSIST` fails with `EntityExistsException` | `merge` it first, or remove the cascade |
| `@Nested` test classes get their beans in another way | Own `TestExecutionListener` classes |

For single-page applications, `http.csrf(csrf -> csrf.spa())` replaces the token handler from the step to 3.0.

A library that supports both Spring Boot 3 and 4 in one artifact is not recommended. Publish two versions.
