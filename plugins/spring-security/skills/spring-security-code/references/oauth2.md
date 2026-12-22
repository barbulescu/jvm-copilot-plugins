# OAuth2 and OpenID Connect

## Which role

| The application... | Role | Spring Boot 2 and 3 starter | Spring Boot 4 starter |
|---|---|---|---|
| Lets users log in at an identity provider | Login (client) | `spring-boot-starter-oauth2-client` | `spring-boot-starter-security-oauth2-client` |
| Accepts bearer tokens | Resource server | `spring-boot-starter-oauth2-resource-server` | `spring-boot-starter-security-oauth2-resource-server` |
| Calls other services with tokens | Client | `spring-boot-starter-oauth2-client` | `spring-boot-starter-security-oauth2-client` |
| Issues tokens | Authorization server | `spring-boot-starter-oauth2-authorization-server` from 3.1 | `spring-boot-starter-security-oauth2-authorization-server` |

An application often has two roles, such as a resource server that calls other services. Each role has its own chain
or its own beans. Do not mix them in one class.

## Resource server

### Check the issuer and the audience

The decoder always checks the signature and the times (`exp`, `nbf`, with 60 seconds of tolerance). The rest depends on
how it is configured. Tested on 5.8.16, 6.5.11 and 7.2.1 with a token from another issuer for another audience: a decoder
from the key alone accepts it, and one with the validators below refuses it. With `issuer-uri`, Spring Boot adds only
the issuer check:

| Configuration | Issuer checked | Audience checked |
|---|---|---|
| `jwk-set-uri` or `public-key-location` only | **No** | **No** |
| `issuer-uri` | Yes | **No** |
| `issuer-uri` and `audiences` (Spring Boot 2.7 and later) | Yes | Yes |
| Own `JwtDecoder` bean | Only with the validators that you set | Only with the validators that you set |

Without an audience check, a token that the identity provider issued for any other service is accepted, as long as the
signature is valid. Without an issuer check, so is a token from another tenant that shares the keys, as in Microsoft
Entra ID. **Check both, always.**

```java
// security: 5.3
import java.util.List;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

@Configuration
class TokenValidation {
    private static final String ISSUER = "https://idp.example.com/realms/shop";
    private static final String AUDIENCE = "orders-service";

    @Bean
    JwtDecoder jwtDecoder() {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSetUri(ISSUER + "/protocol/openid-connect/certs").build();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                JwtValidators.createDefaultWithIssuer(ISSUER),
                new JwtClaimValidator<List<String>>(JwtClaimNames.AUD, aud -> aud != null && aud.contains(AUDIENCE))));
        return decoder;
    }
}
```

From 6.5, `new JwtAudienceValidator(AUDIENCE)` replaces the `JwtClaimValidator`. In a real project, read the issuer and
the audience from the configuration.

### Map the authorities

By default, the claims `scope` or `scp` become `SCOPE_...` authorities, and nothing else. Roles in other claims, such as
`realm_access.roles` from Keycloak, are ignored, so every `hasRole` rule refuses. Choose the simplest option that the
version supports:

| Where the roles are | Spring Boot properties below `spring.security.oauth2.resourceserver.jwt` | Code |
|---|---|---|
| A top-level claim, such as `roles` | `authorities-claim-name: roles`, `authority-prefix: ROLE_` (Spring Boot 3.3) | `JwtGrantedAuthoritiesConverter` (5.2) |
| A nested claim, such as `realm_access.roles` | `authorities-claim-expressions: "[realm_access][roles]"`, `authority-prefix: ROLE_` (Spring Boot 4.1) | `ExpressionJwtGrantedAuthoritiesConverter` (6.4), or the converter below |

Tested on Spring Boot 4.2.1: the expression `[realm_access][roles]` works. A typing error, such as `[realm_access][role]`,
gives no authorities and no error: every request gets 403. The prefix of the expression converter is `SCOPE_`
unless you set another one.

```java
// security: 5.2
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;

@Configuration
class KeycloakRoles {

    @Bean
    JwtAuthenticationConverter jwtAuthenticationConverter() {
        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(KeycloakRoles::realmRoles);
        return converter;
    }

    @SuppressWarnings("unchecked")
    static Collection<GrantedAuthority> realmRoles(Jwt jwt) {
        Map<String, Object> realmAccess = jwt.getClaimAsMap("realm_access");
        Object roles = realmAccess == null ? null : realmAccess.get("roles");
        if (!(roles instanceof List)) {
            return Collections.emptyList();
        }
        return ((List<String>) roles).stream()
                .map(role -> new SimpleGrantedAuthority("ROLE_" + role))
                .collect(Collectors.toList());
    }
}
```

From 5.4, `oauth2ResourceServer(server -> server.jwt(...))` uses a `JwtAuthenticationConverter` bean. Before that, pass
it with `jwt.jwtAuthenticationConverter(...)`. Keep the scopes too if rules use them: combine this converter with a
`JwtGrantedAuthoritiesConverter`.

