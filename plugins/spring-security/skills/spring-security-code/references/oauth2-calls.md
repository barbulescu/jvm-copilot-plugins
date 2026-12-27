# Calls to other services with OAuth2

How a service gets a token for another service and sends it with `RestClient`, `WebClient` and HTTP interfaces:
client credentials for the service itself, token exchange on behalf of the user, and token relay.

Every row of "Traps" below was run with a real Spring Authorization Server, a resource server behind it and the calling
service in one JVM, on Spring Boot 3.5.16 (Boot 3.5: Spring Security 6.5.11, Spring Authorization Server 1.5) and 4.2.1
(Boot 4.2: Spring Security 7.2.1), in Spring MVC and in WebFlux. The users got their tokens with the authorization code
grant and PKCE.

## Which grant

| The service calls... | Use | Since |
|---|---|---|
| For itself, without a user: jobs, events, reference data | Client credentials, with one fixed **authenticated** principal | 5.2 |
| For the user, and the target is in the audience of the user's token | Token relay: forward the token | Any |
| For the user, and the target is another audience (on-behalf-of) | Token exchange (RFC 8693) | 6.3 |
| For the user, at Microsoft Entra ID (on-behalf-of) | JWT bearer grant with `requested_token_use=on_behalf_of` | 5.5, `RestClient...` 6.4 |

**Never forward a token to a service that is not in its audience,** and never to another company: that service could
use it everywhere else the user has access. A resource server that checks its audience refuses it anyway: tested, the
relayed user token (audience `orders`) got 401 from billing.

## Which client

| Client | Spring MVC | WebFlux |
|---|---|---|
| `RestClient` | `OAuth2ClientHttpRequestInterceptor(manager)` (6.4) | Not used: it blocks |
| `WebClient` | `ServletOAuth2AuthorizedClientExchangeFilterFunction(manager)` (5.2) | `ServerOAuth2AuthorizedClientExchangeFilterFunction(manager)` (5.2) |
| HTTP interface, Spring Boot 4 | `@ImportHttpServices`, `@ClientRegistrationId` and an `OAuth2RestClientHttpServiceGroupConfigurer` bean (7.0) | The same with `clientType = WEB_CLIENT` and `OAuth2WebClientHttpServiceGroupConfigurer` (7.0) |
| HTTP interface, Spring Boot 3 | `HttpServiceProxyFactory` over a `RestClient` whose interceptor has a `ClientRegistrationIdResolver` (6.4) | `HttpServiceProxyFactory` over a `WebClient` with `setDefaultClientRegistrationId` |

`manager` is the `OAuth2AuthorizedClientManager` (`ReactiveOAuth2AuthorizedClientManager` in WebFlux) that Spring
Security registers from 6.2, with every `OAuth2AuthorizedClientProvider` bean added. Before 6.2, declare it yourself.
Before 6.4 there is no `OAuth2ClientHttpRequestInterceptor`: call `manager.authorize(...)` in your own
`ClientHttpRequestInterceptor`, or use `WebClient`.

## Registrations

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

## `RestClient`

```java
// security: 6.4
import static org.springframework.security.oauth2.client.web.client.RequestAttributeClientRegistrationIdResolver.clientRegistrationId;

import java.util.List;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientProvider;
import org.springframework.security.oauth2.client.TokenExchangeOAuth2AuthorizedClientProvider;
import org.springframework.security.oauth2.client.endpoint.RestClientTokenExchangeTokenResponseClient;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.client.web.client.OAuth2ClientHttpRequestInterceptor;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;

@Configuration
class DownstreamClients {

    /** The application itself. Authenticated, so that its token is stored once and not in a session. */
    static final Authentication APPLICATION = UsernamePasswordAuthenticationToken.authenticated("orders-service", null, List.of());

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
    RestClient billingClient(RestClient.Builder builder, OAuth2AuthorizedClientManager clients,
            OAuth2AuthorizedClientRepository authorizedClients) {
        OAuth2ClientHttpRequestInterceptor interceptor = new OAuth2ClientHttpRequestInterceptor(clients);
        // Forget the token when billing answers 401 invalid_token, so that the next call gets a new one.
        interceptor.setAuthorizationFailureHandler(OAuth2ClientHttpRequestInterceptor.authorizationFailureHandler(authorizedClients));
        return builder.baseUrl("https://billing.example.com").requestInterceptor(interceptor).build();
    }

    /** For the application: one client credentials token, whoever is logged in. */
    @Bean
    RestClient reportingClient(RestClient.Builder builder, OAuth2AuthorizedClientManager clients) {
        OAuth2ClientHttpRequestInterceptor interceptor = new OAuth2ClientHttpRequestInterceptor(clients);
        interceptor.setPrincipalResolver(request -> APPLICATION);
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
                .retrieve()
                .toBodilessEntity();
    }
}
```

