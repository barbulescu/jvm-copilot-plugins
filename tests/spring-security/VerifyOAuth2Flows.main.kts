#!/usr/bin/env kotlin
/*
 * Checks oauth2-calls.md and oauth2-testing.md of the spring-security plugin. Run from the repository root with JDK 25:
 * kotlin tests/spring-security/VerifyOAuth2Flows.main.kts
 *
 * It builds one Maven project for Spring Boot 3.5 and one for 4.2. Its test starts, in one JVM, a real Spring
 * Authorization Server, a resource server for billing and reports, and the orders service twice in Spring MVC and once in
 * WebFlux. Users log in with a form and get their tokens with the authorization code grant and PKCE. The orders service
 * then calls billing and reports with client credentials, token exchange and token relay, from RestClient, WebClient and
 * HTTP interfaces, while the authorization server records every token request. The test classes of oauth2-testing.md
 * (the blocks that start with "// oauth2-test:") are built and run as they are, with more probes of the decoder of Spring
 * Boot. Each row of the tables "Traps" and "Give the test key to the application" must have been probed, and its last
 * cell must list where. It needs no Docker. Everything is cached in $TMPDIR/verify-spring-security, with its own local
 * Maven repository.
 */

import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

val references: Path = Path.of("plugins/spring-security/skills/spring-security-code/references")
val callsPage: Path = references.resolve("oauth2-calls.md")
val testingPage: Path = references.resolve("oauth2-testing.md")
val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-spring-security")
val repository: Path = cache.resolve("repository")
val problems = mutableListOf<String>()
var checks = 0
var work: Path = Path.of("")

// The versions that the pages name. For a new version, change them here and in the pages.
val boots = mapOf("3.5" to "3.5.16", "4.2" to "4.2.1")
val mavenVersion = "3.9.16"

// ---------------------------------------------------------------- the probe project

