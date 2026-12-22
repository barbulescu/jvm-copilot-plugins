# From 6.5 to 7.0

Spring Framework 7.0 and, with Spring Boot, Spring Boot 4.0 and Jackson 3. Java 17 stays the minimum. Spring
Authorization Server is now part of Spring Security. If you did the steps in `to-6.5.md`, most rows below are already
done.

## Does not compile

| Removed or moved | Use |
|---|---|
| `authorizeRequests`, also `authorizeRequests { }` in Kotlin | `authorizeHttpRequests` |
| `.and()` | The lambda DSL |
| `AntPathRequestMatcher`, `MvcRequestMatcher` | `PathPatternRequestMatcher.withDefaults().matcher(...)`, or `requestMatchers(String)` |
| `shouldFilterAllDispatcherTypes` | `dispatcherTypeMatchers` |
| `AuthorizationManager#check` | `authorize` |
| `PrePostTemplateDefaults` | `AnnotationTemplateExpressionDefaults` |
| `PortResolver` | Nothing |
| Password grant | Another grant, see `to-6.5.md` |
| `Default...TokenResponseClient` | `RestClient...TokenResponseClient` |
| `AccessDecisionManager`, voters, `FilterSecurityInterceptor` | In `spring-security-access` now. Better: `AuthorizationManager` |
| `SecurityJackson2Modules` with Jackson 3 | `SecurityJacksonModules`. The Jackson 2 classes remain for Jackson 2 |
| OpenSAML 4 | OpenSAML 5 |
| Spring Authorization Server 1.x: `org.springframework.security.oauth2.server.authorization.config.annotation.web.configurers.OAuth2AuthorizationServerConfigurer` | `org.springframework.security.config.annotation.web.configurers.oauth2.server.authorization.OAuth2AuthorizationServerConfigurer`, or `http.oauth2AuthorizationServer(...)`. The artifact `spring-security-oauth2-authorization-server` now has the Spring Security version |

With Spring Boot 4, the starters are `spring-boot-starter-security-oauth2-client`, `...-resource-server` and
`...-authorization-server`, and tests need `spring-boot-starter-security-test`.

## Fails at the start

| Change | Message or symptom | What to do |
|---|---|---|
| `@EnableGlobalMethodSecurity` without `spring-security-access` | "requires the spring-security-access dependency" (tested on 7.2.1) | Replace it with `@EnableMethodSecurity`, or add the dependency |
| `**` in the middle of a pattern, such as `/api/**/admin` | `PatternParseException`: "should be placed at the start or end of the pattern" (tested with Spring Framework 7.0.12 and 7.1.1) | `RegexRequestMatcher`, or patterns with `**` at the start or the end |

## Compiles, but does something else

| Change | What happens | What to do |
|---|---|---|
| Patterns are full paths, without the context path but with the servlet path | With Spring MVC below a servlet path, such as `spring.mvc.servlet.path=/mvc`, a rule for `/orders/**` no longer matches `/mvc/orders/1`, and the request falls to a later rule. **Spring Boot 4 avoids this:** it publishes a `PathPatternRequestMatcher.Builder` with the path of the `DispatcherServlet`. Tested on Spring Boot 4.2.1: the rule still applies | Without Spring Boot: publish such a builder, `PathPatternRequestMatcher.withDefaults().basePath("/mvc")`. Paths of other servlets then need `PathPatternRequestMatcher.withDefaults().matcher(...)` |
| The `typ` header of a JWT is checked by `JwtTypeValidator` in the default validators, no longer by Nimbus | An own list of validators that does not start from `JwtValidators.createDefault...` **no longer checks `typ`** | Build own validators with `JwtValidators.createDefaultWithValidators(...)` |
| Spring Security URL-encodes the client id and secret for the introspection endpoint | If you encoded them yourself, they are encoded twice: **every token gets 401** | Pass the plain values to `SpringOpaqueTokenIntrospector.withIntrospectionUri(...)` |
| Redirects to the login page are relative | `Location: /login` instead of `https://host/login` | Fix tests that expect an absolute URL |
| The authorization server requires PKCE for the authorization code grant | Clients that send no `code_challenge` get an error | Fix the clients, or allow it for one client in its `ClientSettings` |
| Jackson 3 | Sessions, saved requests and authorizations that were stored as JSON with Jackson 2 may not be readable | Test with data from the old version, or plan that users log in again |

## Kotlin

`authorizeRequests { }` is gone. In `authorizeHttpRequests { }` the access is an `AuthorizationManager`, not a SpEL
string, see `kotlin.md` in spring-security-code.
