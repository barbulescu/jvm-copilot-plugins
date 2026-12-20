# Spring Boot 3.0 to 3.5

Five small steps. Most problems come from changed defaults.

## Does not compile or start

| Change | Version | What to do |
|---|---|---|
| A health group names an indicator that does not exist | 3.1 | Fix the name |
| **`-parameters` is required.** Without it, `@PathVariable String id` fails at runtime with 500, not at start | 3.2 | The Spring Boot parent and Gradle plugin set it. With only the BOM, configure the compiler plugin. Also check Kotlin: `-java-parameters` |
| `org.springframework.boot.loader.JarLauncher` | 3.2 | `org.springframework.boot.loader.launch.JarLauncher`. Look in Dockerfiles |
| Flyway does not support PostgreSQL, DB2 and others | 3.3 | Add `flyway-database-postgresql` or the matching module |
| `ddl-auto=validate` fails for enum columns | 3.1, Hibernate 6.2 | Set the type with `@JdbcTypeCode`, or migrate the column |
| `DynamicPropertyRegistry` as a parameter of a `@Bean` method | 3.4 | Use `@ServiceConnection`, or return a `DynamicPropertyRegistrar` |
| OkHttp has no managed version | 3.4 | Set one, if you use it |
| Profile names with special characters | 3.5 | Use letters, digits, `-` and `_`, but not `-` or `_` at the start or end. From 3.5.1 also `.`, `+` and `@` |
| `.enabled` properties accept only `true` or `false` | 3.5 | Fix values such as `yes` or `on` |
| `@Qualifier("taskExecutor")` finds no bean | 3.5 | The name is `applicationTaskExecutor` |

## Behaves differently

| Change | Version | What to check |
|---|---|---|
| Jackson limits the size of input (nesting, number and string length) | 3.1 | Very large JSON documents |
| Constraints such as `@Min` on controller parameters **now work without `@Validated`** | 3.2 | Requests that were accepted before return 400. With `@Validated` on the class, the old way stays and returns 500 unless you handle `ConstraintViolationException` |
| Log lines contain `spring.application.name` | 3.2 | Log parsers. `logging.include-application-name=false` |
| Traces are not exported without `management.otlp.tracing.endpoint` | 3.2 | Set it |
| The default user is missing when OAuth2 or SAML is on the classpath | 3.2 | Define the user yourself, if you need it |
| `RestTemplate` and `RestClient` send no `Content-Length` for JSON | 3.2 | Old servers that need it: `BufferingClientHttpRequestFactory` |
| Prometheus client 1.x renames some metrics | 3.3 | Dashboards and alerts |
| **`@ConfigurationProperties` validates nested objects only with `@Valid`** | 3.4 | Add `@Valid` to each nested field. Without it, invalid values are accepted silently |
| Graceful shutdown is on | 3.4 | Shutdown can take 30 seconds. The container platform must wait at least as long |
| HTTP clients use the JDK client if there is no other, and all follow redirects | 3.4 | Timeouts and redirects. `spring.http.client.factory`, `spring.http.client.redirects` |
| Images built by `build-image` have no shell | 3.4 | Start scripts and debugging. Select another builder |
| `management.endpoint.<id>.enabled` is deprecated | 3.4 | `management.endpoint.<id>.access` with `none`, `read-only` or `unrestricted` |
| `heapdump` endpoint is closed | 3.5 | Set its access, only if it is really needed. A heap dump contains secrets |
| `spring.data.redis.database` is ignored when `spring.data.redis.url` is set | 3.5 | Put the database in the URL. Otherwise the application uses database 0 |

## Before 4.0, on 3.5

1. Fix all deprecation warnings. 4.0 removes what they name.
2. Replace `@MockBean` and `@SpyBean` with `@MockitoBean` and `@MockitoSpyBean`. They do not work in `@Configuration`
   classes: put them on the test class, or on your own annotation.
3. **Spring Security:** use only the lambda style without `.and()`, replace `apply()` with `with()`, and
   `AntPathRequestMatcher` with `PathPatternRequestMatcher`.
4. Replace `javax.annotation.PostConstruct` and `javax.inject.Inject`, if any are left. **4.0 ignores them silently.**
5. Replace `ListenableFuture` with `CompletableFuture`, JUnit 4 runners with JUnit 5, and Undertow with Tomcat or Jetty.
6. Remove `setUseTrailingSlashMatch`, suffix patterns and `spring.mvc.pathmatch.matching-strategy=ant-path-matcher`.
7. Upgrade Kotlin to 2.2 or newer, and Gradle to 8.14 or newer.
