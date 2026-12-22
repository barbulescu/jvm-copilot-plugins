# From 7.0 to 7.2

Small steps. 7.1 adds features and still uses Spring Framework 7.0. 7.2 uses Spring Framework 7.1, which Spring Boot 4.2
brings.

## Behaves differently

| Since | Change | What happens | What to do |
|---|---|---|---|
| 7.2 | `NimbusJwtDecoder` waits 30 seconds for the JWK Set. 7.0 and 7.1 waited 500 ms | A slow identity provider no longer fails fast, but blocks request threads longer | Set own timeouts, see "Keys of the identity provider" in `caching.md` of spring-security-code |
| 7.2 | `SpringOpaqueTokenIntrospector` and `RestClientOpaqueTokenIntrospector` send `Content-Type: application/x-www-form-urlencoded` | Identity providers that needed it now work | Nothing, unless own code sets another type |
| 7.2 | One-time token login can check the account status: `OneTimeTokenAuthenticationProvider.setUserDetailsChecker(...)` | **Without it, locked and disabled users can still log in with a one-time token,** as in 6.4 to 7.1 | Set `new AccountStatusUserDetailsChecker()`. Before 7.2, send no tokens to locked accounts |
| 7.2 | WebFlux: HTTP methods in lower case are treated as the upper-case method | `StrictServerWebExchangeFirewall` no longer rejects `get` | Nothing |

## New and useful

| Since | Feature |
|---|---|
| 7.1 | `RestClientOpaqueTokenIntrospector` |
| 7.1 (Spring Boot 4.1) | `spring.security.oauth2.resourceserver.jwt.authorities-claim-expressions`, see `oauth2.md` in spring-security-code |
| 7.1 | `ConditionalAuthorizationManager`, conditions for multi-factor authentication |
