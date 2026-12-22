# From 5.8 to 6.0

Java 17, Jakarta EE (`javax.servlet` becomes `jakarta.servlet`) and Spring Framework 6.0. With Spring Boot, this is the
step to Spring Boot 3.0. If you did the steps in `to-5.8.md`, this step changes libraries and imports only, and the
table "Behaves differently" is already tested.

## Does not compile

| Removed or changed | Use |
|---|---|
| `WebSecurityConfigurerAdapter` | `SecurityFilterChain` beans, see `to-5.8.md` |
| `antMatchers`, `mvcMatchers`, `regexMatchers` | `requestMatchers(...)` |
| `http.antMatcher(...)`, `http.requestMatchers()` | `http.securityMatcher(...)` |
| Constructors without arguments of `Pbkdf2PasswordEncoder`, `SCryptPasswordEncoder`, `Argon2PasswordEncoder` | The factory method with the same parameters, see `to-5.8.md` |
| `javax.servlet.*` | `jakarta.servlet.*` |
| Kotlin: `import org.springframework.security.config.web.servlet.invoke` | `import org.springframework.security.config.annotation.web.invoke`. The other Kotlin DSL classes moved to `config.annotation.web` too |

## Compiles, but does something else

| Change | What happens | What to do |
|---|---|---|
| `@EnableWebSecurity` no longer includes `@Configuration` | A class with only `@EnableWebSecurity` is no longer a configuration: its `@Bean` methods are lite beans | Add `@Configuration` |
| A request that no rule matches | **Denied** (tested: 200 on 5.8.16, 403 on 6.5.11) | End every chain with `anyRequest()` |
| Every dispatch is checked, also `ERROR` and `FORWARD` | A missing page or an exception below a public path gives 401 or 403 instead of 404 or 500 | Permit `/error`, or `dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()` |
| The security context is not saved automatically | Own login code: **the next request is not logged in** | Save it with the `SecurityContextRepository`, see "Sessions and threads" in spring-security-code |
| `SessionManagementFilter` no longer runs by default | Own login code no longer changes the session id: session fixation | Call the `SessionAuthenticationStrategy`, see the same example |
| CSRF tokens load late and change with each request | JavaScript clients that send the `XSRF-TOKEN` cookie: **403**, and a GET writes no cookie | The handler in "CSRF" in spring-security-code |
| Remember-me cookies are checked with SHA-256 | Every user with an MD5 cookie must log in again | `setMatchingAlgorithm(RememberMeTokenAlgorithm.MD5)` for a while |
| The saved request is used only with the parameter `continue` | After the login, the redirect URL has `?continue` | Nothing, unless own code reads the saved request |
| `AuthenticationServiceException` is thrown | An identity provider that is down gives 500 instead of 401 | Handle it, or keep it: it is not the user's fault |
| `oauth2Login` users get `OAUTH2_USER` or `OIDC_USER`, no longer `ROLE_USER` | **Rules with `hasRole("USER")` refuse everybody** | Map the authorities with a `GrantedAuthoritiesMapper`, or change the rules |
| `hasRole` in `authorizeHttpRequests` ignores a `GrantedAuthorityDefaults` bean, up to 6.1 | Every `hasRole` with an own prefix refuses | `hasAuthority` with the full name, or wait for 6.2 |
| Spring Framework 6 no longer matches a trailing slash | `/orders/` gives 404, also when security allows it | Not a security change: fix the clients, or map both paths |

## Deprecated, still there

`authorizeRequests`, `.and()` and `AntPathRequestMatcher` work up to 6.5 and are removed in 7.0. The access API
(`AccessDecisionManager`, voters) moves to `spring-security-access` in 7.0, and `@EnableGlobalMethodSecurity` then needs
it. Replace them on 6.x, see `to-6.5.md`.

## Spring Authorization Server

0.4 (for 5.8) becomes 1.0 (for 6.0). Raise it together with Spring Security, to the line in the version table.
