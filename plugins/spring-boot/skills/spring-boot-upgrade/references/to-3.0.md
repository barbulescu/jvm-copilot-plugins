# Spring Boot 2.7 to 3.0

This is the largest step: Java 17, `jakarta` packages, Spring Security 6 and Hibernate 6. Do as much as possible on 2.7.

## Before, on 2.7

Each line is its own commit:

1. Upgrade to Java 17. Compile with `-parameters` if the project does not use the Spring Boot parent or Gradle plugin.
2. Fix all deprecation warnings.
3. **Spring Security:** set `spring-security.version` to the latest 5.8.x. It has the new methods next to the old ones.
   Then:
   - Replace `WebSecurityConfigurerAdapter` with a `SecurityFilterChain` bean.
   - Replace `authorizeRequests` with `authorizeHttpRequests`, and `antMatchers` and `mvcMatchers` with `requestMatchers`.
   - Replace `@EnableGlobalMethodSecurity` with `@EnableMethodSecurity`.
   - Add `@Configuration` next to `@EnableWebSecurity`. The annotation no longer includes it.
4. Replace Springfox with springdoc, and Ehcache 2 with Ehcache 3 or Caffeine.
5. Move your own auto-configurations from `spring.factories` to
   `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`. **3.0 ignores the old entries
   silently.**
6. **Decide about Hibernate sequences,** see below.
7. Write tests for the security rules: allowed, forbidden, not logged in, missing page, error page.

## javax to jakarta

| Changes to `jakarta` | Stays `javax` |
|---|---|
| `servlet`, `persistence`, `validation`, `transaction`, `inject`, `ws.rs`, `mail`, `jms`, `xml.bind`, `el`, `websocket`, `json` | `sql`, `naming`, `crypto`, `net`, `security.auth`, `xml.parsers`, `transaction.xa`, `cache` |
| `annotation.PostConstruct`, `PreDestroy`, `Resource`, `Generated` | `annotation.processing`, and `annotation.Nullable` from JSR-305 |

Also search XML files, `persistence.xml`, templates, string constants and code generators (JAXB, OpenAPI, QueryDSL:
classifier `jakarta`). Afterwards no `javax.servlet`, `javax.persistence` or `javax.validation` may be left in
`dependency:tree`.

## Behaves differently: Spring Security

The code compiles and the application starts. These were tested on 2.7.18 and 3.0.13:

| Situation | 2.7 | 3.0 | What to do |
|---|---|---|---|
| Missing page or exception below a public path, other paths need a login | 404 or 500 | **403** | Security now also checks the forward to `/error`. Permit the `ERROR` dispatch, see below |
| Own login code that sets `SecurityContextHolder` | The next request is logged in | **Not logged in** | Save the context yourself, see below |
| JavaScript client sends the value of the `XSRF-TOKEN` cookie as a header | Works | **403, and no cookie after a GET** | Use the plain token handler, see below |
| Controller returns `forward:/other`, or a JSP view | Works | **403,** because the target is checked too | Permit the target, or the `FORWARD` dispatch. Thymeleaf views are not affected |

```java
// boot: 3.0
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;

@Configuration
@EnableWebSecurity
class SecurityConfiguration {

    @Bean
    SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        // Only for JavaScript clients that read the cookie. Spring Security 7 has csrf.spa() for this.
        var tokenHandler = new CsrfTokenRequestAttributeHandler();
        tokenHandler.setCsrfRequestAttributeName(null);

        return http
                .authorizeHttpRequests(requests -> requests
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers("/public/**").permitAll()
                        .anyRequest().authenticated())
                .csrf(csrf -> csrf
                        .csrfTokenRepository(CookieCsrfTokenRepository.withHttpOnlyFalse())
                        .csrfTokenRequestHandler(tokenHandler))
                .build();
    }
}

// Only for applications with their own login code.
class LoginSession {
    private final SecurityContextRepository repository = new HttpSessionSecurityContextRepository();

    void start(Authentication authentication, HttpServletRequest request, HttpServletResponse response) {
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(authentication);
        SecurityContextHolder.setContext(context);
        repository.saveContext(context, request, response);
    }
}
```

**Never open a path or disable CSRF to make a 403 disappear.** Find out which rule blocks the request first. Own login
code must also change the session id (`request.changeSessionId()`).

## Behaves differently: Hibernate

| Change | What happens | What to do |
|---|---|---|
| **`@GeneratedValue` with `AUTO`** uses one sequence per entity, such as `item_seq`, not `hibernate_sequence` | The start succeeds, the **first insert fails** with "Sequence not found" | See below |
| New sequences are expected to count in steps of 50 | With steps of 1, the start fails: "The increment size of the sequence is set to [50]" | Create them with `increment by 50` |
| `Instant`, `Duration`, `UUID`, enums use other column types | Schema validation fails, or values are read with another time zone | Set the types from 5.6, or migrate the columns. Test with a copy of real data |
| Native `count(*)` returns `Long`, not `BigInteger` | `ClassCastException` | Cast to `Number` |
| `@TypeDef` and `@Type(type = "...")` are gone | Compile error | Use `@JdbcTypeCode` or an `AttributeConverter`. Upgrade `hibernate-types` |
| `distinct` in JPQL always goes to the SQL | Slower queries, errors on some column types | Remove it where it only removed duplicate parents |
| `hibernate.dialect` with a version, such as `MySQL8Dialect` | Deprecated | Remove the setting. Hibernate detects the database |

**Sequences.** The safe way for an existing database keeps the old sequence. Tested with existing rows, the ids continue
without a gap:

```properties
spring.jpa.properties.hibernate.id.db_structure_naming_strategy=legacy
```

To use the new names instead, create a sequence for each entity in a database migration. Start it at the highest id +
51, with `increment by 50`. Do this as a separate change, after the upgrade.

To keep the types from 5.6, set these below `spring.jpa.properties`, but only for types the project uses:
`hibernate.type.preferred_instant_jdbc_type=TIMESTAMP`, `hibernate.type.preferred_duration_jdbc_type=BIGINT`,
`hibernate.type.preferred_uuid_jdbc_type=BINARY`.

## Behaves differently: the rest

| Change | What to check |
|---|---|
| **`/orders/` no longer matches `/orders`,** it returns 404 | Links, clients, proxies and health checks with a trailing slash. Add the second path or a redirect. `setUseTrailingSlashMatch(true)` works until 3.5 |
| Properties renamed: `spring.redis` to `spring.data.redis`, `spring.data.cassandra` to `spring.cassandra`, `management.metrics.export.<name>` to `management.<name>.metrics.export` | Without the new name, the application connects to `localhost`. Use the properties migrator |
| `server.max-http-header-size` | `server.max-http-request-header-size` |
| `/actuator/env` and `/configprops` hide all values | `management.endpoint.env.show-values=when-authorized` |
| `httptrace` endpoint is `httpexchanges` | Monitoring, and the repository bean `HttpExchangeRepository` |
| Date in log lines is ISO-8601 with `T` and offset | Log parsers. `logging.pattern.dateformat` |
| `RestTemplate` ignores Apache HttpClient 4 and uses the JDK client | Timeouts, proxy and pool settings. Add `httpclient5` and migrate the configuration |
| `WebMvcTagsProvider` and similar classes are not used | Replace them with an `ObservationConvention`. Check dashboards |
| Two Spring Batch jobs in one application stop the start | Set `spring.batch.job.name`. Remove `@EnableBatchProcessing`, it now turns off the auto-configuration |
| `@Async` methods must return `void` or a `Future` | Other return types fail |
| `@RequestMapping` on a class without `@Controller` | It is not a controller any more |