/** The main classes of both lines, below src/main/java/com/acme/probe. */
val commonMain = mapOf(
    "Recorder.java" to $$"""
package com.acme.probe;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** What the authorization server was asked for, shared by all contexts of the JVM. */
public final class Recorder {
    public record TokenRequest(String grantType, String clientId, String scope, String audience, String subjectTokenType, boolean actorToken, String thread) {
    }

    public static final List<TokenRequest> TOKEN_REQUESTS = new CopyOnWriteArrayList<>();

    private Recorder() {
    }

    public static long count(String grantType) {
        return TOKEN_REQUESTS.stream().filter(r -> grantType.equals(r.grantType())).count();
    }
}
""",
    "auth/AuthServer.java" to $$"""
package com.acme.probe.auth;

import com.acme.probe.Recorder;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.server.authorization.OAuth2TokenType;
import org.springframework.security.oauth2.server.authorization.client.InMemoryRegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.settings.ClientSettings;
import org.springframework.security.oauth2.server.authorization.settings.TokenSettings;
import org.springframework.security.oauth2.server.authorization.token.JwtEncodingContext;
import org.springframework.security.oauth2.server.authorization.token.OAuth2TokenCustomizer;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * A real Spring Authorization Server: the security chains and the signing key come from Spring Boot. Users log in with
 * a form, "web" gets their tokens with the authorization code grant and PKCE, "orders-service" exchanges them.
 */
@Configuration
@EnableAutoConfiguration
public class AuthServer {
    /** The secret of each service client is its id and "-secret": Spring Authorization Server refuses two clients with the same secret. */
    public static String secret(String clientId) {
        return clientId + "-secret";
    }

    @Bean
    InMemoryUserDetailsManager users() {
        InMemoryUserDetailsManager users = new InMemoryUserDetailsManager();
        for (String name : List.of("alice", "bob", "carol", "dave", "erin", "frank", "grace", "heidi")) {
            users.createUser(User.withUsername(name).password("{noop}secret").roles("USER").build());
        }
        return users;
    }

    @Bean
    RegisteredClientRepository clients() {
        RegisteredClient web = RegisteredClient.withId(UUID.randomUUID().toString())
                .clientId("web")
                .clientAuthenticationMethod(ClientAuthenticationMethod.NONE)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri("http://127.0.0.1:1/callback")
                .scope("orders.read")
                .clientSettings(ClientSettings.builder().requireProofKey(true).requireAuthorizationConsent(false).build())
                .build();
        RegisteredClient orders = service("orders-service", Duration.ofMinutes(5));
        RegisteredClient shortLived = service("orders-short", Duration.ofSeconds(30));
        return new InMemoryRegisteredClientRepository(web, orders, shortLived);
    }

    private static RegisteredClient service(String id, Duration timeToLive) {
        return RegisteredClient.withId(UUID.randomUUID().toString())
                .clientId(id)
                .clientSecret("{noop}" + secret(id))
                .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
                .authorizationGrantType(AuthorizationGrantType.CLIENT_CREDENTIALS)
                .authorizationGrantType(new AuthorizationGrantType("urn:ietf:params:oauth:grant-type:token-exchange"))
                .scope("billing.read")
                .scope("reports.write")
                .scope("profile")
                .tokenSettings(TokenSettings.builder().accessTokenTimeToLive(timeToLive).build())
                .build();
    }

    /**
     * Spring Authorization Server sets aud to the client id. User tokens get "orders", other tokens the part before the
     * dot of each scope, such as "billing" for billing.read. A scope without a dot, such as profile, adds nothing.
     */
    @Bean
    OAuth2TokenCustomizer<JwtEncodingContext> audiences() {
        return context -> {
            if (!OAuth2TokenType.ACCESS_TOKEN.equals(context.getTokenType())) {
                return;
            }
            if (AuthorizationGrantType.AUTHORIZATION_CODE.equals(context.getAuthorizationGrantType())) {
                context.getClaims().audience(List.of("orders"));
                return;
            }
            List<String> audiences = context.getAuthorizedScopes().stream()
                    .filter(scope -> scope.contains("."))
                    .map(scope -> scope.substring(0, scope.indexOf('.')))
                    .distinct()
                    .toList();
            if (!audiences.isEmpty()) {
                context.getClaims().audience(audiences);
            }
        };
    }

    /** Records each token request before Spring Security sees it. */
    @Bean
    FilterRegistrationBean<OncePerRequestFilter> recorder() {
        OncePerRequestFilter filter = new OncePerRequestFilter() {
            @Override
            protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                    throws ServletException, IOException {
                if ("POST".equals(request.getMethod()) && request.getRequestURI().endsWith("/oauth2/token")) {
                    Recorder.TOKEN_REQUESTS.add(new Recorder.TokenRequest(
                            request.getParameter("grant_type"), clientId(request), request.getParameter("scope"),
                            request.getParameter("audience"), request.getParameter("subject_token_type"),
                            request.getParameter("actor_token") != null, Thread.currentThread().getName()));
                }
                chain.doFilter(request, response);
            }
        };
        FilterRegistrationBean<OncePerRequestFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return registration;
    }

    static String clientId(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        if (header != null && header.startsWith("Basic ")) {
            String decoded = new String(Base64.getDecoder().decode(header.substring(6)), StandardCharsets.UTF_8);
            return decoded.substring(0, decoded.indexOf(':'));
        }
        return request.getParameter("client_id");
    }
}
""",
    "downstream/Downstream.java" to $$"""
package com.acme.probe.downstream;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** The billing and reports services: a resource server that accepts the audiences billing and reports. */
@Configuration
@EnableAutoConfiguration
@Import(Downstream.Api.class)
public class Downstream {

    @Bean
    SecurityFilterChain api(HttpSecurity http) throws Exception {
        return http
                .authorizeHttpRequests(requests -> requests
                        .requestMatchers("/billing/**").hasAuthority("SCOPE_billing.read")
                        .requestMatchers("/reports/**").hasAuthority("SCOPE_reports.write")
                        .anyRequest().authenticated())
                .oauth2ResourceServer(server -> server.jwt(Customizer.withDefaults()))
                .build();
    }

    @RestController
    static class Api {

        /** Describes the token that arrived. */
        @GetMapping({"/billing/whoami", "/reports/whoami"})
        String whoami(@AuthenticationPrincipal Jwt jwt) throws Exception {
            Object act = jwt.getClaims().get("act");
            String actor = act instanceof Map<?, ?> map ? String.valueOf(map.get("sub")) : "-";
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(jwt.getTokenValue().getBytes(StandardCharsets.UTF_8))).substring(0, 12);
            return "sub=" + jwt.getSubject() + ";aud=" + String.join(",", jwt.getAudience()) + ";scope="
                    + jwt.getClaimAsString("scope") + ";act=" + actor + ";token=" + hash;
        }

        /** Answers as a service does that no longer accepts the token. */
        @GetMapping("/billing/reject")
        ResponseEntity<String> reject() {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .header("WWW-Authenticate", "Bearer error=\"invalid_token\", error_description=\"revoked\"")
                    .body("revoked");
        }
    }
}
""",
    "keys/KeysApplication.java" to $$"""
package com.acme.probe.keys;

import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** A resource server as in production: issuer-uri and audiences in application.properties, no own JwtDecoder. */
@SpringBootConfiguration
@EnableAutoConfiguration
@Import(KeysApplication.Api.class)
public class KeysApplication {

    @Bean
    SecurityFilterChain api(HttpSecurity http) throws Exception {
        return http
                .authorizeHttpRequests(requests -> requests.requestMatchers("/orders/**").hasAuthority("SCOPE_orders.read").anyRequest().authenticated())
                .oauth2ResourceServer(server -> server.jwt(Customizer.withDefaults()))
                .build();
    }

    @RestController
    static class Api {
        @GetMapping("/orders")
        String orders(@AuthenticationPrincipal Jwt jwt) {
            return "orders of " + jwt.getSubject();
        }
    }
}
""",
    "orders/Orders.java" to $$"""
package com.acme.probe.orders;

import static org.springframework.security.oauth2.client.web.client.RequestAttributeClientRegistrationIdResolver.clientRegistrationId;
import static org.springframework.security.oauth2.client.web.client.RequestAttributePrincipalResolver.principal;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.concurrent.DelegatingSecurityContextExecutorService;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.oauth2.client.AuthorizedClientServiceOAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientProvider;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientProviderBuilder;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientService;
import org.springframework.security.oauth2.client.TokenExchangeOAuth2AuthorizedClientProvider;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.client.endpoint.RestClientTokenExchangeTokenResponseClient;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.client.web.client.OAuth2ClientHttpRequestInterceptor;
import org.springframework.security.oauth2.client.web.client.RequestAttributePrincipalResolver;
import org.springframework.security.oauth2.client.web.reactive.function.client.ServletOAuth2AuthorizedClientExchangeFilterFunction;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;

/** The orders service, Spring MVC: a resource server for users that calls billing and reports. */
@Configuration
@EnableAutoConfiguration
@Import({Orders.Probes.class, HttpInterfaces.class})
public class Orders {

    @Bean
    SecurityFilterChain api(HttpSecurity http) throws Exception {
        return http
                .authorizeHttpRequests(requests -> requests.anyRequest().authenticated())
                .oauth2ResourceServer(server -> server.jwt(Customizer.withDefaults()))
                .build();
    }

    /** Spring Security adds this provider to its OAuth2AuthorizedClientManager. */
    @Bean
    OAuth2AuthorizedClientProvider tokenExchange() {
        RestClientTokenExchangeTokenResponseClient tokens = new RestClientTokenExchangeTokenResponseClient();
        tokens.addParametersConverter(request -> {
            MultiValueMap<String, String> parameters = new LinkedMultiValueMap<>();
            parameters.add("audience", "billing");
            return parameters;
        });
        TokenExchangeOAuth2AuthorizedClientProvider provider = new TokenExchangeOAuth2AuthorizedClientProvider();
        provider.setAccessTokenResponseClient(tokens);
        return provider;
    }

    @RestController
    static class Probes {
        private final RestClient user;
        private final RestClient application;
        private final RestClient withFailureHandler;
        private final RestClient service;
        private final RestClient relay;
        private final RestClient exchangeService;
        private final WebClient webClient;
        private final OAuth2AuthorizedClientService authorizedClients;
        private final ExecutorService executor = Executors.newFixedThreadPool(2);

        Probes(RestClient.Builder builder, WebClient.Builder webClients, OAuth2AuthorizedClientManager clients,
                OAuth2AuthorizedClientRepository repository, ClientRegistrationRepository registrations,
                OAuth2AuthorizedClientService authorizedClients, OAuth2AuthorizedClientProvider tokenExchange,
                @Value("${downstream.url}") String downstream) {
            this.authorizedClients = authorizedClients;
            this.user = builder.clone().baseUrl(downstream)
                    .requestInterceptor(new OAuth2ClientHttpRequestInterceptor(clients)).build();

            OAuth2ClientHttpRequestInterceptor fixed = new OAuth2ClientHttpRequestInterceptor(clients);
            fixed.setPrincipalResolver(new RequestAttributePrincipalResolver());
            this.application = builder.clone().baseUrl(downstream).requestInterceptor(fixed).build();

            OAuth2ClientHttpRequestInterceptor failing = new OAuth2ClientHttpRequestInterceptor(clients);
            failing.setAuthorizationFailureHandler(OAuth2ClientHttpRequestInterceptor.authorizationFailureHandler(repository));
            this.withFailureHandler = builder.clone().baseUrl(downstream).requestInterceptor(failing).build();

            AuthorizedClientServiceOAuth2AuthorizedClientManager manager =
                    new AuthorizedClientServiceOAuth2AuthorizedClientManager(registrations, authorizedClients);
            manager.setAuthorizedClientProvider(OAuth2AuthorizedClientProviderBuilder.builder().clientCredentials().build());
            OAuth2ClientHttpRequestInterceptor serviceInterceptor = new OAuth2ClientHttpRequestInterceptor(manager);
            serviceInterceptor.setPrincipalResolver(new RequestAttributePrincipalResolver());
            this.service = builder.clone().baseUrl(downstream).requestInterceptor(serviceInterceptor).build();

            AuthorizedClientServiceOAuth2AuthorizedClientManager exchangeManager =
                    new AuthorizedClientServiceOAuth2AuthorizedClientManager(registrations, authorizedClients);
            exchangeManager.setAuthorizedClientProvider(OAuth2AuthorizedClientProviderBuilder.builder()
                    .provider(tokenExchange).clientCredentials().build());
            this.exchangeService = builder.clone().baseUrl(downstream)
                    .requestInterceptor(new OAuth2ClientHttpRequestInterceptor(exchangeManager)).build();

            this.relay = builder.clone().baseUrl(downstream).requestInterceptor((request, body, execution) -> {
                Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
                if (authentication instanceof JwtAuthenticationToken jwt) {
                    request.getHeaders().setBearerAuth(jwt.getToken().getTokenValue());
                }
                return execution.execute(request, body);
            }).build();

            this.webClient = webClients.clone().baseUrl(downstream)
                    .filter(new ServletOAuth2AuthorizedClientExchangeFilterFunction(clients)).build();
        }

        static String call(Supplier<String> call) {
            try {
                return call.get();
            } catch (RestClientResponseException | WebClientResponseException e) {
                int status = e instanceof RestClientResponseException r ? r.getStatusCode().value()
                        : ((WebClientResponseException) e).getStatusCode().value();
                return "status=" + status;
            } catch (RuntimeException e) {
                Throwable cause = e;
                while (cause.getCause() != null && cause.getCause() != cause) {
                    cause = cause.getCause();
                }
                return "error=" + cause.getClass().getSimpleName() + ": " + cause.getMessage();
            }
        }

        String billing(RestClient client, String path) {
            return call(() -> client.get().uri(path).attributes(clientRegistrationId("billing")).retrieve().body(String.class));
        }

        @GetMapping("/rest/billing")
        String restBilling() {
            return billing(user, "/billing/whoami");
        }

        /** A registration whose scope has no audience: the audience parameter alone does not set aud. */
        @GetMapping("/rest/profile")
        String restProfile() {
            String result = call(() -> user.get().uri("/billing/whoami").attributes(clientRegistrationId("profile")).retrieve().body(String.class));
            String name = SecurityContextHolder.getContext().getAuthentication().getName();
            OAuth2AuthorizedClient stored = authorizedClients.loadAuthorizedClient("profile", name);
            try {
                return result + " exchanged-aud=" + (stored == null ? "none"
                        : String.join(",", com.nimbusds.jwt.JWTParser.parse(stored.getAccessToken().getTokenValue()).getJWTClaimsSet().getAudience()));
            } catch (java.text.ParseException e) {
                return result + " exchanged-aud=unparsable";
            }
        }

        @GetMapping("/rest/reports-user")
        String reportsPerUser() {
            return call(() -> user.get().uri("/reports/whoami").attributes(clientRegistrationId("reports")).retrieve().body(String.class));
        }

        @GetMapping("/rest/reports-fixed")
        String reportsFixed() {
            return call(() -> application.get().uri("/reports/whoami")
                    .attributes(clientRegistrationId("reports")).attributes(principal("orders-service"))
                    .retrieve().body(String.class));
        }

        /** An authenticated principal: the token is stored under its name. */
        static final Authentication APPLICATION = UsernamePasswordAuthenticationToken.authenticated("orders-service", null, List.of());

        @GetMapping("/rest/reports-fixed-authenticated")
        String reportsFixedAuthenticated() {
            return call(() -> application.get().uri("/reports/whoami")
                    .attributes(clientRegistrationId("reports")).attributes(principal(APPLICATION))
                    .retrieve().body(String.class));
        }

        @GetMapping("/rest/parallel")
        String parallel() {
            return call(() -> application.get().uri("/reports/whoami")
                    .attributes(clientRegistrationId("parallel")).attributes(principal(APPLICATION))
                    .retrieve().body(String.class));
        }

        @GetMapping("/rest/short")
        String shortLived() {
            StringBuilder result = new StringBuilder();
            for (int i = 0; i < 3; i++) {
                result.append(call(() -> application.get().uri("/reports/whoami")
                        .attributes(clientRegistrationId("short")).attributes(principal("orders-service"))
                        .retrieve().body(String.class))).append('\n');
            }
            return result.toString();
        }

        /** The default manager on another thread: no HTTP request there. */
        @GetMapping("/rest/async")
        String async() {
            return CompletableFuture.supplyAsync(this::reportsFixed, executor).join();
        }

        /** With the user copied to the other thread. */
        @GetMapping("/rest/async-user")
        String asyncUser() {
            return CompletableFuture.supplyAsync(this::restBilling, new DelegatingSecurityContextExecutorService(executor)).join();
        }

        /** Token exchange with AuthorizedClientServiceOAuth2AuthorizedClientManager, on another thread with the user copied. */
        @GetMapping("/rest/async-user-service")
        String asyncUserService() {
            return CompletableFuture.supplyAsync(() -> billing(exchangeService, "/billing/whoami"),
                    new DelegatingSecurityContextExecutorService(executor)).join();
        }

        /** AuthorizedClientServiceOAuth2AuthorizedClientManager on another thread. */
        @GetMapping("/rest/async-service")
        String asyncService() {
            return CompletableFuture.supplyAsync(() -> call(() -> service.get().uri("/reports/whoami")
                    .attributes(clientRegistrationId("reports")).attributes(principal("orders-service"))
                    .retrieve().body(String.class)), executor).join();
        }

        /** billing answers 401 invalid_token once, then the same client calls again. */
        @GetMapping("/rest/reject")
        String reject() {
            return billing(user, "/billing/whoami") + "\n" + billing(user, "/billing/reject") + "\n" + billing(user, "/billing/whoami");
        }

        @GetMapping("/rest/reject-handler")
        String rejectHandler() {
            return billing(withFailureHandler, "/billing/whoami") + "\n" + billing(withFailureHandler, "/billing/reject") + "\n"
                    + billing(withFailureHandler, "/billing/whoami");
        }

        /** As after oauth2Login: the principal is an OidcUser, which is no token. */
        @GetMapping("/rest/oidc")
        String oidc() {
            OidcIdToken idToken = OidcIdToken.withTokenValue("id-token").subject("oidc-frank")
                    .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60)).build();
            DefaultOidcUser oidcUser = new DefaultOidcUser(AuthorityUtils.createAuthorityList("OIDC_USER"), idToken);
            OAuth2AuthenticationToken login = new OAuth2AuthenticationToken(oidcUser, oidcUser.getAuthorities(), "idp");
            var before = SecurityContextHolder.getContext();
            SecurityContextHolder.setContext(new SecurityContextImpl(login));
            try {
                return billing(user, "/billing/whoami");
            } finally {
                SecurityContextHolder.setContext(before);
            }
        }

        @GetMapping("/rest/relay")
        String relay() {
            return call(() -> relay.get().uri("/billing/whoami").retrieve().body(String.class));
        }

        @GetMapping("/webclient/billing")
        String webClientBilling() {
            return call(() -> webClient.get().uri("/billing/whoami")
                    .attributes(ServletOAuth2AuthorizedClientExchangeFilterFunction.clientRegistrationId("billing"))
                    .retrieve().bodyToMono(String.class).block());
        }

        @GetMapping("/webclient/reports-user")
        String webClientReports() {
            return call(() -> webClient.get().uri("/reports/whoami")
                    .attributes(ServletOAuth2AuthorizedClientExchangeFilterFunction.clientRegistrationId("reports"))
                    .retrieve().bodyToMono(String.class).block());
        }

        /** Subscribed on another thread. */
        @GetMapping("/webclient/billing-elastic")
        String webClientElastic() {
            return call(() -> webClient.get().uri("/billing/whoami")
                    .attributes(ServletOAuth2AuthorizedClientExchangeFilterFunction.clientRegistrationId("billing"))
                    .retrieve().bodyToMono(String.class)
                    .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic()).block());
        }
    }
}
""",
    "reactive/ReactiveOrders.java" to $$"""
package com.acme.probe.reactive;

import static org.springframework.security.oauth2.client.web.reactive.function.client.ServerOAuth2AuthorizedClientExchangeFilterFunction.clientRegistrationId;
import static org.springframework.security.oauth2.client.web.reactive.function.client.ServerOAuth2AuthorizedClientExchangeFilterFunction.oauth2AuthorizedClient;

import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.oauth2.client.OAuth2AuthorizeRequest;
import org.springframework.security.oauth2.client.ReactiveOAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.ReactiveOAuth2AuthorizedClientProvider;
import org.springframework.security.oauth2.client.TokenExchangeReactiveOAuth2AuthorizedClientProvider;
import org.springframework.security.oauth2.client.endpoint.WebClientReactiveTokenExchangeTokenResponseClient;
import org.springframework.security.oauth2.client.web.reactive.function.client.ServerOAuth2AuthorizedClientExchangeFilterFunction;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Mono;

/** The orders service, WebFlux. */
@Configuration
@EnableAutoConfiguration
@Import({ReactiveOrders.Probes.class, ReactiveExtras.class})
public class ReactiveOrders {

    @Bean
    SecurityWebFilterChain api(ServerHttpSecurity http) {
        return http
                .authorizeExchange(exchanges -> exchanges.anyExchange().authenticated())
                .oauth2ResourceServer(server -> server.jwt(Customizer.withDefaults()))
                .build();
    }

    @Bean
    ReactiveOAuth2AuthorizedClientProvider tokenExchange() {
        WebClientReactiveTokenExchangeTokenResponseClient tokens = new WebClientReactiveTokenExchangeTokenResponseClient();
        tokens.addParametersConverter(request -> {
            MultiValueMap<String, String> parameters = new LinkedMultiValueMap<>();
            parameters.add("audience", "billing");
            return parameters;
        });
        TokenExchangeReactiveOAuth2AuthorizedClientProvider provider = new TokenExchangeReactiveOAuth2AuthorizedClientProvider();
        provider.setAccessTokenResponseClient(tokens);
        return provider;
    }

    static Mono<String> call(Mono<String> call) {
        return call.onErrorResume(WebClientResponseException.class, e -> Mono.just("status=" + e.getStatusCode().value()))
                .onErrorResume(e -> Mono.just("error=" + e.getClass().getSimpleName() + ": " + e.getMessage()));
    }

    @RestController
    static class Probes {
        private final WebClient client;
        private final ReactiveOAuth2AuthorizedClientManager clients;

        Probes(WebClient.Builder builder, ReactiveOAuth2AuthorizedClientManager clients, @Value("${downstream.url}") String url) {
            this.clients = clients;
            this.client = builder.clone().baseUrl(url).filter(new ServerOAuth2AuthorizedClientExchangeFilterFunction(clients)).build();
        }

        @GetMapping("/webclient/billing")
        Mono<String> billing() {
            return call(client.get().uri("/billing/whoami").attributes(clientRegistrationId("billing")).retrieve().bodyToMono(String.class));
        }

        @GetMapping("/webclient/reports-user")
        Mono<String> reportsPerUser() {
            return call(client.get().uri("/reports/whoami").attributes(clientRegistrationId("reports")).retrieve().bodyToMono(String.class));
        }

        /** Before 7.1: authorize with a fixed principal, then pass the client. */
        @GetMapping("/webclient/reports-authorized")
        Mono<String> reportsAuthorized() {
            OAuth2AuthorizeRequest request = OAuth2AuthorizeRequest.withClientRegistrationId("reports").principal("orders-service").build();
            return call(clients.authorize(request).flatMap(authorized -> client.get().uri("/reports/whoami")
                    .attributes(oauth2AuthorizedClient(authorized)).retrieve().bodyToMono(String.class)));
        }

        /** The same with an authenticated principal. */
        @GetMapping("/webclient/reports-authorized-authenticated")
        Mono<String> reportsAuthorizedAuthenticated() {
            OAuth2AuthorizeRequest request = OAuth2AuthorizeRequest.withClientRegistrationId("reports")
                    .principal(UsernamePasswordAuthenticationToken.authenticated("orders-service", null, List.of())).build();
            return call(clients.authorize(request).flatMap(authorized -> client.get().uri("/reports/whoami")
                    .attributes(oauth2AuthorizedClient(authorized)).retrieve().bodyToMono(String.class)));
        }
    }
}
""",
)

