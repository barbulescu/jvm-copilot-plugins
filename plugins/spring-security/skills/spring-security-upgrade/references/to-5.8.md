# From 5.x to 5.8

5.8 has the new API of 6.0 next to the old one, still on Java 8 and `javax.servlet`. Do all code changes here, and turn
on the behavior of 6.0. The step to 6.0 then changes mostly libraries.

On Spring Boot 2.7, set the property `spring-security.version` to 5.8.16. Spring Boot 2.7 manages 5.7 and works with 5.8.

## Order

1. Raise the version and fix what no longer compiles.
2. Replace `WebSecurityConfigurerAdapter` (deprecated in 5.7).
3. Replace the matchers and `authorizeRequests`.
4. Replace `@EnableGlobalMethodSecurity`.
5. Turn on the 6.0 behavior, one item at a time, with the tests after each.

## Replace `WebSecurityConfigurerAdapter`

| In the adapter | Becomes |
|---|---|
| `configure(HttpSecurity)` | A `SecurityFilterChain` bean |
| `configure(WebSecurity)` | A `WebSecurityCustomizer` bean, only for static files |
| `configure(AuthenticationManagerBuilder)` | A `UserDetailsService` and a `PasswordEncoder` bean, or an `AuthenticationProvider` bean |
| `authenticationManagerBean()` | `AuthenticationConfiguration.getAuthenticationManager()` in a bean method |
| Several adapters with `@Order` | Several chains with `@Order`, each except the last with a `securityMatcher` |

Before:

```java
// security: 5.0 to 5.8
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.builders.WebSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configuration.WebSecurityConfigurerAdapter;

@Configuration
@EnableWebSecurity
class SecurityConfiguration extends WebSecurityConfigurerAdapter {

    @Override
    public void configure(WebSecurity web) {
        web.ignoring().antMatchers("/css/**");
    }

    @Override
    protected void configure(HttpSecurity http) throws Exception {
        http.authorizeRequests()
                .antMatchers("/admin/**").hasRole("ADMIN")
                .anyRequest().authenticated()
                .and()
                .formLogin();
    }
}
```

After:

```java
// security: 5.8
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
@EnableWebSecurity
class SecurityConfiguration {

    @Bean
    SecurityFilterChain web(HttpSecurity http) throws Exception {
        return http
                .authorizeHttpRequests(requests -> requests
                        .requestMatchers("/css/**").permitAll()
                        .requestMatchers("/admin/**").hasRole("ADMIN")
                        .anyRequest().authenticated())
                .formLogin(Customizer.withDefaults())
                .build();
    }
}
```

`permitAll()` replaces `web.ignoring()` here: the static files then keep the security headers.

## Replace the matchers and `authorizeRequests`

| Old | New in 5.8 |
|---|---|
| `antMatchers`, `mvcMatchers`, `regexMatchers` | `requestMatchers(...)` |
| `http.antMatcher(...)`, `http.requestMatchers()` | `http.securityMatcher(...)` |
| `authorizeRequests()` | `authorizeHttpRequests(...)` |
| `access("hasRole('A') and hasIpAddress('10.0.0.0/8')")` | `access(new WebExpressionAuthorizationManager("..."))`, better an `AuthorizationManager` |
| Own `AccessDecisionVoter` | Own `AuthorizationManager` |
| `.and()` chains | Lambdas, `Customizer.withDefaults()` |

**Behaves differently:**

| Change | What happens | What to do |
|---|---|---|
| `requestMatchers` uses Spring MVC's matching when Spring MVC is there | `/admin` now also matches `/admin/`, like the controller | Nothing. It closes a gap of `antMatchers` |
| From 5.8.5, `requestMatchers(String)` with a second servlet, such as the H2 console | **The start fails:** "cannot decide whether these patterns are Spring MVC patterns" | `new MvcRequestMatcher.Builder(introspector).pattern(...)` for Spring MVC, `AntPathRequestMatcher.antMatcher(...)` for the other servlet |
| A `GrantedAuthorityDefaults` bean with an own role prefix | `authorizeRequests` used it. `authorizeHttpRequests` ignores it up to 6.1: **every `hasRole` refuses** | `hasAuthority` with the full name, until 6.2 |
| A request that no rule matches | Still allowed in 5.8 (tested), **denied from 6.0** | End every chain with `anyRequest()` now |

