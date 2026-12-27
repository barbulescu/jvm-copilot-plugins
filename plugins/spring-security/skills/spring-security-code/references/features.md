# Spring Security features by version

"Since" is the first Spring Security version that has the feature. `tests/spring-security/VerifyFeatures.main.kts` in the
repository of this plugin checks it against the published artifacts. Spring Boot 2.0 to 2.7 brings Spring Security 5.0
to 5.7, Spring Boot 3.0 to 3.5 brings 6.0 to 6.5, and Spring Boot 4.0 to 4.2 brings 7.0 to 7.2. The table in
spring-security-upgrade has the details.

## Configuration

| Feature | Since | Before that |
|---|---|---|
| `SecurityFilterChain` bean | 5.4 | `WebSecurityConfigurerAdapter`, removed in 6.0 |
| Lambda DSL, `Customizer.withDefaults()` | 5.2 | Chains with `.and()`, removed in 7.0 |
| `authorizeHttpRequests` | 5.5 | `authorizeRequests`, removed in 7.0 |
| `dispatcherTypeMatchers` | 5.5 | Only the `REQUEST` dispatch is checked |
| `requestMatchers("/path")` | 5.8 | `antMatchers`, `mvcMatchers`, removed in 6.0 |
| `securityMatcher` | 5.8 | `antMatcher`, or `requestMatchers()` on `HttpSecurity` |
| `with(configurer, customizer)` | 6.2 | `apply(configurer)`, deprecated but still there in 7.2 |
| `PathPatternRequestMatcher` | 6.5 | `AntPathRequestMatcher`, `MvcRequestMatcher`, removed in 7.0 |
| `redirectToHttps` | 6.5 | `requiresChannel` |

- `requestMatchers("/path")` uses Spring MVC's matching when Spring MVC is present, up to 6.5, and
  `PathPatternRequestMatcher` from 7.0. From 5.8.5, 6.0.5 and 6.1.2, it stops the start with "cannot decide whether these
  patterns are Spring MVC patterns" when a second servlet is registered, such as the H2 console. Pass a matcher
  object then.
- From 7.0, a pattern is the full path below the context path, and `**` may stand only at the start or the end.
  Spring Boot 4 adds the path of the `DispatcherServlet`, see `to-7.0.md` in spring-security-upgrade.

## Sessions and CSRF

| Feature | Since | Before that |
|---|---|---|
| Explicit save of the security context, `requireExplicitSave` | 5.7 | Saved automatically at the end of the request |
| Micrometer context propagation, `SecurityContextHolderThreadLocalAccessor` | 6.5 | `DelegatingSecurityContextAsyncTaskExecutor` |
| `XorCsrfTokenRequestAttributeHandler` | 5.8 | The same token value in each page |
| `csrf.spa()` | 7.0 | Cookie repository and token handler, see "CSRF" in `design.md` |

From 6.0, the explicit save and the XOR token are the defaults. `csrf.spa()` has no Kotlin DSL, see `kotlin.md`.

## Authorization

| Feature | Since | Before that |
|---|---|---|
| `AuthorizationManager`, `access(...)` with a lambda | 5.5 | `AccessDecisionVoter` and SpEL strings |
| `@EnableMethodSecurity` | 5.6 | `@EnableGlobalMethodSecurity(prePostEnabled = true)` |
| `@AuthorizeReturnObject`, `@HandleAuthorizationDenied` | 6.3 | Checks in the service |
| `RoleHierarchyImpl.withDefaultRolePrefix()` | 6.3 | `setHierarchy("ROLE_ADMIN > ROLE_USER")` |
| Templates in security annotations, `AnnotationTemplateExpressionDefaults` | 6.4 | The full expression in each annotation |
| `hasAllAuthorities` | 7.0 | `access(...)` with own code |
| Multi-factor authentication, `@EnableMultiFactorAuthentication` | 7.0 | Own step-up rules |

- `@EnableGlobalMethodSecurity` still exists in 7.2, but from 7.0 it needs `spring-security-access`, or the start fails.
  Replace it: it also asks a `@Cacheable` cache before it checks the user, see `caching.md`.
- The access API (`AccessDecisionManager`, `AccessDecisionVoter`) moved to `spring-security-access` in 7.0.

## Authentication

| Feature | Since | Before that |
|---|---|---|
| `CompromisedPasswordChecker` | 6.3 | Own check |
| One-time token login | 6.4 | Own login link |
| Account status check for one-time tokens, `setUserDetailsChecker` | 7.2 | Check in the `OneTimeTokenGenerationSuccessHandler` |
| Passkeys, `webAuthn` | 6.4 | A WebAuthn library |

## OAuth2 resource server

| Feature | Since | Before that |
|---|---|---|
| JWT resource server, `oauth2ResourceServer` | 5.1 | Spring Security OAuth 2.x, see spring-security-upgrade |
| Opaque tokens | 5.2 | Not supported |
| `JwtGrantedAuthoritiesConverter` with claim name and prefix | 5.2 | Own converter |
| `JwtClaimValidator` | 5.3 | Own `OAuth2TokenValidator` |
| Several issuers, `JwtIssuerAuthenticationManagerResolver` | 5.3 | Own `AuthenticationManagerResolver` |
| `JwtAuthenticationConverter.setPrincipalClaimName` | 5.4 | Own converter |
| `NimbusJwtDecoder.withIssuerLocation` | 6.1 | `JwtDecoders.fromIssuerLocation`, which calls the issuer when the bean is created |
| `JwtValidators.createDefaultWithValidators` | 6.3 | `DelegatingOAuth2TokenValidator` |
| `ExpressionJwtGrantedAuthoritiesConverter` | 6.4 | Own converter for nested claims |
| `JwtAudienceValidator`, `JwtTypeValidator` | 6.5 | `JwtClaimValidator` on `aud` |
| DPoP-bound access tokens | 6.5 | Not supported |
| Protected resource metadata | 7.0 | Not supported |
| `RestClientOpaqueTokenIntrospector` | 7.1 | `SpringOpaqueTokenIntrospector` |