- `RequestAttributePrincipalResolver.principal("orders-service")`, with a name, looks the same and is not: see "Traps".
  Pass `principal(APPLICATION)` per request if one client serves both.
- The client registration can also be fixed for a client: `interceptor.setClientRegistrationIdResolver(request -> "billing")`.

### Token exchange

- The subject token is the principal of the current authentication. In a resource server it is the `Jwt`, sent as
  `subject_token_type=urn:ietf:params:oauth:token-type:jwt`. After `oauth2Login` it is an `OidcUser`, which is no token:
  the call goes out **without a token** and no error is raised. Set `setSubjectTokenResolver` to take the access token of
  the login.
- No actor token is sent. For delegation with an `act` claim, set `setActorTokenResolver`.
- The `audience` parameter is a request. Check the `aud` of the token you get: Spring Authorization Server ignores it, see
  "Traps".

### Microsoft Entra ID on-behalf-of

Entra ID does not support RFC 8693. Its on-behalf-of flow is the JWT bearer grant with the user's token as the
assertion and `requested_token_use=on_behalf_of`, as [Microsoft documents it](https://learn.microsoft.com/en-us/entra/identity-platform/v2-oauth2-on-behalf-of-flow).
Use `authorization-grant-type: urn:ietf:params:oauth:grant-type:jwt-bearer` and a scope such as
`api://billing/.default`. This was compiled, not run against Entra ID:

```java
// security: 6.4
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.client.JwtBearerOAuth2AuthorizedClientProvider;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientProvider;
import org.springframework.security.oauth2.client.endpoint.RestClientJwtBearerTokenResponseClient;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

@Configuration
class EntraOnBehalfOf {

    /** The assertion is the Jwt of the current request. */
    @Bean
    OAuth2AuthorizedClientProvider onBehalfOf() {
        RestClientJwtBearerTokenResponseClient tokens = new RestClientJwtBearerTokenResponseClient();
        tokens.addParametersConverter(request -> {
            MultiValueMap<String, String> parameters = new LinkedMultiValueMap<>();
            parameters.add("requested_token_use", "on_behalf_of");
            return parameters;
        });
        JwtBearerOAuth2AuthorizedClientProvider provider = new JwtBearerOAuth2AuthorizedClientProvider();
        provider.setAccessTokenResponseClient(tokens);
        return provider;
    }
}
```

### Another thread

`DefaultOAuth2AuthorizedClientManager`, the one Spring Security registers, needs the HTTP request. On another thread it
throws `IllegalArgumentException: servletRequest cannot be null`, also when the user was copied to that thread. A resource
server keeps no tokens in the session, so it can use `AuthorizedClientServiceOAuth2AuthorizedClientManager`, which needs
no request. Tested: token exchange on a `CompletableFuture` with `DelegatingSecurityContextExecutorService`, and client
credentials on a plain executor.

```java
// security: 6.4
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.client.AuthorizedClientServiceOAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientProvider;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientProviderBuilder;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientService;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.client.OAuth2ClientHttpRequestInterceptor;
import org.springframework.web.client.RestClient;

@Configuration
class AsyncClients {

    /** Not a bean of type OAuth2AuthorizedClientManager: that would replace the one of Spring Security. */
    @Bean
    RestClient billingAsyncClient(RestClient.Builder builder, ClientRegistrationRepository registrations,
            OAuth2AuthorizedClientService authorizedClients, OAuth2AuthorizedClientProvider tokenExchange) {
        AuthorizedClientServiceOAuth2AuthorizedClientManager manager =
                new AuthorizedClientServiceOAuth2AuthorizedClientManager(registrations, authorizedClients);
        manager.setAuthorizedClientProvider(OAuth2AuthorizedClientProviderBuilder.builder()
                .provider(tokenExchange)
                .clientCredentials()
                .build());
        return builder.baseUrl("https://billing.example.com")
                .requestInterceptor(new OAuth2ClientHttpRequestInterceptor(manager))
                .build();
    }
}
```

An application with `oauth2Login` keeps the tokens of the login in the session: there, get the token on the request
thread and pass it on.

## `WebClient`

In Spring MVC, the filter finds the request and the user through a Reactor hook of Spring Security. It works for a
`WebClient` that runs on the request thread and ends in `block()`. With `subscribeOn(...)`, the call runs on another
thread and throws `servletRequest cannot be null`. Prefer `RestClient` in Spring MVC.

```java
// security: 5.2
import static org.springframework.security.oauth2.client.web.reactive.function.client.ServletOAuth2AuthorizedClientExchangeFilterFunction.clientRegistrationId;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.web.reactive.function.client.ServletOAuth2AuthorizedClientExchangeFilterFunction;
import org.springframework.web.reactive.function.client.WebClient;

@Configuration
class MvcWebClient {

    @Bean
    WebClient billingWebClient(WebClient.Builder builder, OAuth2AuthorizedClientManager clients) {
        return builder.baseUrl("https://billing.example.com")
                .filter(new ServletOAuth2AuthorizedClientExchangeFilterFunction(clients))
                .build();
    }

    static String invoices(WebClient billing, String customerId) {
        return billing.get().uri("/customers/{id}/invoices", customerId)
                .attributes(clientRegistrationId("billing"))
                .retrieve()
                .bodyToMono(String.class)
                .block();
    }
}
```

In WebFlux the user is in the Reactor context, so any thread works. Token exchange needs a
`ReactiveOAuth2AuthorizedClientProvider` bean. For a fixed principal, authorize with an authenticated one and pass the
client; from 7.1, `setPrincipalResolver(request -> Mono.just(APPLICATION))` on the filter does the same for every request.

```java
// security: 6.3
import static org.springframework.security.oauth2.client.web.reactive.function.client.ServerOAuth2AuthorizedClientExchangeFilterFunction.clientRegistrationId;
import static org.springframework.security.oauth2.client.web.reactive.function.client.ServerOAuth2AuthorizedClientExchangeFilterFunction.oauth2AuthorizedClient;

import java.util.Collections;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.oauth2.client.OAuth2AuthorizeRequest;
import org.springframework.security.oauth2.client.ReactiveOAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.ReactiveOAuth2AuthorizedClientProvider;
import org.springframework.security.oauth2.client.TokenExchangeReactiveOAuth2AuthorizedClientProvider;
import org.springframework.security.oauth2.client.endpoint.WebClientReactiveTokenExchangeTokenResponseClient;
import org.springframework.security.oauth2.client.web.reactive.function.client.ServerOAuth2AuthorizedClientExchangeFilterFunction;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

@Configuration
class ReactiveClients {

    @Bean
    ReactiveOAuth2AuthorizedClientProvider tokenExchange() {
        WebClientReactiveTokenExchangeTokenResponseClient tokens = new WebClientReactiveTokenExchangeTokenResponseClient();
        tokens.addParametersConverter(request -> {
            MultiValueMap<String, String> parameters = new LinkedMultiValueMap<>();
            parameters.add("audience", request.getClientRegistration().getRegistrationId());
            return parameters;
        });
        TokenExchangeReactiveOAuth2AuthorizedClientProvider provider = new TokenExchangeReactiveOAuth2AuthorizedClientProvider();
        provider.setAccessTokenResponseClient(tokens);
        return provider;
    }

    @Bean
    WebClient downstream(WebClient.Builder builder, ReactiveOAuth2AuthorizedClientManager clients) {
        return builder.filter(new ServerOAuth2AuthorizedClientExchangeFilterFunction(clients)).build();
    }

    /** For the user. */
    static Mono<String> invoices(WebClient downstream, String customerId) {
        return downstream.get().uri("https://billing.example.com/customers/{id}/invoices", customerId)
                .attributes(clientRegistrationId("billing"))
                .retrieve()
                .bodyToMono(String.class);
    }

    /** For the application. */
    static Mono<Void> send(WebClient downstream, ReactiveOAuth2AuthorizedClientManager clients, String report) {
        OAuth2AuthorizeRequest request = OAuth2AuthorizeRequest.withClientRegistrationId("reporting")
                .principal(UsernamePasswordAuthenticationToken.authenticated("orders-service", null, Collections.emptyList()))
                .build();
        return clients.authorize(request).flatMap(client -> downstream.post().uri("https://reporting.example.com/reports")
                .bodyValue(report)
                .attributes(oauth2AuthorizedClient(client))
                .retrieve()
                .bodyToMono(Void.class));
    }
}
```

## HTTP interfaces

### Spring Boot 4

`@ClientRegistrationId` on the interface or a method says which registration to use. Spring Boot does not register the
configurer that reads it: **declare the bean, or the calls go out without a token.**

```java
// security: 7.0
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.annotation.ClientRegistrationId;
import org.springframework.security.oauth2.client.web.client.support.OAuth2RestClientHttpServiceGroupConfigurer;
import org.springframework.web.service.annotation.GetExchange;
import org.springframework.web.service.annotation.HttpExchange;
import org.springframework.web.service.registry.ImportHttpServices;

@ClientRegistrationId("billing")
@HttpExchange("/customers")
interface BillingApi {
    @GetExchange("/{id}/invoices")
    String invoices(String id);
}

/** spring.http.serviceclient.billing.base-url sets the URL of the group. */
@Configuration
@ImportHttpServices(group = "billing", types = BillingApi.class)
class BillingApiConfiguration {

    @Bean
    OAuth2RestClientHttpServiceGroupConfigurer oauth2HttpServiceGroups(OAuth2AuthorizedClientManager clients) {
        return OAuth2RestClientHttpServiceGroupConfigurer.from(clients);
    }
}
```

The configurer acts on all groups of its client type. With `WebClient`, give the group
`clientType = HttpServiceGroup.ClientType.WEB_CLIENT` and declare `OAuth2WebClientHttpServiceGroupConfigurer.from(...)`
with the `OAuth2AuthorizedClientManager` in Spring MVC or the `ReactiveOAuth2AuthorizedClientManager` in WebFlux. Without
`clientType`, a group is built on `RestClient`, also in WebFlux.

### Spring Boot 3

One client for each registration, with the registration fixed in the interceptor:

```java
// security: 6.4
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.web.client.OAuth2ClientHttpRequestInterceptor;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.support.RestClientAdapter;
import org.springframework.web.service.annotation.GetExchange;
import org.springframework.web.service.annotation.HttpExchange;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;

@HttpExchange("/customers")
interface InvoiceApi {
    @GetExchange("/{id}/invoices")
    String invoices(String id);
}

@Configuration
class InvoiceApiConfiguration {

    @Bean
    InvoiceApi invoiceApi(RestClient.Builder builder, OAuth2AuthorizedClientManager clients) {
        OAuth2ClientHttpRequestInterceptor interceptor = new OAuth2ClientHttpRequestInterceptor(clients);
        interceptor.setClientRegistrationIdResolver(request -> "billing");
        RestClient client = builder.baseUrl("https://billing.example.com").requestInterceptor(interceptor).build();
        return HttpServiceProxyFactory.builderFor(RestClientAdapter.create(client)).build().createClient(InvoiceApi.class);
    }
}
```

## Token relay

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

## Traps

| Trap | What happens | Do instead | Tested on |
|---|---|---|---|
| A fixed principal given as a name: `principal("orders-service")`, or `OAuth2AuthorizeRequest...principal("orders-service")` in WebFlux | The principal is not authenticated, so the token goes into the HTTP session. A resource server has none: **every request gets a new token and creates a session** | An authenticated `Authentication`, as `APPLICATION` above | Boot 3.5, Boot 4.2 |
| Client credentials without a fixed principal | One token for each user: 3 users, 3 token requests | A fixed authenticated principal | Boot 3.5, Boot 4.2 |
| Token exchange: the same user with a new token | The stored exchanged token is used until it expires. Stored under the registration and the principal name (`sub`) | Principal names that are unique and never change, see `oauth2.md` | Boot 3.5, Boot 4.2 |
| An access token that lives 60 seconds or less | The client renews tokens 60 seconds before they expire, so it asks for a new one on every call: 3 calls, 3 token requests | Tokens that live longer, or a smaller `setClockSkew` on the provider | Boot 3.5, Boot 4.2 |
| The first calls arrive in parallel | Nothing locks the token request: 8 parallel calls, 8 token requests | Allow for it at the identity provider, or get the token once at startup | Boot 3.5, Boot 4.2 |
| The service answers 401 `invalid_token` | The stored token is sent again on the next call | `setAuthorizationFailureHandler(OAuth2ClientHttpRequestInterceptor.authorizationFailureHandler(repository))`: the next call gets a new token | Boot 3.5, Boot 4.2 |
| The call runs on another thread: `CompletableFuture`, `@Async`, `subscribeOn` of a `WebClient` in Spring MVC | `IllegalArgumentException: servletRequest cannot be null`, also with the user copied to the thread | `AuthorizedClientServiceOAuth2AuthorizedClientManager`, see "Another thread" | Boot 3.5, Boot 4.2 |
| Token exchange after `oauth2Login` | The `OidcUser` is no token: no exchange, the call goes out without a token and gets 401, no error before | `setSubjectTokenResolver` | Boot 3.5, Boot 4.2 |
| Token exchange at Spring Authorization Server with `audience=billing` | The new token has `aud` = the client id, not billing: billing answers 401 | A token customizer at the authorization server, see "Authorization server" in `oauth2.md` | Boot 3.5, Boot 4.2 |
| `@ClientRegistrationId` without an `OAuth2RestClientHttpServiceGroupConfigurer` bean | No token, 401, for `RestClient` and `WebClient` groups | Declare the configurer bean | Boot 4.2 |
| `@ImportHttpServices` in WebFlux without `clientType = WEB_CLIENT` | The group uses `RestClient` and blocks a Reactor thread: 500, `block()/blockFirst()/blockLast() are blocking` | `clientType = HttpServiceGroup.ClientType.WEB_CLIENT` | Boot 4.2 |
