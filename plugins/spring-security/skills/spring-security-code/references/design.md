# Design of the security configuration

## Filter chains

Each `SecurityFilterChain` bean handles one kind of client. The first chain whose `securityMatcher` matches a request
handles it alone. The other chains are not asked, so their rules do not apply.

| Rule | Why |
|---|---|
| One chain for programs with tokens, one for browsers with a session | Different login, session, CSRF and error handling |
| Every chain except the last has a `securityMatcher` | A chain without one matches every request |
| `@Order` from specific to general | Up to 6.3, a chain after the general one is never used, without a message. From 6.4 the start fails |
| One configuration class for each chain, or one class for all chains with one method each | The rules of a chain can be read in one place |
| No security rules in controllers, filters or `HandlerInterceptor`s | They are invisible to the chain and to its tests |

```java
// security: 5.8
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
class SecurityConfiguration {

    /** Programs that send a bearer token. Without a session cookie, CSRF protection is not needed. */
    @Bean
    @Order(1)
    SecurityFilterChain api(HttpSecurity http) throws Exception {
        return http
                .securityMatcher("/api/**")
                .authorizeHttpRequests(requests -> requests
                        .requestMatchers("/api/admin/**").hasAuthority("SCOPE_orders.admin")
                        .requestMatchers("/api/**").hasAuthority("SCOPE_orders.read")
                        .anyRequest().denyAll())
                .oauth2ResourceServer(server -> server.jwt(Customizer.withDefaults()))
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(csrf -> csrf.disable())
                .build();
    }

    /** Browsers with a session cookie. CSRF protection stays on. */
    @Bean
    @Order(2)
    SecurityFilterChain web(HttpSecurity http) throws Exception {
        return http
                .authorizeHttpRequests(requests -> requests
                        .requestMatchers("/", "/css/**", "/error").permitAll()
                        .anyRequest().authenticated())
                .oauth2Login(Customizer.withDefaults())
                .build();
    }
}
```

Before 5.8, write `antMatcher("/api/**")` and `antMatchers(...)`. Before 5.4, there are no `SecurityFilterChain` beans:
one `WebSecurityConfigurerAdapter` with `@Order` for each chain.

## Request rules

The application starts, and the request is answered. Tested on 5.8.16, 6.5.11 and 7.2.1:

| Code | What really happens |
|---|---|
| `/api/**` with `authenticated()` comes **before** `/api/admin/**` with `hasRole("ADMIN")` | Every logged-in user reaches the admin paths. The first matching rule decides |
| No `anyRequest()` at the end, and a request matches no rule | Up to 5.8 it is **allowed**. From 6.0 it is denied |
| An invalid or expired bearer token on a `permitAll()` path | **401.** `permitAll()` does not skip the token check |

- End each chain with `anyRequest().denyAll()` when every path is listed, otherwise with `anyRequest().authenticated()`.
- `hasRole("ADMIN")` checks the authority `ROLE_ADMIN`. Tokens give `SCOPE_...` authorities, so `hasRole` never matches
  until the roles are mapped, see `oauth2.md`.
- `antMatchers("/admin")` does not match `/admin/`, but Spring MVC before Spring Framework 6.0 routes `/admin/` to the same
  method. Use `mvcMatchers` there, or `requestMatchers` from 5.8.
- From 6.0, Spring Security also checks the forward to the error page. Permit `/error`, or the `ERROR` dispatch with
  `dispatcherTypeMatchers`, or a missing page returns 401 or 403 instead of 404.
- `web.ignoring()` turns off everything for its paths, including the security headers and the security context. Use it
  only for static files, and prefer `permitAll()`.
- Never open a path or turn off CSRF to make a 401 or 403 disappear. Find the rule that refuses the request first.

## Method security

Request rules protect URLs. Method security protects use cases and single objects: "may this user read this order?".