`JwtIssuerAuthenticationManagerResolver.fromTrustedIssuers(...)` needs 6.2. Before that, use the constructor.

Spring Boot properties below `spring.security.oauth2.resourceserver.jwt`: `audiences` from Spring Boot 2.7;
`authority-prefix`, `authorities-claim-name`, `authorities-claim-delimiter` and `principal-claim-name` from 3.3;
`authorities-claim-expressions` from 4.1.

## OAuth2 client

| Feature | Since | Before that |
|---|---|---|
| `oauth2Client`, `@RegisteredOAuth2AuthorizedClient` | 5.1 | `OAuth2RestTemplate` from Spring Security OAuth |
| `OAuth2AuthorizedClientManager`, client credentials | 5.2 | `OAuth2RestTemplate` from Spring Security OAuth |
| `JdbcOAuth2AuthorizedClientService` | 5.3 | Only in memory |
| JWT bearer grant | 5.5 | Own `OAuth2AuthorizedClientProvider` |
| `OAuth2AuthorizedClientProvider` beans are used automatically | 6.2 | Own `OAuth2AuthorizedClientManager` bean |
| OIDC back-channel logout | 6.2 | Not supported |
| Token exchange | 6.3 | Own `OAuth2AuthorizedClientProvider` |
| `OAuth2ClientHttpRequestInterceptor` for `RestClient` | 6.4 | `WebClient` with `ServletOAuth2AuthorizedClientExchangeFilterFunction`, or own interceptor |
| `RequestAttributePrincipalResolver` | 6.4 | `OAuth2AuthorizeRequest` with `principal(...)` |
| `RestClient...TokenResponseClient` | 6.4 | `Default...TokenResponseClient`, removed in 7.0 |
| PKCE for confidential clients, `OAuth2AuthorizationRequestCustomizers.withPkce()` | 5.7 | Only for public clients |
| PKCE for confidential clients in the registration, `ClientSettings.requireProofKey` | 6.5 | `withPkce()` |
| `@ClientRegistrationId` on HTTP service interfaces | 7.0 | `clientRegistrationId(...)` on each request |
| `OAuth2RestClientHttpServiceGroupConfigurer`, `OAuth2WebClientHttpServiceGroupConfigurer` for `@ImportHttpServices` groups | 7.0 | `HttpServiceProxyFactory` over an own client, see `oauth2-calls.md` |
| Token exchange in WebFlux, `TokenExchangeReactiveOAuth2AuthorizedClientProvider` | 6.3 | Own `ReactiveOAuth2AuthorizedClientProvider` |
| `setPrincipalResolver` on the `WebClient` filter functions | 7.1 | `authorize(...)` with an authenticated principal, then `oauth2AuthorizedClient(...)` |

The password grant was removed in 7.0.

## Authorization server

| Feature | Since | Before that |
|---|---|---|
| Device authorization grant | 6.1 | Not supported |
| Token exchange grant in the authorization server | 6.3 | Not supported |
| `oauth2AuthorizationServer(...)` in `HttpSecurity` | 7.0 | `OAuth2AuthorizationServerConfigurer` from Spring Authorization Server 1.x |

Up to 6.5, the authorization server is the separate project Spring Authorization Server: 0.3 for 5.7, 0.4 for 5.8, and
1.0 to 1.5 for 6.0 to 6.5. "Since" here is the Spring Security version that goes with it. From 7.0 it is part of Spring
Security, with the same version.

## Caching

| Feature | Since | Before that |
|---|---|---|
| `NimbusJwtDecoder` with a Spring `Cache` for the JWK Set | 5.4 | Own `JWKSource` |
| `CachingUserDetailsService` in `spring-security-core` | 5.2 | The same class in `spring-security-config` |

## Kotlin DSL

| Feature | Since | Before that |
|---|---|---|
| Kotlin DSL, `http { }` | 5.3 | The Java DSL from Kotlin |
| Kotlin DSL for WebFlux | 5.4 | The Java DSL from Kotlin |
| `authorizeHttpRequests { }` in Kotlin | 5.7 | `authorizeRequests { }` |
| Kotlin DSL in the package `config.annotation.web` | 6.0 | `config.web.servlet`, with another import |
| `with(...)` in Kotlin | 6.2 | `apply(...)` |
| `oidcLogout { }` in Kotlin | 6.2 | The Java DSL |
| `oneTimeTokenLogin { }`, `webAuthn { }` in Kotlin | 6.4 | The Java DSL |

## Tests

| Feature | Since | Before that |
|---|---|---|
| `jwt()` | 5.2 | `@WithMockUser` with `SCOPE_` authorities |
| `opaqueToken()`, `oidcLogin()`, `oauth2Login()`, `oauth2Client()` | 5.3 | `@WithMockUser`, or own `Authentication` |
| `NimbusJwtEncoder`, to sign tokens with a key pair of the test | 5.6 | Nimbus `SignedJWT` directly |
| `NimbusJwtEncoder.withKeyPair(...)` | 7.0 | `new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(key)))` |
