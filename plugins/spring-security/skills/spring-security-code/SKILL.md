---
name: spring-security-code
description: Write, review or refactor Spring Security configuration and code in Java or with the Kotlin DSL, using only what the project's Spring Security version (5.0 to 7.2) supports. Covers filter chains, request and method authorization, CSRF, CORS, sessions and passwords, OAuth2 login, resource servers, calls to other services from RestClient, WebClient and HTTP interfaces with client credentials, token relay and token exchange (on-behalf-of), the authorization server, the caching of keys, tokens, users and method results, the user in Kotlin coroutines, and tests with tokens signed by a key pair in memory, with the traps that leave data open or fetch a token on every request without any error. Use when writing or reviewing security code, securing an endpoint or a method, calling another service with OAuth2, caching something that depends on the user, or asking whether a Spring Security feature is available. To raise the Spring Security version itself, use spring-security-upgrade.
---

# Spring Security code

Three rules decide everything here:

1. **The project's Spring Security version limits what you may use.** Never use a newer feature, and never raise a
   version as a side effect of another task.
2. **Deny by default.** Every request and every secured method has a rule, and the last rule of each chain denies or
   requires a login. Grant the least that works.
3. **Security fails open without an error.** A rule in the wrong order, a missing annotation, a validator that is not
   there, a cache key without the user: the application starts and answers. Prove each rule with a test that is refused.

## 1. Find the versions and the setup

| Build | Look for |
|---|---|
| Maven | `spring-security.version`, the `spring-security-bom`, or the version that Spring Boot manages. Check parent POMs |
| Gradle | The same in the build file, the version catalog `gradle/libs.versions.toml`, or the Spring Boot BOM |

Then find:

- **Servlet or reactive:** `HttpSecurity` and `SecurityFilterChain`, or `ServerHttpSecurity` and `SecurityWebFilterChain`.
- **Style:** Java DSL, Kotlin DSL (`http { }`), or XML (`<http>`). Follow the style of the project.
- **OAuth2 roles:** login (`oauth2Login`), resource server (`oauth2ResourceServer`), client of other services
  (`spring-security-oauth2-client`, `OAuth2AuthorizedClientManager`), authorization server.
- **Old libraries:** `spring-security-oauth2` with `@EnableResourceServer`, or the Keycloak adapters. Replace them first,
  with spring-security-upgrade.
- **Caches:** `@EnableCaching`, Caffeine, Redis, `UserCache`, a `Cache` given to a decoder.

State the result in one line, for example: "Spring Security 6.5.11 from Spring Boot 3.5.16, servlet, Java DSL, resource
server with JWT, client credentials to the billing service."

Do not add a dependency, an identity provider, a cache or a new grant type without asking.

## 2. Pick features

Read [references/features.md](references/features.md). It lists each feature with the first version that has it and what
to use before that. Follow the style of the surrounding code, and do not modernize code outside the task.

## 3. Write the configuration

Read [references/design.md](references/design.md) before you add or change a filter chain, a rule, method security, CSRF,
CORS, sessions or passwords. In short:

- **One filter chain for each kind of client:** programs with tokens, browsers with a session. Each chain has a
  `securityMatcher`, the most specific comes first, and only the last one matches every request.
- **Rules go from specific to general.** The first matching rule decides. End with an explicit `anyRequest()`.
- **Request rules protect URLs, method security protects use cases and objects.** Turn method security on, or the
  annotations do nothing.
- **Keep CSRF protection** for everything that a browser sends with a cookie.
- **One responsibility for each class:** the configuration decides who may do what, an authorization bean decides about
  an object (`@orderAccess.canRead(#id, authentication)`), and controllers and services contain no security code.

## 4. OAuth2

Read [references/oauth2.md](references/oauth2.md) for login, resource servers and the authorization server, and
[references/oauth2-calls.md](references/oauth2-calls.md) before you call another service with a token from `RestClient`,
`WebClient` or an HTTP interface. In short:

- A resource server checks the **issuer and the audience**, not only the signature, and maps authorities explicitly.
- To call another service for a user, use **token exchange** (on-behalf-of). Forward the user's token only to a service
  in its audience.
- To call a service for the application itself, use **client credentials with one fixed, authenticated principal**. A
  fixed name alone gets a new token on every request of a resource server.
- The token manager of Spring Security needs the HTTP request: on another thread, use
  `AuthorizedClientServiceOAuth2AuthorizedClientManager`.
- On Spring Boot 4, `@ClientRegistrationId` on an HTTP interface does nothing without an
  `OAuth2RestClientHttpServiceGroupConfigurer` bean.

## 5. Caching

Read [references/caching.md](references/caching.md) before you cache keys, tokens, users or the result of a method that
depends on the user. Spring Security already caches some of these, under keys that surprise.

## 6. Kotlin

Read [references/kotlin.md](references/kotlin.md) for the Kotlin DSL: its import differs before 6.0, and some features
have no Kotlin DSL.

Read [references/coroutines.md](references/coroutines.md) before you use the user, `@PreAuthorize` or `@PostAuthorize` in
a `suspend` function of Spring MVC: after the first suspension the user is gone, unless the project keeps it.

## 7. Verify

1. Compile and run the tests with the project's own wrapper (`./mvnw`, `./gradlew`), for the changed module first.
2. For each rule, write a test for an allowed user and a test that is refused: **401** without a login and **403** with the
   wrong authority. A rule without a refused test is not tested.
3. Test with the real filter chain: MockMvc with `springSecurity()`, or `@WebMvcTest` with the configuration imported. A
   unit test of the configuration class proves nothing.
4. `jwt()` and `opaqueToken()` skip the decoder, its validators and the authorities converter. Add tests with real
   tokens signed by a key pair in memory, with the production decoder: read
   [references/oauth2-testing.md](references/oauth2-testing.md).
5. Report what you ran and the result. If you could not run it, say so.

## Reviews

Report problems in this order, each with the file, the line and the consequence:

1. Open access: rules in the wrong order, `permitAll` too wide, method security not turned on, `web.ignoring()` for more
   than static files
2. Token checks: no issuer or audience check, tokens forwarded to the wrong service, secrets in code or logs, a token
   fetched on every request (a fixed principal given only as a name, a token that lives 60 seconds or less)
3. Leaks: cache keys without the user, a cache asked before the authorization, error details, `@AuthenticationPrincipal`
   that is `null`, the user read or `@PreAuthorize` called after a suspension in a `suspend` function
4. Code that does not work on the project's version
5. Responsibility, cohesion and coupling
6. Older style where a supported feature would be clearly better

Mark suggestions that need a newer version as "after upgrading to Spring Security N". Do not mix them with the rest.
