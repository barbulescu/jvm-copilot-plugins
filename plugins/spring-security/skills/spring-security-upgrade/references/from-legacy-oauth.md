# From Spring Security OAuth 2.x and the Keycloak adapters

Both build on `WebSecurityConfigurerAdapter`, so neither works with Spring Security 6. Both are finished:
`spring-security-oauth2` 2.5.2.RELEASE and `spring-security-oauth2-autoconfigure` 2.6.8 came out in 2022, the Keycloak
adapters for Spring ended with 25.0.3 in 2024. Replace them **on the current Spring Security 5 version, before the step to
6.0**, in a step of its own.

The new code checks less by default than the old one. Write the token tests from SKILL.md first, with real tokens of
the identity provider: a token for this service, for another service, from another realm or tenant, expired, without
the role.

## Spring Security OAuth 2.x

| Old | New |
|---|---|
| `@EnableResourceServer`, `ResourceServerConfigurerAdapter` | `oauth2ResourceServer(...)` in a `SecurityFilterChain` |
| `JwtAccessTokenConverter` with a signing key | `NimbusJwtDecoder.withSecretKey(...)`, `withPublicKey(...)`, or `jwk-set-uri` |
| `RemoteTokenServices` and `/oauth/check_token` | Opaque tokens with an introspection endpoint (RFC 7662). Test it with real tokens: `check_token` is not that standard |
| `#oauth2.hasScope('orders')` | `hasAuthority('SCOPE_orders')` |
| `@EnableOAuth2Sso` | `oauth2Login(...)` |
| `@EnableOAuth2Client`, `OAuth2RestTemplate`, `ClientCredentialsResourceDetails` | `spring-security-oauth2-client` with `OAuth2AuthorizedClientManager`, see `oauth2.md` in spring-security-code |
| `OAuth2Authentication`, `OAuth2AuthenticationDetails.getTokenValue()` | `JwtAuthenticationToken`, `getToken().getTokenValue()` |
| `security.oauth2.*` properties | `spring.security.oauth2.*` |
| `@EnableAuthorizationServer`, `AuthorizationServerConfigurerAdapter` | Spring Authorization Server (0.3 for 5.7, 0.4 for 5.8, 1.x for 6.x), part of Spring Security from 7.0, or an external identity provider |

**Behaves differently.** The old token converter read the claims `user_name`, `authorities`, `scope` and `client_id`, and
the old resource server refused tokens without its resource id in `aud`:

| Old | New default | Consequence | What to do |
|---|---|---|---|
| Authorities from the claim `authorities`, such as `ROLE_ADMIN` | Only `scope` and `scp`, as `SCOPE_...` | **Every `hasRole` refuses** | `JwtGrantedAuthoritiesConverter` with claim name `authorities` and an empty prefix |
| The user name from `user_name` | `sub` | `authentication.getName()` changes: ownership checks and audit logs differ. Client tokens have no `user_name` | `setPrincipalClaimName("user_name")` where the claim exists |
| `resourceId("orders")`: tokens without `orders` in `aud` are refused | No audience check | **Tokens for every other service are accepted** | Add the audience check, see `oauth2.md` |
| Errors as JSON in the body | Errors in the `WWW-Authenticate` header, empty body | Clients that read the body | Tell the client teams, or add an own `AuthenticationEntryPoint` |

## Keycloak adapters

| Old | New |
|---|---|
| `keycloak-spring-boot-starter`, `KeycloakWebSecurityConfigurerAdapter` | Resource server or `oauth2Login` |
| `keycloak.auth-server-url`, `keycloak.realm` | `issuer-uri: https://host/realms/shop`. Keycloak before 17 has `/auth/realms/shop` |
| `keycloak.bearer-only: true` | Resource server |
| `keycloak.principal-attribute: preferred_username` | `principal-claim-name: preferred_username` (Spring Boot 3.3) or `setPrincipalClaimName`. Users can change it if the realm allows that: `sub` is safer |
| Realm roles, `realm_access.roles` | See "Map the authorities" in `oauth2.md` |
| `keycloak.use-resource-role-mappings: true`, client roles in `resource_access.<client>.roles` | The same, with the expression `[resource_access][orders-service][roles]` (Spring Boot 4.1) or an own converter |
| `SimpleAuthorityMapper`, often with `setConvertToUpperCase(true)` | Map the case the same way, or `hasRole("ADMIN")` refuses a role named `admin` |
| `KeycloakAuthenticationToken`, `KeycloakPrincipal`, `AccessToken` | `JwtAuthenticationToken`, `Jwt` |
| `KeycloakRestTemplate` | Token relay or token exchange, see `oauth2.md` |
| `keycloak.json`, `KeycloakConfigResolver` for several realms | `JwtIssuerAuthenticationManagerResolver` with the list of trusted issuers |

**The audience.** Keycloak puts the client of the service into `aud` only with an audience mapper. Without one, the
audience is often only `account`. Add the mapper in Keycloak first, then the audience check in the service. Do not skip
the check because the tokens do not have it yet.