| Code | What really happens |
|---|---|
| `@PreAuthorize` without `@EnableMethodSecurity` | **Ignored,** also in Spring Boot 4. Spring Boot does not turn method security on |
| `@Secured` or `@RolesAllowed` with plain `@EnableMethodSecurity` | **Ignored.** Set `securedEnabled = true` or `jsr250Enabled = true` |
| `@AuthenticationPrincipal UserDetails user` in a resource server | **`null`.** The principal is a `Jwt` there, and an `OidcUser` with `oauth2Login` |
| `@EnableGlobalMethodSecurity(prePostEnabled = true)` with `@EnableCaching`, and `@PreAuthorize` on a `@Cacheable` method | The cache answers first: **a result cached for an admin goes to any user.** See `caching.md` |

These were tested on 5.8.16, 6.5.11 and 7.2.1. Also, as for every Spring proxy: a call from the same class, a `private`
method or a `final` method skips the check.

- Put the check on the service method of the use case, not on the repository and not in the controller.
- For a single object, call a bean: `@PreAuthorize("@orderAccess.canRead(#orderId, authentication)")`. The bean has one
  responsibility and can be tested alone. Names like `#orderId` need `-parameters` from Spring Framework 6.1, which Spring
  Boot's build plugins set.
- Write `@AuthenticationPrincipal(errorOnInvalidType = true)` to get an error instead of `null`.
- The interceptors of `@EnableMethodSecurity` run before `@Transactional`. If an expression needs an open transaction,
  declare `@EnableTransactionManagement(order = 0)`.

## CSRF

- Keep CSRF protection on for every chain that a browser uses with a session cookie or HTTP Basic.
- Turn it off only for a chain that accepts bearer tokens only and creates no session, as in the example above.
- A JavaScript client that reads the `XSRF-TOKEN` cookie and sends it as a header: from 7.0 `csrf(csrf -> csrf.spa())`.
  Tested on 7.2.1: the cookie is readable, a POST with the header is accepted, a POST without it gets 403. The Kotlin DSL
  has no `spa()`, see `kotlin.md`. From 6.0 to 6.5, use the handler from the reference documentation:

```java
// security: 6.0
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.function.Supplier;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.security.web.csrf.CsrfTokenRequestHandler;
import org.springframework.security.web.csrf.XorCsrfTokenRequestAttributeHandler;
import org.springframework.util.StringUtils;

class SpaCsrf {

    static void configure(HttpSecurity http) throws Exception {
        http.csrf(csrf -> csrf
                .csrfTokenRepository(CookieCsrfTokenRepository.withHttpOnlyFalse())
                .csrfTokenRequestHandler(new SpaCsrfTokenRequestHandler()));
    }
}

/** The plain token from the header for JavaScript, the XOR token for server-side forms. */
final class SpaCsrfTokenRequestHandler implements CsrfTokenRequestHandler {
    private final CsrfTokenRequestHandler plain = new CsrfTokenRequestAttributeHandler();
    private final CsrfTokenRequestHandler xor = new XorCsrfTokenRequestAttributeHandler();

    @Override
    public void handle(HttpServletRequest request, HttpServletResponse response, Supplier<CsrfToken> csrfToken) {
        this.xor.handle(request, response, csrfToken);
        csrfToken.get(); // loads the deferred token, so that the cookie is written
    }

    @Override
    public String resolveCsrfTokenValue(HttpServletRequest request, CsrfToken csrfToken) {
        String header = request.getHeader(csrfToken.getHeaderName());
        return (StringUtils.hasText(header) ? this.plain : this.xor).resolveCsrfTokenValue(request, csrfToken);
    }
}
```

  In 5.8, the same code works with `javax.servlet`. Before 5.8, `CookieCsrfTokenRepository.withHttpOnlyFalse()` alone is
  enough.

## CORS