/** HTTP interfaces and the WebFlux extras of Spring Boot 3.5. */
val boot35Main = mapOf(
    "orders/HttpInterfaces.java" to $$"""
package com.acme.probe.orders;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.web.client.OAuth2ClientHttpRequestInterceptor;
import org.springframework.security.oauth2.client.web.reactive.function.client.ServletOAuth2AuthorizedClientExchangeFilterFunction;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.support.RestClientAdapter;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.support.WebClientAdapter;
import org.springframework.web.service.annotation.GetExchange;
import org.springframework.web.service.annotation.HttpExchange;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;

/** HTTP interfaces on Spring Boot 3.5: one client for each registration. */
@Configuration
@Import(HttpInterfaces.Probes.class)
public class HttpInterfaces {

    @HttpExchange("/billing")
    public interface BillingApi {
        @GetExchange("/whoami")
        String whoami();
    }

    @Bean
    BillingApi billingApi(RestClient.Builder builder, OAuth2AuthorizedClientManager clients, @Value("${downstream.url}") String url) {
        OAuth2ClientHttpRequestInterceptor interceptor = new OAuth2ClientHttpRequestInterceptor(clients);
        interceptor.setClientRegistrationIdResolver(request -> "billing");
        RestClient client = builder.clone().baseUrl(url).requestInterceptor(interceptor).build();
        return HttpServiceProxyFactory.builderFor(RestClientAdapter.create(client)).build().createClient(BillingApi.class);
    }

    @HttpExchange("/billing")
    public interface BillingWebApi {
        @GetExchange("/whoami")
        String whoami();
    }

    @Bean
    BillingWebApi billingWebApi(WebClient.Builder builder, OAuth2AuthorizedClientManager clients, @Value("${downstream.url}") String url) {
        ServletOAuth2AuthorizedClientExchangeFilterFunction oauth2 = new ServletOAuth2AuthorizedClientExchangeFilterFunction(clients);
        oauth2.setDefaultClientRegistrationId("billing");
        WebClient client = builder.clone().baseUrl(url).filter(oauth2).build();
        return HttpServiceProxyFactory.builderFor(WebClientAdapter.create(client)).build().createClient(BillingWebApi.class);
    }

    @RestController
    static class Probes {
        private final BillingApi billing;
        private final BillingWebApi billingWeb;

        Probes(BillingApi billing, BillingWebApi billingWeb) {
            this.billing = billing;
            this.billingWeb = billingWeb;
        }

        @GetMapping("/interface/billing")
        String billing() {
            return Orders.Probes.call(billing::whoami);
        }

        @GetMapping("/interface/billing-webclient")
        String billingWeb() {
            return Orders.Probes.call(billingWeb::whoami);
        }
    }
}
""",
    "reactive/ReactiveExtras.java" to $$"""
package com.acme.probe.reactive;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.security.oauth2.client.ReactiveOAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.web.reactive.function.client.ServerOAuth2AuthorizedClientExchangeFilterFunction;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.support.WebClientAdapter;
import org.springframework.web.service.annotation.GetExchange;
import org.springframework.web.service.annotation.HttpExchange;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;
import reactor.core.publisher.Mono;

@Configuration
@Import(ReactiveExtras.Probes.class)
public class ReactiveExtras {

    @HttpExchange("/billing")
    public interface BillingApi {
        @GetExchange("/whoami")
        Mono<String> whoami();
    }

    @Bean
    BillingApi reactiveBillingApi(WebClient.Builder builder, ReactiveOAuth2AuthorizedClientManager clients, @Value("${downstream.url}") String url) {
        ServerOAuth2AuthorizedClientExchangeFilterFunction oauth2 = new ServerOAuth2AuthorizedClientExchangeFilterFunction(clients);
        oauth2.setDefaultClientRegistrationId("billing");
        WebClient client = builder.clone().baseUrl(url).filter(oauth2).build();
        return HttpServiceProxyFactory.builderFor(WebClientAdapter.create(client)).build().createClient(BillingApi.class);
    }

    @RestController
    static class Probes {
        private final BillingApi billing;

        Probes(BillingApi billing) {
            this.billing = billing;
        }

        @GetMapping("/interface/billing")
        Mono<String> billing() {
            return ReactiveOrders.call(billing.whoami());
        }
    }
}
""",
)