### Principal name

The name of the authentication is the `sub` claim. Change it with `principal-claim-name` (Spring Boot 3.3) or
`setPrincipalClaimName` (5.4) only to a claim that is unique and never changes. **Spring Security uses the name as the
key for stored client tokens**, see "Calls to other services" below. With several issuers, the same `sub` can belong to
two different users.

### More

- Opaque tokens are sent to the introspection endpoint on every request. Read `caching.md` before you cache the result.
- Several issuers: `JwtIssuerAuthenticationManagerResolver`. Trust a fixed list of issuers, never the `iss` claim of the
  token alone.
- An invalid token on a `permitAll()` path gets 401, see `design.md`.
- Keep the defaults for the algorithms. Set `jws-algorithms` only to the algorithms your identity provider uses.

## Calls to other services

| The service calls... | Use | Since |
|---|---|---|
| For itself, without a user: jobs, events | Client credentials, with one fixed principal name | 5.2 |
| For the user, and the target is in the audience of the user's token | Token relay: forward the token | Any |
| For the user, and the target is another audience | Token exchange (RFC 8693) | 6.3 |
| For the user, with a signed assertion (RFC 7523) | JWT bearer grant | 5.5 |

**Never forward a token to a service that is not in its audience,** and never to another company. That service could use
the token everywhere else the user has access. Token exchange gives a new token for one target, with only the scopes it
needs.

### Token exchange and client credentials with `RestClient`

```yaml
spring:
  security:
    oauth2:
      client:
        registration:
          billing:
            provider: idp
            client-id: orders-service
            client-secret: ${ORDERS_SERVICE_SECRET}
            authorization-grant-type: urn:ietf:params:oauth:grant-type:token-exchange
            scope: billing.read
          reporting:
            provider: idp
            client-id: orders-service
            client-secret: ${ORDERS_SERVICE_SECRET}
            authorization-grant-type: client_credentials
            scope: reports.write
        provider:
          idp:
            issuer-uri: https://idp.example.com/realms/shop
```

```java
// security: 6.4
import static org.springframework.security.oauth2.client.web.client.RequestAttributeClientRegistrationIdResolver.clientRegistrationId;
import static org.springframework.security.oauth2.client.web.client.RequestAttributePrincipalResolver.principal;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientProvider;
import org.springframework.security.oauth2.client.TokenExchangeOAuth2AuthorizedClientProvider;
import org.springframework.security.oauth2.client.endpoint.RestClientTokenExchangeTokenResponseClient;
import org.springframework.security.oauth2.client.web.client.OAuth2ClientHttpRequestInterceptor;
import org.springframework.security.oauth2.client.web.client.RequestAttributePrincipalResolver;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;

@Configuration
class DownstreamClients {

    /** Spring Security adds a provider bean to its OAuth2AuthorizedClientManager. */
    @Bean
    OAuth2AuthorizedClientProvider tokenExchange() {
        RestClientTokenExchangeTokenResponseClient tokens = new RestClientTokenExchangeTokenResponseClient();
        tokens.addParametersConverter(request -> {
            // Many identity providers need the target. Here it is the registration id, such as "billing".
            MultiValueMap<String, String> parameters = new LinkedMultiValueMap<>();
            parameters.add("audience", request.getClientRegistration().getRegistrationId());
            return parameters;
        });
        TokenExchangeOAuth2AuthorizedClientProvider provider = new TokenExchangeOAuth2AuthorizedClientProvider();
        provider.setAccessTokenResponseClient(tokens);
        return provider;
    }

    /** For the user: exchanges the token of the current request for one with the audience "billing". */
    @Bean
    RestClient billingClient(RestClient.Builder builder, OAuth2AuthorizedClientManager clients) {
        return builder.baseUrl("https://billing.example.com")
                .requestInterceptor(new OAuth2ClientHttpRequestInterceptor(clients))
                .build();
    }

    /** For the application: one client credentials token, whoever is logged in. */
    @Bean
    RestClient reportingClient(RestClient.Builder builder, OAuth2AuthorizedClientManager clients) {
        OAuth2ClientHttpRequestInterceptor interceptor = new OAuth2ClientHttpRequestInterceptor(clients);
        interceptor.setPrincipalResolver(new RequestAttributePrincipalResolver());
        return builder.baseUrl("https://reporting.example.com").requestInterceptor(interceptor).build();
    }
}

class Invoices {
    private final RestClient billingClient;

    Invoices(RestClient billingClient) {
        this.billingClient = billingClient;
    }

    String of(String customerId) {
        return billingClient.get().uri("/customers/{id}/invoices", customerId)
                .attributes(clientRegistrationId("billing"))
                .retrieve()
                .body(String.class);
    }
}

class Reports {
    private final RestClient reportingClient;

    Reports(RestClient reportingClient) {
        this.reportingClient = reportingClient;
    }

    void send(String report) {
        reportingClient.post().uri("/reports").body(report)
                .attributes(clientRegistrationId("reporting"))
                .attributes(principal("orders-service"))
                .retrieve()
                .toBodilessEntity();
    }
}
```