- Configure CORS in the filter chain with a `CorsConfigurationSource` bean and `http.cors(Customizer.withDefaults())`,
  in each chain that browsers call from other origins. Without it, preflight requests get 401 or 403. From 6.2, Spring
  Security also turns CORS on by itself when it finds such a bean, but from 6.4 only for a `UrlBasedCorsConfigurationSource`
  bean. Do not rely on that: call `cors(...)`.
- List the allowed origins. Never combine `allowCredentials(true)` with `allowedOriginPatterns("*")`: every site may
  then send requests with the user's cookies.

## Sessions and threads

- Chains for tokens use `SessionCreationPolicy.STATELESS`.
- Prefer `formLogin`, `oauth2Login` or `httpBasic` to own login code. Own login code must change the session id and,
  from 6.0, save the security context itself, or the user is logged out with the next request:

```java
// security: 6.0
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextHolderStrategy;
import org.springframework.security.web.authentication.session.ChangeSessionIdAuthenticationStrategy;
import org.springframework.security.web.authentication.session.SessionAuthenticationStrategy;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;

class Login {
    private final AuthenticationManager authentication;
    private final SessionAuthenticationStrategy sessions = new ChangeSessionIdAuthenticationStrategy();
    private final SecurityContextRepository contexts = new HttpSessionSecurityContextRepository();
    private final SecurityContextHolderStrategy holder = SecurityContextHolder.getContextHolderStrategy();

    Login(AuthenticationManager authentication) {
        this.authentication = authentication;
    }

    void login(String username, String password, HttpServletRequest request, HttpServletResponse response) {
        Authentication user = authentication.authenticate(
                UsernamePasswordAuthenticationToken.unauthenticated(username, password));
        sessions.onAuthentication(user, request, response); // a new session id against session fixation
        SecurityContext context = holder.createEmptyContext();
        context.setAuthentication(user);
        holder.setContext(context);
        contexts.saveContext(context, request, response); // automatic up to 5.8, required from 6.0
    }
}
```

- The security context belongs to the thread. `@Async` methods, executors and `CompletableFuture` do not see it: wrap the
  executor in `DelegatingSecurityContextAsyncTaskExecutor`. From 6.5, `SecurityContextHolderThreadLocalAccessor` lets
  Micrometer context propagation carry it.
- Never use `MODE_INHERITABLETHREADLOCAL` with thread pools: a pooled thread keeps the user of the request that created it.

## Passwords

- Use `PasswordEncoderFactories.createDelegatingPasswordEncoder()`. It stores the algorithm with the hash, such as
  `{bcrypt}`, so a later change of the algorithm needs no migration.
- Never `NoOpPasswordEncoder` or `{noop}`, also not in a test configuration that can reach production.
- BCrypt uses only the first 72 bytes. Tested: 5.8.16 accepts a longer password and matches **any** password with the
  same first 72 bytes. From 6.3.8 and 6.4.4, `encode` throws `IllegalArgumentException` for longer passwords, while
  `matches` still accepts them, so existing users can log in (tested on 6.5.11 and 7.2.1). Limit the length in the input
  validation, so that a registration does not fail with 500.
- From 6.3, a `CompromisedPasswordChecker` bean rejects known leaked passwords.

## One-time tokens

One-time token login (6.4) does not check whether the account is locked, disabled or expired. From 7.2, set
`new AccountStatusUserDetailsChecker()` with `OneTimeTokenAuthenticationProvider.setUserDetailsChecker(...)`. Before 7.2,
send no token to such accounts in the `OneTimeTokenGenerationSuccessHandler`.

## Tests

- Test with the real chain: MockMvc with `springSecurity()`, `@WebMvcTest`, or `@SpringBootTest`.
- For each rule: one allowed request, one without a login (401, or a redirect to the login page), one with the wrong
  authority (403).
- `with(user("bob").roles("USER"))`, `with(jwt().authorities(...))`, `with(oidcLogin())`, `with(csrf())`. Versions are
  in `features.md`.
- `jwt()` skips the decoder. Test the validators and the authorities converter once with a real signed token.