/** HTTP interfaces with groups, @ClientRegistrationId and setPrincipalResolver of Spring Boot 4.2. */
val boot42Main = mapOf(
    "orders/HttpInterfaces.java" to $$"""
package com.acme.probe.orders;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.annotation.ClientRegistrationId;
import org.springframework.security.oauth2.client.web.client.support.OAuth2RestClientHttpServiceGroupConfigurer;
import org.springframework.security.oauth2.client.web.reactive.function.client.support.OAuth2WebClientHttpServiceGroupConfigurer;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.service.annotation.GetExchange;
import org.springframework.web.service.annotation.HttpExchange;
import org.springframework.web.service.registry.HttpServiceGroup;
import org.springframework.web.service.registry.ImportHttpServices;

/** HTTP interfaces on Spring Boot 4.2: groups, and @ClientRegistrationId on the interface. */
@Configuration
@Import(HttpInterfaces.Probes.class)
@ImportHttpServices(group = "billing", types = HttpInterfaces.BillingApi.class)
@ImportHttpServices(group = "billing-web", types = HttpInterfaces.BillingWebApi.class, clientType = HttpServiceGroup.ClientType.WEB_CLIENT)
public class HttpInterfaces {

    @ClientRegistrationId("billing")
    @HttpExchange("/billing")
    public interface BillingApi {
        @GetExchange("/whoami")
        String whoami();
    }

    @ClientRegistrationId("billing")
    @HttpExchange("/billing")
    public interface BillingWebApi {
        @GetExchange("/whoami")
        String whoami();
    }

    @Bean
    @ConditionalOnProperty(name = "probe.groups-oauth2", havingValue = "true", matchIfMissing = true)
    OAuth2RestClientHttpServiceGroupConfigurer oauth2RestGroups(OAuth2AuthorizedClientManager clients) {
        return OAuth2RestClientHttpServiceGroupConfigurer.from(clients);
    }

    @Bean
    @ConditionalOnProperty(name = "probe.groups-oauth2", havingValue = "true", matchIfMissing = true)
    OAuth2WebClientHttpServiceGroupConfigurer oauth2WebGroups(OAuth2AuthorizedClientManager clients) {
        return OAuth2WebClientHttpServiceGroupConfigurer.from(clients);
    }

    @RestController
    static class Probes {
        private final BillingApi billing;
        private final BillingWebApi billingWeb;

        Probes(BillingApi billing, BillingWebApi billingWeb) {
            this.billing = billing;
            this.billingWeb = billingWeb;
        }

        @GetMapping("/interface/billing")
        String billing() {
            return Orders.Probes.call(billing::whoami);
        }

        @GetMapping("/interface/billing-webclient")
        String billingWeb() {
            return Orders.Probes.call(billingWeb::whoami);
        }
    }
}
""",
    "reactive/ReactiveExtras.java" to $$"""
package com.acme.probe.reactive;

import static org.springframework.security.oauth2.client.web.reactive.function.client.ServerOAuth2AuthorizedClientExchangeFilterFunction.clientRegistrationId;

import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.client.ReactiveOAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.annotation.ClientRegistrationId;
import org.springframework.security.oauth2.client.web.reactive.function.client.ServerOAuth2AuthorizedClientExchangeFilterFunction;
import org.springframework.security.oauth2.client.web.reactive.function.client.support.OAuth2WebClientHttpServiceGroupConfigurer;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.service.annotation.GetExchange;
import org.springframework.web.service.annotation.HttpExchange;
import org.springframework.web.service.registry.HttpServiceGroup;
import org.springframework.web.service.registry.ImportHttpServices;
import reactor.core.publisher.Mono;

@Configuration
@Import(ReactiveExtras.Probes.class)
@ImportHttpServices(group = "billing", types = ReactiveExtras.BillingApi.class, clientType = HttpServiceGroup.ClientType.WEB_CLIENT)
@ImportHttpServices(group = "billing-default", types = ReactiveExtras.DefaultClientApi.class)
public class ReactiveExtras {

    @ClientRegistrationId("billing")
    @HttpExchange("/billing")
    public interface BillingApi {
        @GetExchange("/whoami")
        Mono<String> whoami();
    }

    /** The same interface in a group without a client type. */
    @ClientRegistrationId("billing")
    @HttpExchange("/billing")
    public interface DefaultClientApi {
        @GetExchange("/whoami")
        Mono<String> whoami();
    }

    @Bean
    OAuth2WebClientHttpServiceGroupConfigurer oauth2Groups(ReactiveOAuth2AuthorizedClientManager clients) {
        return OAuth2WebClientHttpServiceGroupConfigurer.from(clients);
    }

    @RestController
    static class Probes {
        private final BillingApi billing;
        private final DefaultClientApi defaultClient;
        private final WebClient application;

        Probes(BillingApi billing, DefaultClientApi defaultClient, WebClient.Builder builder, ReactiveOAuth2AuthorizedClientManager clients, @Value("${downstream.url}") String url) {
            this.billing = billing;
            this.defaultClient = defaultClient;
            ServerOAuth2AuthorizedClientExchangeFilterFunction oauth2 = new ServerOAuth2AuthorizedClientExchangeFilterFunction(clients);
            Authentication application = UsernamePasswordAuthenticationToken.authenticated("orders-service", null, List.of());
            oauth2.setPrincipalResolver(request -> Mono.just(application));
            this.application = builder.clone().baseUrl(url).filter(oauth2).build();
        }

        @GetMapping("/interface/billing")
        Mono<String> billing() {
            return ReactiveOrders.call(billing.whoami());
        }

        @GetMapping("/interface/billing-default-client")
        Mono<String> billingDefaultClient() {
            return ReactiveOrders.call(defaultClient.whoami());
        }

        /** From 7.1: a fixed principal for the whole client. */
        @GetMapping("/webclient/reports-fixed")
        Mono<String> reportsFixed() {
            return ReactiveOrders.call(application.get().uri("/reports/whoami").attributes(clientRegistrationId("reports")).retrieve().bodyToMono(String.class));
        }
    }
}
""",
)

/** The production configuration of KeysApplication, which the tests of oauth2-testing.md keep. */
val applicationProperties = $$"""
spring.security.oauth2.resourceserver.jwt.issuer-uri=https://idp.example.com/realms/shop
spring.security.oauth2.resourceserver.jwt.audiences=orders-service
"""

