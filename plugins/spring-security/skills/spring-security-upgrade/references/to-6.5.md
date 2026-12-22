# From 6.0 to 6.5

Each minor step is small, but some change behavior. Go through each line, then prepare for 7.0 on 6.5.

## Behaves differently

| Since | Change | What happens | What to do |
|---|---|---|---|
| 6.1 (Spring Framework 6.1, Spring Boot 3.2) | Parameter names come only from `-parameters` | Without `-parameters`, `#id` in `@PreAuthorize("#id == ...")` is `null`, and the check gives another result | Compile with `-parameters`. Spring Boot's Maven and Gradle plugins set it |
| 6.2 | `hasRole` in `authorizeHttpRequests` uses the `GrantedAuthorityDefaults` bean | With an own role prefix, `hasRole("ADMIN")` checks another authority name than before | Check each `hasRole` with the tests |
| 6.2 | A `CorsConfigurationSource` bean turns on CORS in each chain. From 6.4, only a `UrlBasedCorsConfigurationSource` bean does | Preflight requests are answered by the bean's configuration, or, from 6.4, may no longer be | Call `cors(...)` in each chain that needs it |
| 6.2 | `OAuth2AuthorizedClientProvider` beans are added to Spring Security's client manager | A provider bean changes how all clients get tokens | Check which grants the clients may use |
| 6.3.8 and 6.4.4 | BCrypt rejects passwords longer than 72 bytes in `encode` | Registration or a password change with a long password fails with `IllegalArgumentException`: 500. Tested on 6.5.11 and 7.2.1: logins with such passwords still work | Limit the length to 72 bytes (UTF-8) in the input validation |
| 6.4 | A chain that matches every request comes before another chain | **The start fails.** Up to 6.3, the later chain was never used, without a message | Give the chain a `securityMatcher` or a later `@Order`. **Check what the later chain should have protected:** its rules never applied |
| 6.5 | `JwtTypeValidator`, `validateType(false)` | Nothing yet: opt-in for 7.0 | See "Prepare for 7.0" |

## Deprecated in 6.x, removed in 7.0

Replace all of them on 6.5. Each row is a compile error in 7.0:

| Deprecated | Replace with | Since |
|---|---|---|
| `.and()` and configurers without lambdas | The lambda DSL | 5.2 |
| `authorizeRequests` | `authorizeHttpRequests` | 5.5 |
| `AntPathRequestMatcher`, `MvcRequestMatcher` | `PathPatternRequestMatcher` | 6.5 |
| `shouldFilterAllDispatcherTypes` | `dispatcherTypeMatchers` | 5.5 |
| `AuthorizationManager#check` | `AuthorizationManager#authorize` | 6.4 |
| `PrePostTemplateDefaults` | `AnnotationTemplateExpressionDefaults` | 6.4 |
| `PortResolver` | Nothing: redirects use the request | |
| Password grant, `PasswordOAuth2AuthorizedClientProvider` | Authorization code, client credentials or token exchange | |
| `DefaultClientCredentialsTokenResponseClient` and the other `Default...TokenResponseClient` | `RestClient...TokenResponseClient` | 6.4 |
| `apply(configurer)` | `with(configurer, customizer)`. `apply` still exists in 7.2 | 6.2 |
| `requiresChannel` | `redirectToHttps`. `requiresChannel` still exists in 7.2 | 6.5 |

## Prepare for 7.0

Turn on the behavior of 7.0 one item at a time on 6.5, with the tests:

1. **Path matching.** Publish this bean. `requestMatchers(String)` then uses `PathPatternRequestMatcher`, as in 7.0:

   ```java
   // security: 6.5
   import org.springframework.context.annotation.Bean;
   import org.springframework.context.annotation.Configuration;
   import org.springframework.security.config.web.PathPatternRequestMatcherBuilderFactoryBean;

   @Configuration
   class PathMatching {

       @Bean
       PathPatternRequestMatcherBuilderFactoryBean requestMatcherBuilder() {
           return new PathPatternRequestMatcherBuilderFactoryBean();
       }
   }
   ```

   `**` may then stand only at the start or the end of a pattern, and a pattern is the full path below the context
   path, see `to-7.0.md`.
2. **JWT `typ` header.** If the identity provider sends `typ: at+jwt`, see `to-7.0.md`.
3. **Opaque tokens:** if you URL-encode the client id or secret yourself, see `to-7.0.md`.
4. **Jackson 3:** with Spring Boot 4, sessions or authorizations stored as JSON are read with Jackson 3. Test that a
   session stored by the old version can still be read, or plan that users log in again.
5. **The access API:** replace `@EnableGlobalMethodSecurity`, `AccessDecisionManager` and voters, or plan to add
   `spring-security-access` in 7.0.
