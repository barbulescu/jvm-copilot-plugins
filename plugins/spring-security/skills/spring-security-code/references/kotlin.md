# Kotlin

The Kotlin DSL configures the same `HttpSecurity` as the Java DSL. The rules in `design.md` apply unchanged. Tested in
Kotlin on 6.5.11 and 7.2.1: the first matching rule decides here too.

## The DSL by version

| Spring Security | Import for `http { }` | Notes |
|---|---|---|
| 5.3 to 5.8 | `org.springframework.security.config.web.servlet.invoke` | `authorizeHttpRequests { }` from 5.7 |
| From 6.0 | `org.springframework.security.config.annotation.web.invoke` | `authorizeRequests { }` removed in 7.0 |
| WebFlux, from 5.4 | `org.springframework.security.config.web.server.invoke` | `http { }` on `ServerHttpSecurity` |

The other DSL classes moved to the same packages in 6.0. Without the right import, `http { }` does not compile.

```kotlin
// security: 6.0
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.annotation.Order
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.annotation.web.invoke
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter
import org.springframework.security.web.SecurityFilterChain

@Configuration
class SecurityConfiguration {

    /** Programs that send a bearer token. Without a session cookie, CSRF protection is not needed. */
    @Bean
    @Order(1)
    fun api(http: HttpSecurity, roles: JwtAuthenticationConverter): SecurityFilterChain {
        http {
            securityMatcher("/api/**")
            authorizeHttpRequests {
                authorize("/api/admin/**", hasRole("ADMIN"))
                authorize("/api/**", hasAuthority("SCOPE_orders.read"))
                authorize(anyRequest, denyAll)
            }
            oauth2ResourceServer {
                jwt { jwtAuthenticationConverter = roles }
            }
            sessionManagement { sessionCreationPolicy = SessionCreationPolicy.STATELESS }
            csrf { disable() }
        }
        return http.build()
    }

    /** Browsers with a session cookie. CSRF protection stays on. */
    @Bean
    @Order(2)
    fun web(http: HttpSecurity): SecurityFilterChain {
        http {
            authorizeHttpRequests {
                authorize("/", permitAll)
                authorize("/error", permitAll)
                authorize(anyRequest, authenticated)
            }
            oauth2Login { }
        }
        return http.build()
    }
}
```

`JwtAuthenticationConverter` is the bean from "Map the authorities" in `oauth2.md`.

## Rules

- `http { }` only configures. The bean method still returns `http.build()`.
- In `authorizeRequests { }`, the access is a SpEL string, such as `authorize("/admin/**", "hasRole('ADMIN')")`. In
  `authorizeHttpRequests { }` it is an `AuthorizationManager`, such as `hasRole("ADMIN")`. Do not mix the two styles in
  one chain.
- **A feature without a Kotlin DSL is called on `http` with the Java DSL,** before `http.build()`. Example: there is no
  `spa()` in the Kotlin CSRF DSL. Tested on 7.2.1:

```kotlin
// security: 7.0
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.annotation.web.invoke
import org.springframework.security.web.SecurityFilterChain

@Configuration
class BrowserSecurity {

    @Bean
    fun web(http: HttpSecurity): SecurityFilterChain {
        http {
            authorizeHttpRequests { authorize(anyRequest, authenticated) }
            oauth2Login { }
        }
        http.csrf { it.spa() } // the Kotlin DSL has no spa()
        return http.build()
    }
}
```

- Kotlin DSL blocks that came later than the Java DSL: `with(...)` and `oidcLogout { }` in 6.2, `oneTimeTokenLogin { }`
  and `webAuthn { }` in 6.4. See the table in `features.md`.

## Method security: classes and methods are `final`

Spring checks `@PreAuthorize` and its siblings in a subclass that it creates at run time. Kotlin classes and methods are
`final` unless declared `open`. Tested on 6.5.11 and 7.2.1 with `@EnableMethodSecurity`:

| Class | What really happens |
|---|---|
| `@Service class`, with the `kotlin-spring` compiler plugin | Checked |
| `open class` from a `@Bean` method, with methods that are not `open` | **Not checked: every user gets the result** |
| `class` from a `@Bean` method | The start fails: "Cannot subclass final class" |

- Use the `kotlin-spring` compiler plugin (`kotlin("plugin.spring")` in Gradle, `<plugin>spring</plugin>` of the
  `kotlin-maven-plugin`). It opens classes with `@Component` (so also `@Service` and `@Configuration`), `@Transactional`,
  `@Async`, `@Cacheable` and `@SpringBootTest`, and all their members. It does not open a class because of
  `@PreAuthorize`.
- Put secured methods on a `@Service` or `@Component`, or declare the class and each secured method `open`.
- The same applies to `@Transactional` and `@Cacheable`, see `caching.md`.

## Tests

The MockMvc Kotlin DSL works with the security request post-processors:

```kotlin
mvc.get("/api/admin/users") { with(jwt().authorities(SimpleGrantedAuthority("ROLE_ADMIN"))) }
    .andExpect { status { isOk() } }
```