/** Starts the authorization server, billing and the orders services, and prints PROBE lines. */
val flowsTest = $$"""
package com.acme.probe;

import com.acme.probe.auth.AuthServer;
import com.acme.probe.downstream.Downstream;
import com.acme.probe.orders.Orders;
import com.acme.probe.reactive.ReactiveOrders;
import java.net.CookieManager;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

/** Runs each flow against Spring Authorization Server and prints PROBE name: status counts | body. */
class FlowsTest {
    static final List<ConfigurableApplicationContext> contexts = new ArrayList<>();
    final HttpClient http = HttpClient.newHttpClient();

    static ConfigurableApplicationContext start(Class<?> source, WebApplicationType type, Map<String, Object> properties) {
        Map<String, Object> all = new HashMap<>(properties);
        all.put("server.port", "0");
        all.put("spring.config.name", "none");
        all.put("spring.main.banner-mode", "off");
        all.put("logging.level.root", "WARN");
        ConfigurableApplicationContext context = new SpringApplicationBuilder(source).web(type).properties(all).run();
        contexts.add(context);
        return context;
    }

    static String url(ConfigurableApplicationContext context) {
        return "http://localhost:" + context.getEnvironment().getProperty("local.server.port");
    }

    @AfterAll
    static void stop() {
        contexts.forEach(ConfigurableApplicationContext::close);
    }

    String issuer;

    /** The authorization code grant with PKCE, as a browser does it: login form, redirect, code. */
    String userToken(String user) throws Exception {
        HttpClient browser = HttpClient.newBuilder().cookieHandler(new CookieManager()).followRedirects(HttpClient.Redirect.NEVER).build();
        byte[] random = new byte[32];
        new SecureRandom().nextBytes(random);
        String verifier = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        String challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
        String redirect = "http://127.0.0.1:1/callback";
        String authorize = issuer + "/oauth2/authorize?response_type=code&client_id=web&scope=orders.read&state=s1"
                + "&redirect_uri=" + encode(redirect) + "&code_challenge=" + challenge + "&code_challenge_method=S256";
        HttpResponse<String> response = browser.send(get(authorize).header("Accept", "text/html").build(), HttpResponse.BodyHandlers.ofString());
        String location = response.headers().firstValue("Location").orElseThrow(() -> new IllegalStateException("No redirect to the login: " + response.statusCode()));
        HttpResponse<String> login = browser.send(get(absolute(location)).header("Accept", "text/html").build(), HttpResponse.BodyHandlers.ofString());
        Matcher csrf = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").matcher(login.body());
        String form = "username=" + user + "&password=secret" + (csrf.find() ? "&_csrf=" + encode(csrf.group(1)) : "");
        HttpResponse<String> posted = browser.send(HttpRequest.newBuilder(URI.create(issuer + "/login"))
                .header("Content-Type", "application/x-www-form-urlencoded").header("Accept", "text/html")
                .POST(HttpRequest.BodyPublishers.ofString(form)).build(), HttpResponse.BodyHandlers.ofString());
        String next = absolute(posted.headers().firstValue("Location").orElseThrow(() -> new IllegalStateException("Login failed: " + posted.statusCode())));
        for (int i = 0; i < 5 && !next.startsWith(redirect); i++) {
            HttpResponse<String> step = browser.send(get(next).header("Accept", "text/html").build(), HttpResponse.BodyHandlers.ofString());
            next = absolute(step.headers().firstValue("Location").orElseThrow(() -> new IllegalStateException("No code: " + step.statusCode() + " " + step.body())));
        }
        Matcher code = Pattern.compile("[?&]code=([^&]+)").matcher(next);
        if (!code.find()) {
            throw new IllegalStateException("No code in " + next);
        }
        String body = "grant_type=authorization_code&client_id=web&code=" + code.group(1) + "&redirect_uri=" + encode(redirect) + "&code_verifier=" + verifier;
        HttpResponse<String> token = http.send(HttpRequest.newBuilder(URI.create(issuer + "/oauth2/token"))
                .header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
        Matcher accessToken = Pattern.compile("\"access_token\"\\s*:\\s*\"([^\"]+)\"").matcher(token.body());
        if (!accessToken.find()) {
            throw new IllegalStateException("No access token: " + token.body());
        }
        return accessToken.group(1);
    }

    String absolute(String location) {
        return location.startsWith("http") ? location : issuer + location;
    }

    static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    static HttpRequest.Builder get(String url) {
        return HttpRequest.newBuilder(URI.create(url)).GET();
    }

    /** Calls the service with the user's token and prints what the authorization server was asked for meanwhile. */
    void probe(String name, String url, String token) throws Exception {
        int before = Recorder.TOKEN_REQUESTS.size();
        HttpResponse<String> response = http.send(get(url).header("Authorization", "Bearer " + token).build(), HttpResponse.BodyHandlers.ofString());
        print(name, response.statusCode() + " cookie=" + response.headers().firstValue("Set-Cookie").isPresent() + " " + response.body(), before);
    }

    void print(String name, String result, int before) {
        List<Recorder.TokenRequest> requests = Recorder.TOKEN_REQUESTS.subList(before, Recorder.TOKEN_REQUESTS.size());
        long cc = requests.stream().filter(r -> "client_credentials".equals(r.grantType())).count();
        long te = requests.stream().filter(r -> r.grantType() != null && r.grantType().endsWith("token-exchange")).count();
        String audiences = requests.stream().map(r -> String.valueOf(r.audience())).distinct().collect(Collectors.joining(","));
        String types = requests.stream().map(r -> String.valueOf(r.subjectTokenType())).distinct().collect(Collectors.joining(","));
        boolean actor = requests.stream().anyMatch(Recorder.TokenRequest::actorToken);
        System.out.println("PROBE " + name + ": cc=" + cc + " te=" + te + " audience=" + audiences + " subject=" + types
                + " actor=" + actor + " | " + result.replace("\n", " / ").trim());
    }

    @Test
    void flows() throws Exception {
        ConfigurableApplicationContext auth = start(AuthServer.class, WebApplicationType.SERVLET, Map.of());
        issuer = url(auth);
        Map<String, Object> resourceServer = Map.of("spring.security.oauth2.resourceserver.jwt.issuer-uri", issuer);
        Map<String, Object> downstreamProperties = new HashMap<>(resourceServer);
        downstreamProperties.put("spring.security.oauth2.resourceserver.jwt.audiences", "billing,reports");
        String downstream = url(start(Downstream.class, WebApplicationType.SERVLET, downstreamProperties));

        Map<String, Object> client = new LinkedHashMap<>(resourceServer);
        client.put("spring.security.oauth2.resourceserver.jwt.audiences", "orders");
        client.put("downstream.url", downstream);
        client.put("spring.http.serviceclient.billing.base-url", downstream);
        client.put("spring.http.serviceclient.billing-web.base-url", downstream);
        client.put("spring.http.serviceclient.billing-default.base-url", downstream);
        client.put("spring.security.oauth2.client.provider.idp.issuer-uri", issuer);
        registration(client, "billing", "orders-service", "urn:ietf:params:oauth:grant-type:token-exchange", "billing.read");
        registration(client, "profile", "orders-service", "urn:ietf:params:oauth:grant-type:token-exchange", "profile");
        registration(client, "reports", "orders-service", "client_credentials", "reports.write");
        registration(client, "parallel", "orders-service", "client_credentials", "reports.write");
        registration(client, "short", "orders-short", "client_credentials", "reports.write");
        String orders = url(start(Orders.class, WebApplicationType.SERVLET, client));
        Map<String, Object> plain = new HashMap<>(client);
        plain.put("probe.groups-oauth2", "false");
        String ordersPlain = url(start(Orders.class, WebApplicationType.SERVLET, plain));
        String reactive = url(start(ReactiveOrders.class, WebApplicationType.REACTIVE, client));

        Map<String, String> tokens = new LinkedHashMap<>();
        for (String user : List.of("alice", "bob", "carol", "dave", "erin", "frank", "grace", "heidi")) {
            tokens.put(user, userToken(user));
        }
        String alice2 = userToken("alice");
        System.out.println("PROBE user-tokens: " + tokens.size() + " different=" + !alice2.equals(tokens.get("alice")));

        // Parallel calls of eight users while no client credentials token is stored yet.
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch go = new CountDownLatch(1);
        int before = Recorder.TOKEN_REQUESTS.size();
        List<Future<Integer>> results = new ArrayList<>();
        for (String token : tokens.values()) {
            results.add(pool.submit(() -> {
                go.await();
                return http.send(get(orders + "/rest/parallel").header("Authorization", "Bearer " + token).build(), HttpResponse.BodyHandlers.ofString()).statusCode();
            }));
        }
        go.countDown();
        List<Integer> statuses = new ArrayList<>();
        for (Future<Integer> result : results) {
            statuses.add(result.get());
        }
        pool.shutdown();
        print("rest-parallel", statuses.toString(), before);

        probe("rest-billing-alice", orders + "/rest/billing", tokens.get("alice"));
        probe("rest-billing-alice-second-token", orders + "/rest/billing", alice2);
        probe("rest-billing-bob", orders + "/rest/billing", tokens.get("bob"));
        probe("rest-profile-carol", orders + "/rest/profile", tokens.get("carol"));
        probe("rest-reports-user-alice", orders + "/rest/reports-user", tokens.get("alice"));
        probe("rest-reports-user-bob", orders + "/rest/reports-user", tokens.get("bob"));
        probe("rest-reports-user-carol", orders + "/rest/reports-user", tokens.get("carol"));
        probe("rest-reports-fixed-alice", orders + "/rest/reports-fixed", tokens.get("alice"));
        probe("rest-reports-fixed-bob", orders + "/rest/reports-fixed", tokens.get("bob"));
        probe("rest-reports-fixed-alice-again", orders + "/rest/reports-fixed", tokens.get("alice"));
        probe("rest-reports-fixed-authenticated-alice", orders + "/rest/reports-fixed-authenticated", tokens.get("alice"));
        probe("rest-reports-fixed-authenticated-bob", orders + "/rest/reports-fixed-authenticated", tokens.get("bob"));
        probe("rest-short-dave", orders + "/rest/short", tokens.get("dave"));
        probe("rest-async-erin", orders + "/rest/async", tokens.get("erin"));
        probe("rest-async-user-erin", orders + "/rest/async-user", tokens.get("erin"));
        probe("rest-async-user-service-erin", orders + "/rest/async-user-service", tokens.get("erin"));
        probe("rest-async-service-erin", orders + "/rest/async-service", tokens.get("erin"));
        probe("rest-async-service-frank", orders + "/rest/async-service", tokens.get("frank"));
        probe("rest-reject-frank", orders + "/rest/reject", tokens.get("frank"));
        probe("rest-reject-handler-grace", orders + "/rest/reject-handler", tokens.get("grace"));
        probe("rest-oidc", orders + "/rest/oidc", tokens.get("heidi"));
        probe("rest-relay-alice", orders + "/rest/relay", tokens.get("alice"));
        probe("webclient-billing-heidi", orders + "/webclient/billing", tokens.get("heidi"));
        probe("webclient-reports-user-heidi", orders + "/webclient/reports-user", tokens.get("heidi"));
        probe("webclient-billing-elastic-carol", orders + "/webclient/billing-elastic", tokens.get("carol"));
        probe("interface-billing-dave", orders + "/interface/billing", tokens.get("dave"));
        probe("interface-billing-webclient-dave", orders + "/interface/billing-webclient", tokens.get("dave"));
        probe("interface-billing-erin", orders + "/interface/billing", tokens.get("erin"));
        probe("interface-billing-without-configurer-frank", ordersPlain + "/interface/billing", tokens.get("frank"));
        probe("interface-billing-webclient-without-configurer-frank", ordersPlain + "/interface/billing-webclient", tokens.get("frank"));
        probe("reactive-billing-alice", reactive + "/webclient/billing", tokens.get("alice"));
        probe("reactive-billing-alice-second-token", reactive + "/webclient/billing", alice2);
        probe("reactive-reports-user-alice", reactive + "/webclient/reports-user", tokens.get("alice"));
        probe("reactive-reports-user-bob", reactive + "/webclient/reports-user", tokens.get("bob"));
        probe("reactive-reports-authorized-alice", reactive + "/webclient/reports-authorized", tokens.get("alice"));
        probe("reactive-reports-authorized-bob", reactive + "/webclient/reports-authorized", tokens.get("bob"));
        probe("reactive-reports-authorized-authenticated-alice", reactive + "/webclient/reports-authorized-authenticated", tokens.get("alice"));
        probe("reactive-reports-authorized-authenticated-bob", reactive + "/webclient/reports-authorized-authenticated", tokens.get("bob"));
        probe("reactive-reports-fixed-carol", reactive + "/webclient/reports-fixed", tokens.get("carol"));
        probe("reactive-reports-fixed-dave", reactive + "/webclient/reports-fixed", tokens.get("dave"));
        probe("reactive-interface-billing-bob", reactive + "/interface/billing", tokens.get("bob"));
        probe("reactive-interface-billing-default-client-carol", reactive + "/interface/billing-default-client", tokens.get("carol"));
    }

    static void registration(Map<String, Object> properties, String id, String clientId, String grant, String scope) {
        String prefix = "spring.security.oauth2.client.registration." + id + ".";
        properties.put(prefix + "provider", "idp");
        properties.put(prefix + "client-id", clientId);
        properties.put(prefix + "client-secret", AuthServer.secret(clientId));
        properties.put(prefix + "authorization-grant-type", grant);
        properties.put(prefix + "scope", scope);
    }
}
"""