What the code does not show. The two token tests were run on 6.5.11 and 7.2.1:

- **Spring Security stores each token under the client registration and the principal name,** and uses it again until it
  expires. With token exchange, a second request of the same user with another incoming token still gets the first
  exchanged token. Principal names must be unique, see "Principal name" above.
- **Client credentials are stored per user, too.** Inside a request with a logged-in user, three users made three token
  requests. Set a fixed principal for the application, as `Reports` does.
- The subject token is the principal of the current authentication. In a resource server that is the `Jwt`. With
  `oauth2Login` it is an `OidcUser`, which is no token: the exchange does not happen. Set
  `setSubjectTokenResolver` to take the access token of the login.
- No actor token is sent. For delegation with an `act` claim, set `setActorTokenResolver`.
- `DefaultOAuth2AuthorizedClientManager` needs an HTTP request. For jobs without a request, use
  `AuthorizedClientServiceOAuth2AuthorizedClientManager` with a fixed principal.
- Before 6.4, there is no `OAuth2ClientHttpRequestInterceptor`: call `OAuth2AuthorizedClientManager.authorize(...)` in
  your own `ClientHttpRequestInterceptor`, or use `WebClient` with `ServletOAuth2AuthorizedClientExchangeFilterFunction`.
  Before 6.2, also declare the `OAuth2AuthorizedClientManager` bean with all providers yourself.
- From 7.0, an HTTP service interface can declare `@ClientRegistrationId("billing")` once for all its methods.

### Token relay

Only inside one trust boundary, and only when the target is in the token's audience:

```java
// security: 5.1
import java.io.IOException;
import org.springframework.http.HttpRequest;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

/** Forwards the bearer token of the current request. */
class TokenRelay implements ClientHttpRequestInterceptor {

    @Override
    public ClientHttpResponse intercept(HttpRequest request, byte[] body, ClientHttpRequestExecution execution)
            throws IOException {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication instanceof JwtAuthenticationToken) {
            request.getHeaders().setBearerAuth(((JwtAuthenticationToken) authentication).getToken().getTokenValue());
        }
        return execution.execute(request, body);
    }
}
```

## Login

- `oauth2Login` gives the authorities `OIDC_USER` or `OAUTH2_USER` from 6.0 (before: `ROLE_USER`), plus the scopes. Map
  roles with a `GrantedAuthoritiesMapper` or an own `OidcUserService`.
- The tokens of the login are stored in the HTTP session. Several instances need a shared session store, such as Spring
  Session.
- Use PKCE. Public clients always use it. For confidential clients, there is no Spring Boot property: set
  `OAuth2AuthorizationRequestCustomizers.withPkce()` on the `DefaultOAuth2AuthorizationRequestResolver` (5.7), or from 6.5
  `ClientSettings` with `requireProofKey(true)` on the `ClientRegistration`.
- Log out at the identity provider too: `OidcClientInitiatedLogoutSuccessHandler`. From 6.2, `oidcLogout` accepts
  back-channel logout.
- Ask only for the scopes you need. `offline_access` gives a refresh token that lives long.

## Authorization server

Up to 6.5 this is the separate project Spring Authorization Server: 1.x for Spring Security 6, 0.x for 5.7 and 5.8. From
7.0 it is part of Spring Security, configured with `oauth2AuthorizationServer(...)`.

```java
// security: 7.0
import java.util.UUID;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
class AuthorizationServerConfiguration {

    /** Only the endpoints of the authorization server. The login pages have their own chain with a later order. */
    @Bean
    @Order(1)
    SecurityFilterChain authorizationServer(HttpSecurity http) throws Exception {
        http.oauth2AuthorizationServer(server -> {
            http.securityMatcher(server.getEndpointsMatcher());
            server.oidc(Customizer.withDefaults());
        });
        return http.authorizeHttpRequests(requests -> requests.anyRequest().authenticated()).build();
    }

    /** The orders service may exchange a user's token for one that the billing service accepts. */
    static RegisteredClient ordersService(String encodedSecret) {
        return RegisteredClient.withId(UUID.randomUUID().toString())
                .clientId("orders-service")
                .clientSecret(encodedSecret)
                .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
                .authorizationGrantType(AuthorizationGrantType.TOKEN_EXCHANGE)
                .scope("billing.read")
                .build();
    }
}
```

- Token exchange needs Spring Authorization Server 1.3 (Spring Security 6.3) or Spring Security 7.
- Store clients and authorizations in a database: `JdbcRegisteredClientRepository`, `JdbcOAuth2AuthorizationService`. In
  memory, every token is lost at a restart, and several instances do not know each other's tokens.
- Load the signing keys from a key store. A key created at the start makes all tokens invalid at each restart, and
  differs between instances.
- From 7.0, PKCE is required by default for the authorization code grant.
- Resource servers behind it must still check the audience: an exchanged token is only safer when its audience is checked.