## Replace `@EnableGlobalMethodSecurity`

| Change | What happens | What to do |
|---|---|---|
| `@EnableMethodSecurity` turns on only `@PreAuthorize` and its siblings | `@Secured` and `@RolesAllowed` are **ignored** (tested) | `securedEnabled = true`, `jsr250Enabled = true` |
| The checks of `@EnableMethodSecurity` run before `@Cacheable` | Fixes a leak: with `@EnableGlobalMethodSecurity`, the cache answered first (tested) | Nothing |
| The checks of `@EnableMethodSecurity` run before `@Transactional` | An expression that loads lazy data fails without a transaction | `@EnableTransactionManagement(order = 0)` |

## Turn on the 6.0 behavior

Each of these is the default in 6.0. Turn them on in 5.8, one at a time, and run the tests:

| Behavior of 6.0 | Turn on in 5.8 | Breaks |
|---|---|---|
| Own code must save the security context | `securityContext(context -> context.requireExplicitSave(true))` | Own login code: the next request is not logged in. See "Sessions and threads" in spring-security-code |
| Every dispatch is checked, also `ERROR` and `FORWARD` | `authorizeHttpRequests(requests -> requests.shouldFilterAllDispatcherTypes(true) ...)` | A missing page returns 401 or 403 instead of 404. Permit `/error` |
| CSRF tokens load late and change with each request (XOR) | `csrf(csrf -> csrf.csrfTokenRequestHandler(new XorCsrfTokenRequestAttributeHandler()))` | JavaScript clients that send the cookie value: 403. See "CSRF" in spring-security-code |
| The saved request is used only with the parameter `continue` | `HttpSessionRequestCache.setMatchingRequestParameterName("continue")` | Own code that reads the saved request |
| Remember-me cookies use SHA-256 | `TokenBasedRememberMeServices` with SHA-256 for encoding and MD5 for matching | Without MD5 matching, every user must log in again |
| `AuthenticationServiceException` is thrown, not answered with 401 | `AuthenticationEntryPointFailureHandler.setRethrowAuthenticationServiceException(true)` | An identity provider that is down gives 500 instead of 401 |
| `oauth2Login` users get `OAUTH2_USER` or `OIDC_USER` instead of `ROLE_USER` | A `GrantedAuthoritiesMapper` | Rules with `hasRole("USER")` refuse everybody |

## Passwords

The constructors without arguments of `Pbkdf2PasswordEncoder`, `SCryptPasswordEncoder` and `Argon2PasswordEncoder` are
removed in 6.0. Replace them with the factory method that has **the same parameters**, or the stored hashes no longer
match:

| Old | Same parameters | Not this one |
|---|---|---|
| `new Pbkdf2PasswordEncoder()` | `Pbkdf2PasswordEncoder.defaultsForSpringSecurity_v5_5()` | `defaultsForSpringSecurity_v5_8()` |
| `new SCryptPasswordEncoder()` | `SCryptPasswordEncoder.defaultsForSpringSecurity_v4_1()` | `defaultsForSpringSecurity_v5_8()` |
| `new Argon2PasswordEncoder()` | `Argon2PasswordEncoder.defaultsForSpringSecurity_v5_2()` | `defaultsForSpringSecurity_v5_8()` |

Better: `PasswordEncoderFactories.createDelegatingPasswordEncoder()`. It knows all of them by the prefix of the hash.

## Kotlin

`authorizeHttpRequests { }` exists in the Kotlin DSL from 5.7. The import stays
`org.springframework.security.config.web.servlet.invoke` up to 5.8. It changes in 6.0.