/** More probes of the decoder of Spring Boot, next to the test classes of oauth2-testing.md. */
val keyTraps = mapOf(
    "IssuerOnlyTrapsTest" to $$"""
package com.acme.probe.keys;

import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

/** Only issuer-uri, as in production: the test cannot reach the identity provider. */
@SpringBootTest
class IssuerOnlyTrapsTest {
    static final TestIdentityProvider idp = new TestIdentityProvider();

    @AfterAll
    static void stop() {
        idp.close();
    }

    @Autowired
    WebApplicationContext context;

    @Test
    void probes() throws Exception {
        MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        String status;
        try {
            status = "" + mvc.perform(get("/orders").header("Authorization", "Bearer " + idp.token("alice", "orders-service", "orders.read")))
                .andReturn().getResponse().getStatus();
        } catch (Exception e) {
            status = "exception " + e.getClass().getSimpleName() + ": " + e.getMessage();
        }
        System.out.println("PROBE issuer-only: " + status);
    }
}
""",
    "KeyTrapsTest" to $$"""
package com.acme.probe.keys;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

/** Prints PROBE lines: what the real decoder of Spring Boot does with unusual tokens. */
@SpringBootTest
class KeyTrapsTest {
    static final TestIdentityProvider idp = new TestIdentityProvider();
    static final AtomicReference<String> jwks = new AtomicReference<>();
    static final HttpServer server = server();

    static HttpServer server() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.createContext("/jwks", exchange -> {
                byte[] body = jwks.get().getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            });
            server.start();
            return server;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void keys(DynamicPropertyRegistry registry) {
        registry.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri", () -> "http://127.0.0.1:" + server.getAddress().getPort() + "/jwks");
    }

    @AfterAll
    static void stop() {
        idp.close();
        server.stop(0);
    }

    @Autowired
    WebApplicationContext context;

    String status(MockHttpServletRequestBuilder request) throws Exception {
        MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        try {
            return "" + mvc.perform(request).andReturn().getResponse().getStatus();
        } catch (Exception e) {
            return "exception " + e.getClass().getSimpleName() + ": " + e.getMessage();
        }
    }

    static JWTClaimsSet claims(Instant expiresAt) {
        return new JWTClaimsSet.Builder().issuer(TestIdentityProvider.ISSUER).subject("alice").audience("orders-service")
                .claim("scope", "orders.read").issueTime(Date.from(expiresAt.minusSeconds(300))).expirationTime(Date.from(expiresAt)).build();
    }

    static String bearer(SignedJWT jwt) {
        return "Bearer " + jwt.serialize();
    }

    @Test
    void probes() throws Exception {
        RSAKey rsa = new RSAKeyGenerator(2048).keyID("rsa-1").generate();
        ECKey ec = new ECKeyGenerator(Curve.P_256).keyID("ec-1").generate();
        jwks.set(new JWKSet(List.of(rsa.toPublicJWK(), ec.toPublicJWK())).toString());

        SignedJWT valid = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("rsa-1").build(), claims(Instant.now().plusSeconds(300)));
        valid.sign(new RSASSASigner(rsa));
        System.out.println("PROBE keys-valid: " + status(get("/orders").header("Authorization", bearer(valid))));

        SignedJWT expired = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("rsa-1").build(), claims(Instant.now().minusSeconds(30)));
        expired.sign(new RSASSASigner(rsa));
        System.out.println("PROBE keys-expired-30s: " + status(get("/orders").header("Authorization", bearer(expired))));

        SignedJWT expiredLong = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("rsa-1").build(), claims(Instant.now().minusSeconds(90)));
        expiredLong.sign(new RSASSASigner(rsa));
        System.out.println("PROBE keys-expired-90s: " + status(get("/orders").header("Authorization", bearer(expiredLong))));

        SignedJWT noKid = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).build(), claims(Instant.now().plusSeconds(300)));
        noKid.sign(new RSASSASigner(rsa));
        System.out.println("PROBE keys-no-kid: " + status(get("/orders").header("Authorization", bearer(noKid))));

        SignedJWT es256 = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).keyID("ec-1").build(), claims(Instant.now().plusSeconds(300)));
        es256.sign(new ECDSASigner(ec));
        System.out.println("PROBE keys-es256: " + status(get("/orders").header("Authorization", bearer(es256))));

        System.out.println("PROBE keys-jwt-postprocessor-wrong-audience: " + status(get("/orders")
                .with(jwt().jwt(j -> j.audience(List.of("billing-service")).issuer("https://other.example.com").claim("scope", "orders.read")))));
        System.out.println("PROBE keys-jwt-postprocessor-no-scope: " + status(get("/orders").with(jwt())));
    }
}
""",
    "PublicKeyLocationTrapsTest" to $$"""
package com.acme.probe.keys;

import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

/** public-key-location instead of jwk-set-uri: are issuer-uri and audiences still checked? */
@SpringBootTest
class PublicKeyLocationTrapsTest {
    static final RSAKey key = generate();
    static final Path pem = write();

    static RSAKey generate() {
        try {
            return new RSAKeyGenerator(2048).generate();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static Path write() {
        try {
            Path file = Files.createTempFile("public", ".pem");
            String base64 = Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(key.toRSAPublicKey().getEncoded());
            Files.writeString(file, "-----BEGIN PUBLIC KEY-----\n" + base64 + "\n-----END PUBLIC KEY-----\n");
            return file;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void keys(DynamicPropertyRegistry registry) {
        registry.add("spring.security.oauth2.resourceserver.jwt.public-key-location", () -> pem.toUri().toString());
    }

    @Autowired
    WebApplicationContext context;

    String status(String issuer, String audience) throws Exception {
        JWTClaimsSet claims = new JWTClaimsSet.Builder().issuer(issuer).subject("alice").audience(audience).claim("scope", "orders.read")
                .issueTime(new Date()).expirationTime(Date.from(Instant.now().plusSeconds(300))).build();
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).build(), claims);
        jwt.sign(new RSASSASigner(key));
        MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        try {
            return "" + mvc.perform(get("/orders").header("Authorization", "Bearer " + jwt.serialize())).andReturn().getResponse().getStatus();
        } catch (Exception e) {
            return "exception " + e.getClass().getSimpleName() + ": " + e.getMessage();
        }
    }

    @Test
    void probes() throws Exception {
        System.out.println("PROBE pem-valid: " + status(TestIdentityProvider.ISSUER, "orders-service"));
        System.out.println("PROBE pem-other-issuer: " + status("https://other.example.com", "orders-service"));
        System.out.println("PROBE pem-other-audience: " + status(TestIdentityProvider.ISSUER, "billing-service"));
    }
}
""",
    "PublicKeyLocationWithoutIssuerTrapsTest" to $$"""
package com.acme.probe.keys;

import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

/** public-key-location instead of jwk-set-uri: are issuer-uri and audiences still checked? */
@SpringBootTest(properties = "spring.security.oauth2.resourceserver.jwt.issuer-uri=")
class PublicKeyLocationWithoutIssuerTrapsTest {
    static final RSAKey key = generate();
    static final Path pem = write();

    static RSAKey generate() {
        try {
            return new RSAKeyGenerator(2048).generate();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static Path write() {
        try {
            Path file = Files.createTempFile("public", ".pem");
            String base64 = Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(key.toRSAPublicKey().getEncoded());
            Files.writeString(file, "-----BEGIN PUBLIC KEY-----\n" + base64 + "\n-----END PUBLIC KEY-----\n");
            return file;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void keys(DynamicPropertyRegistry registry) {
        registry.add("spring.security.oauth2.resourceserver.jwt.public-key-location", () -> pem.toUri().toString());
    }

    @Autowired
    WebApplicationContext context;

    String status(String issuer, String audience) throws Exception {
        JWTClaimsSet claims = new JWTClaimsSet.Builder().issuer(issuer).subject("alice").audience(audience).claim("scope", "orders.read")
                .issueTime(new Date()).expirationTime(Date.from(Instant.now().plusSeconds(300))).build();
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).build(), claims);
        jwt.sign(new RSASSASigner(key));
        MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        try {
            return "" + mvc.perform(get("/orders").header("Authorization", "Bearer " + jwt.serialize())).andReturn().getResponse().getStatus();
        } catch (Exception e) {
            return "exception " + e.getClass().getSimpleName() + ": " + e.getMessage();
        }
    }

    @Test
    void probes() throws Exception {
        System.out.println("PROBE pem-without-issuer-uri-valid: " + status(TestIdentityProvider.ISSUER, "orders-service"));
        System.out.println("PROBE pem-without-issuer-uri-other-issuer: " + status("https://other.example.com", "orders-service"));
        System.out.println("PROBE pem-without-issuer-uri-other-audience: " + status(TestIdentityProvider.ISSUER, "billing-service"));
    }
}
""",
)

fun dependency(artifact: String, scope: String = "", group: String = "org.springframework.boot") =
    "<dependency><groupId>$group</groupId><artifactId>$artifact</artifactId>${if (scope.isEmpty()) "" else "<scope>$scope</scope>"}</dependency>"

fun pom(line: String): String {
    val starters = if (line == "4.2") {
        listOf("webmvc", "webflux", "restclient", "webclient", "security-oauth2-client", "security-oauth2-resource-server", "security-oauth2-authorization-server")
    } else {
        listOf("web", "webflux", "oauth2-client", "oauth2-resource-server", "oauth2-authorization-server")
    }
    val tests = listOf(dependency("spring-boot-starter-test", "test"), dependency("spring-security-test", "test", "org.springframework.security")) +
        if (line == "4.2") listOf(dependency("spring-boot-starter-security-test", "test")) else emptyList()
    return """
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <parent><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-parent</artifactId><version>${boots.getValue(line)}</version><relativePath/></parent>
  <groupId>com.acme</groupId>
  <artifactId>probe</artifactId>
  <version>1.0</version>
  <properties><java.version>${if (line == "4.2") 25 else 21}</java.version></properties>
  <dependencies>
${(starters.map { dependency("spring-boot-starter-$it") } + tests).joinToString("\n") { "    $it" }}
  </dependencies>
  <build><plugins><plugin><groupId>org.apache.maven.plugins</groupId><artifactId>maven-surefire-plugin</artifactId><configuration><redirectTestOutputToFile>false</redirectTestOutputToFile></configuration></plugin></plugins></build>
</project>
""".trimStart()
}

/** A probe line: PROBE name: cc=1 te=0 audience=... subject=... actor=false | status cookie=false body */
data class Probe(val cc: Int, val te: Int, val audience: String, val subject: String, val actor: Boolean, val result: String) {
    val status: String get() = result.substringBefore(' ')
    val cookie: Boolean get() = "cookie=true" in result

    /** The token hashes that billing or reports saw, in order. */
    val tokens: List<String> get() = Regex("token=([0-9a-f]{12})").findAll(result).map { it.groupValues[1] }.toList()

    override fun toString() = "cc=$cc te=$te audience=$audience | ${result.take(400)}"
}

data class Run(val exit: Int, val output: String, val flows: Map<String, Probe>, val plain: Map<String, String>) {
    fun flow(name: String): Probe = flows[name] ?: Probe(-1, -1, "", "", false, "missing")

    fun tail(): String = output.lines().filter { it.isNotBlank() }.takeLast(30).joinToString("\n").take(4000)
}

fun run(line: String): Run {
    val files = LinkedHashMap<String, String>()
    files["pom.xml"] = pom(line)
    files["src/main/resources/application.properties"] = applicationProperties
    for ((path, text) in commonMain + (if (line == "4.2") boot42Main else boot35Main)) files["src/main/java/com/acme/probe/$path"] = text
    files["src/test/java/com/acme/probe/FlowsTest.java"] = flowsTest
    for ((name, text) in keyTraps) files["src/test/java/com/acme/probe/keys/$name.java"] = text
    for (name in listOf("TestIdentityProvider", "OrdersApiTest")) {
        files["src/test/java/com/acme/probe/keys/$name.java"] = "package com.acme.probe.keys;\n\n" + code(read(testingPage), "// oauth2-test: $name", "java")
    }
    val dir = work.resolve("flows-$line")
    for ((path, text) in files) {
        val file = dir.resolve(path)
        Files.createDirectories(file.parent)
        file.writeText(text)
    }
    val result = exec(dir, mvn("test"), System.getProperty("java.home"))
    val flows = Regex("^PROBE ([^:]+): cc=(\\d+) te=(\\d+) audience=(\\S*) subject=(\\S*) actor=(true|false) \\| (.*)$", RegexOption.MULTILINE)
        .findAll(result.output).associate { m ->
            val g = m.groupValues
            g[1] to Probe(g[2].toInt(), g[3].toInt(), g[4], g[5], g[6].toBoolean(), g[7].trimEnd())
        }
    val plain = Regex("^PROBE ([^:]+): (?!cc=)(.*)$", RegexOption.MULTILINE).findAll(result.output).associate { it.groupValues[1] to it.groupValues[2].trimEnd() }
    return Run(result.exit, result.output, flows, plain)
}

// ---------------------------------------------------------------- the rows

fun probe(line: String) {
    val boot = "Boot $line"
    val run = run(line)
    check(run.exit == 0, "$boot: the probe project failed:\n${run.tail()}")
    check(run.flows.size >= 40, "$boot: only ${run.flows.size} flow probes ran:\n${run.tail()}")
    if (run.flows.isEmpty()) return
    fun flow(name: String) = run.flow(name)
    fun ok(probe: Probe, sub: String, aud: String) = probe.status == "200" && "sub=$sub;aud=$aud;" in probe.result

    // Which grant and the token exchange paragraphs
    check(flow("rest-relay-alice").result.endsWith("status=401"), "$boot: the relayed user token should get 401 from billing: ${flow("rest-relay-alice")}")
    val exchange = flow("rest-billing-alice")
    check(exchange.subject == "urn:ietf:params:oauth:token-type:jwt" && !exchange.actor && exchange.audience == "billing",
        "$boot: the exchange should send a jwt subject token, no actor token and the audience billing: $exchange")
    check("act=-" in exchange.result, "$boot: the exchanged token should have no act claim: $exchange")

    // A fixed principal given as a name
    val named = listOf("rest-reports-fixed-alice", "rest-reports-fixed-bob", "rest-reports-fixed-alice-again", "reactive-reports-authorized-alice", "reactive-reports-authorized-bob").map(::flow)
    check(named.all { it.cc == 1 && it.cookie && ok(it, "orders-service", "reports") }, "$boot: a fixed principal given as a name should get a new token and a session on every request: $named")
    val authenticated = listOf("rest-reports-fixed-authenticated", "reactive-reports-authorized-authenticated").map { flow("$it-alice") to flow("$it-bob") }
    check(authenticated.all { (first, second) -> first.cc == 1 && second.cc == 0 && !first.cookie && !second.cookie && first.tokens == second.tokens && ok(second, "orders-service", "reports") },
        "$boot: an authenticated fixed principal should get one token and no session: $authenticated")
    testedOn(callsPage, "| A fixed principal given as a name", boot)

    // Client credentials without a fixed principal
    val perUser = listOf("rest-reports-user-alice", "rest-reports-user-bob", "rest-reports-user-carol", "reactive-reports-user-alice", "reactive-reports-user-bob", "webclient-reports-user-heidi").map(::flow)
    check(perUser.all { it.cc == 1 && ok(it, "orders-service", "reports") }, "$boot: client credentials without a fixed principal should get one token for each user: $perUser")
    testedOn(callsPage, "| Client credentials without a fixed principal", boot)

    // Token exchange: the same user with a new token
    check(run.plain["user-tokens"] == "8 different=true", "$boot: the second login of alice should give another token: ${run.plain["user-tokens"]}")
    for (prefix in listOf("rest", "reactive")) {
        val first = flow("$prefix-billing-alice")
        val second = flow("$prefix-billing-alice-second-token")
        check(first.te == 1 && ok(first, "alice", "billing") && second.te == 0 && second.tokens == first.tokens,
            "$boot: $prefix: the second token of alice should get the stored exchanged token: $first / $second")
    }
    check(flow("rest-billing-bob").te == 1 && ok(flow("rest-billing-bob"), "bob", "billing"), "$boot: bob should get his own exchanged token: ${flow("rest-billing-bob")}")
    testedOn(callsPage, "| Token exchange: the same user with a new token", boot)

    // Short tokens
    val short = flow("rest-short-dave")
    check(short.cc == 3 && short.tokens.toSet().size == 3 && "sub=orders-short;aud=reports;" in short.result, "$boot: a token of 30 seconds should be renewed on each of 3 calls: $short")
    testedOn(callsPage, "| An access token that lives 60 seconds or less", boot)

    // Parallel
    val parallel = flow("rest-parallel")
    check(parallel.cc == 8 && parallel.result == "[200, 200, 200, 200, 200, 200, 200, 200]", "$boot: 8 parallel first calls should make 8 token requests: $parallel")
    testedOn(callsPage, "| The first calls arrive in parallel", boot)

    // 401 invalid_token
    val kept = flow("rest-reject-frank")
    check(kept.te == 1 && kept.tokens.size == 2 && kept.tokens[0] == kept.tokens[1] && "/ status=401 /" in kept.result, "$boot: without a failure handler the token should be sent again: $kept")
    val renewed = flow("rest-reject-handler-grace")
    check(renewed.te == 2 && renewed.tokens.size == 2 && renewed.tokens[0] != renewed.tokens[1], "$boot: with the failure handler the next call should get a new token: $renewed")
    testedOn(callsPage, "| The service answers 401 `invalid_token`", boot)

    // Another thread
    val noRequest = "error=IllegalArgumentException: servletRequest cannot be null"
    val threads = listOf("rest-async-erin", "rest-async-user-erin", "webclient-billing-elastic-carol").map(::flow)
    check(threads.all { it.result.endsWith(noRequest) }, "$boot: the default manager should fail on another thread: $threads")
    check(ok(flow("rest-async-user-service-erin"), "erin", "billing") && flow("rest-async-user-service-erin").te == 1,
        "$boot: AuthorizedClientServiceOAuth2AuthorizedClientManager should exchange on another thread: ${flow("rest-async-user-service-erin")}")
    check(ok(flow("rest-async-service-erin"), "orders-service", "reports") && ok(flow("rest-async-service-frank"), "orders-service", "reports"),
        "$boot: AuthorizedClientServiceOAuth2AuthorizedClientManager should get client credentials on another thread: ${flow("rest-async-service-erin")}")
    testedOn(callsPage, "| The call runs on another thread", boot)

    // oauth2Login
    val oidc = flow("rest-oidc")
    check(oidc.te == 0 && oidc.result.endsWith("status=401"), "$boot: an OidcUser should not be exchanged and the call should get 401: $oidc")
    testedOn(callsPage, "| Token exchange after `oauth2Login`", boot)

    // Spring Authorization Server ignores audience
    val profile = flow("rest-profile-carol")
    check(profile.te == 1 && profile.audience == "billing" && "status=401 exchanged-aud=orders-service" in profile.result,
        "$boot: Spring Authorization Server should set aud to the client id, not the audience parameter: $profile")
    testedOn(callsPage, "| Token exchange at Spring Authorization Server", boot)

    // HTTP interfaces and WebClient that work
    for (name in listOf("interface-billing-dave", "interface-billing-webclient-dave", "interface-billing-erin", "webclient-billing-heidi", "reactive-interface-billing-bob")) {
        check(ok(flow(name), name.substringAfterLast('-'), "billing"), "$boot: $name should reach billing with an exchanged token: ${flow(name)}")
    }
    if (line == "4.2") {
        val without = listOf("interface-billing-without-configurer-frank", "interface-billing-webclient-without-configurer-frank").map(::flow)
        check(without.all { it.te == 0 && it.result.endsWith("status=401") }, "$boot: without the configurer beans no token should be sent: $without")
        testedOn(callsPage, "| `@ClientRegistrationId` without an `OAuth2RestClientHttpServiceGroupConfigurer` bean", boot)

        val blocking = flow("reactive-interface-billing-default-client-carol")
        check(blocking.status == "500" && "block()/blockFirst()/blockLast() are blocking" in run.output, "$boot: a group without clientType in WebFlux should block and fail: $blocking")
        testedOn(callsPage, "| `@ImportHttpServices` in WebFlux without `clientType = WEB_CLIENT`", boot)

        val fixed = listOf("reactive-reports-fixed-carol", "reactive-reports-fixed-dave").map(::flow)
        check(fixed.all { it.cc == 0 && ok(it, "orders-service", "reports") } && fixed[0].tokens == fixed[1].tokens, "$boot: setPrincipalResolver should use the stored token of the application: $fixed")
    }

    // oauth2-testing.md
    val apiTest = Regex("Tests run: (\\d+), Failures: (\\d+), Errors: (\\d+), Skipped: (\\d+).*? in com\\.acme\\.probe\\.keys\\.OrdersApiTest").find(run.output)?.groupValues
    check(apiTest != null && apiTest[1] == "6" && apiTest[2] == "0" && apiTest[3] == "0" && apiTest[4] == "0", "$boot: OrdersApiTest should run 6 tests without a failure: ${apiTest?.get(0)}")
    testedOn(testingPage, "| `jwk-set-uri` pointing to the test", boot)
    val notResolved = "exception JwtDecoderInitializationException"
    check(run.plain["issuer-only"].orEmpty().startsWith(notResolved), "$boot: only issuer-uri should fail in MockMvc: ${run.plain["issuer-only"]}")
    testedOn(testingPage, "| Only `issuer-uri`", boot)
    val pem = listOf("pem-valid", "pem-other-issuer", "pem-other-audience").map { run.plain[it].orEmpty() }
    check(pem.all { it.startsWith(notResolved) }, "$boot: public-key-location with issuer-uri should be ignored: $pem")
    testedOn(testingPage, "| `public-key-location` with a PEM file of the test, `issuer-uri` set too", boot)
    val pemOnly = listOf("valid", "other-issuer", "other-audience").map { run.plain["pem-without-issuer-uri-$it"] }
    check(pemOnly == listOf("200", "200", "401"), "$boot: public-key-location alone should check the audience and not the issuer: $pemOnly")
    testedOn(testingPage, "| `public-key-location` without `issuer-uri`", boot)

    check(run.plain["keys-valid"] == "200", "$boot: a valid token should get 200: ${run.plain["keys-valid"]}")
    check(run.plain["keys-expired-30s"] == "200" && run.plain["keys-expired-90s"] == "401", "$boot: 60 seconds of clock skew: ${run.plain["keys-expired-30s"]}, ${run.plain["keys-expired-90s"]}")
    testedOn(testingPage, "| A token that expired 30 seconds ago", boot)
    check(run.plain["keys-es256"] == "401", "$boot: ES256 should be refused by default: ${run.plain["keys-es256"]}")
    testedOn(testingPage, "| A token signed with an EC key", boot)
    check(run.plain["keys-no-kid"] == "200", "$boot: a token without kid should be accepted: ${run.plain["keys-no-kid"]}")
    testedOn(testingPage, "| A token without `kid`", boot)
    check(run.plain["keys-jwt-postprocessor-wrong-audience"] == "200", "$boot: jwt() should not check issuer and audience: ${run.plain["keys-jwt-postprocessor-wrong-audience"]}")
    testedOn(testingPage, "| `jwt()` with another issuer and audience", boot)
    check(run.plain["keys-jwt-postprocessor-no-scope"] == "403", "$boot: jwt() alone should get 403: ${run.plain["keys-jwt-postprocessor-no-scope"]}")
    testedOn(testingPage, "| `jwt()` without authorities", boot)
}

// ---------------------------------------------------------------- helpers

val tested = mutableMapOf<Pair<Path, String>, MutableSet<String>>()

fun testedOn(page: Path, text: String, vararg where: String) {
    tested.getOrPut(page to text) { mutableSetOf() } += where
}

/** The rows of the tables below [heading], up to the next heading. */
fun rows(page: Path, heading: String): List<String> {
    val section = read(page).substringAfter("\n$heading\n", "").substringBefore("\n## ")
    return section.lines().filter { it.startsWith("| ") }.drop(1)
}

val matched = mutableSetOf<Pair<Path, String>>()

/** Each probed row must list where, and a row without a probe must have an empty last cell. */
fun compareTestedOn(page: Path, heading: String, expectedRows: Int) {
    val rows = rows(page, heading)
    check(rows.size == expectedRows, "$page $heading should have $expectedRows rows, not ${rows.size}")
    for (row in rows) {
        val keys = tested.keys.filter { it.first == page && row.startsWith(it.second) }
        check(keys.size <= 1, "More than one probe for the row: ${row.take(80)}")
        val last = row.split(Regex("""(?<!\\)\|""")).let { it[it.size - 2] }.trim()
        val expected = keys.firstOrNull()?.let { tested.getValue(it).sorted().joinToString(", ") } ?: ""
        matched += keys
        check(last == expected, "$page: the last cell of ${row.take(70)} should be \"$expected\", not \"$last\"")
    }
}

data class Result(val exit: Int, val output: String)

fun mvn(vararg goals: String): List<String> =
    listOf("sh", maven().resolve("bin/mvn").toString(), "-B", "-ntp", "-Dmaven.repo.local=$repository") + goals

fun exec(dir: Path, command: List<String>, javaHome: String): Result {
    val builder = ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true)
    builder.environment()["JAVA_HOME"] = javaHome
    for (name in listOf("MAVEN_OPTS", "MAVEN_ARGS", "JAVA_OPTS", "JAVA_TOOL_OPTIONS")) builder.environment().remove(name)
    val log = Files.createTempFile(work, "log", ".txt")
    builder.redirectOutput(log.toFile())
    val process = builder.start()
    if (!process.waitFor(15, TimeUnit.MINUTES)) {
        process.destroyForcibly()
        return Result(-1, "No result after 15 minutes: $command")
    }
    return Result(process.exitValue(), read(log))
}

/** The code of the block whose first line is [marker], without that line. */
fun code(md: String, marker: String, language: String): String =
    Regex("```$language\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(md).map { it.groupValues[1] }.firstOrNull { it.startsWith("$marker\n") }?.removePrefix("$marker\n")
        ?: throw IllegalStateException("No $language block that starts with $marker")

fun check(ok: Boolean, problem: String) {
    checks++
    if (!ok) problems += problem
}

fun read(file: Path): String = file.readText()

fun unzip(file: Path, into: Path, top: String): Path {
    val home = into.resolve(top)
    if (Files.isDirectory(home)) return home
    val part = Files.createTempDirectory(into, "unpack")
    ZipFile(file.toFile()).use { zip ->
        for (entry in zip.entries().asSequence().toList()) {
            val target = part.resolve(entry.name).normalize()
            if (!target.startsWith(part)) throw IOException("Bad entry ${entry.name}")
            if (entry.isDirectory) {
                Files.createDirectories(target)
            } else {
                Files.createDirectories(target.parent)
                zip.getInputStream(entry).use { Files.copy(it, target) }
            }
        }
    }
    Files.move(part.resolve(top), home, StandardCopyOption.ATOMIC_MOVE)
    return home
}

fun sha(algorithm: String, file: Path): String = HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(Files.readAllBytes(file)))

/** Downloads and unpacks Maven, after checking its SHA-512. */
fun maven(): Path {
    val home = cache.resolve("apache-maven-$mavenVersion")
    if (Files.exists(home.resolve("bin/mvn"))) return home
    val path = "org/apache/maven/apache-maven/$mavenVersion/apache-maven-$mavenVersion-bin.zip"
    val file = download(path)
    val expected = read(download("$path.sha512")).trim().split(Regex("\\s+"))[0]
    if (!sha("SHA-512", file).equals(expected, ignoreCase = true)) throw IOException("Wrong SHA-512 for $file")
    return unzip(file, cache, "apache-maven-$mavenVersion")
}

/** Downloads a file of Maven Central once. */
fun download(path: String): Path {
    val target = cache.resolve(path.substringAfterLast('/'))
    if (Files.exists(target)) return target
    Files.createDirectories(target.parent)
    val part = Files.createTempFile(target.parent, "download", ".part")
    try {
        val response = http.send(HttpRequest.newBuilder(URI.create(central + path)).build(), HttpResponse.BodyHandlers.ofFile(part))
        if (response.statusCode() != 200) throw IOException("HTTP ${response.statusCode()} for $path")
        return Files.move(part, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(part)
    }
}

if (Runtime.version().feature() != 25) {
    System.err.println("Run this with JDK 25, the version Spring Boot 4.2 was tested on.")
    exitProcess(2)
}
for ((line, version) in boots) {
    check(version in read(callsPage), "oauth2-calls.md should name Spring Boot $version")
    check(version in read(testingPage), "oauth2-testing.md should name Spring Boot $version")
}
Files.createDirectories(repository)
work = Files.createTempDirectory("verify-spring-security")
for (line in boots.keys) probe(line)
compareTestedOn(callsPage, "## Traps", 11)
compareTestedOn(testingPage, "## Give the test key to the application", 5)
compareTestedOn(testingPage, "## Traps", 5)
check((tested.keys - matched).isEmpty(), "Probes without a row: ${(tested.keys - matched).map { it.second }}")
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
