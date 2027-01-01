# The startup check

One `ApplicationRunner` with the checks of the table in `SKILL.md`, in Kotlin and in Java. It calls an orders API with
an OAuth2 client credentials token: `Order` is the class the application reads, `NewOrder` the one it sends. Replace
the registration, the scopes, the read call and the operations with those of the application. Tested with Spring Boot
4.2.1 and 3.5.16, against Spring Authorization Server and a Spring resource server.

## Dependencies

| Spring Boot | Starters |
|---|---|
| 4.x | `spring-boot-starter-security-oauth2-client`, `spring-boot-starter-restclient` |
| 3.5 | `spring-boot-starter-oauth2-client`, `spring-boot-starter-web` |

## application.yaml

```yaml
spring:
  security:
    oauth2:
      client:
        registration:
          orders:
            provider: idp
            client-id: orders-app
            client-secret: ${ORDERS_CLIENT_SECRET}
            authorization-grant-type: client_credentials
            scope: orders.read, orders.write
        provider:
          idp:
            token-uri: https://idp.example/oauth2/token

app:
  orders:
    base-url: https://orders.example
    api-docs: /v3/api-docs
```

## Kotlin

```kotlin
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.http.HttpHeaders
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.http.converter.FormHttpMessageConverter
import org.springframework.security.oauth2.client.AuthorizedClientServiceOAuth2AuthorizedClientManager
import org.springframework.security.oauth2.client.ClientCredentialsOAuth2AuthorizedClientProvider
import org.springframework.security.oauth2.client.OAuth2AuthorizeRequest
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientService
import org.springframework.security.oauth2.client.endpoint.RestClientClientCredentialsTokenResponseClient
import org.springframework.security.oauth2.client.http.OAuth2ErrorResponseErrorHandler
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository
import org.springframework.security.oauth2.core.http.converter.OAuth2AccessTokenResponseHttpMessageConverter
import org.springframework.stereotype.Component
import org.springframework.web.client.HttpStatusCodeException
import org.springframework.web.client.RestClient
import java.lang.reflect.Modifier
import java.net.http.HttpClient
import java.time.Duration

/** Checks what the application needs from the orders API, without calling an operation that changes anything. */
@Component
class OrdersApiStartupCheck(
    registrations: ClientRegistrationRepository,
    authorizedClients: OAuth2AuthorizedClientService,
    restClientBuilder: RestClient.Builder,
    @Value("\${app.orders.base-url}") baseUrl: String,
    @Value("\${app.orders.api-docs}") private val apiDocs: String,
) : ApplicationRunner {

    private val log = LoggerFactory.getLogger(javaClass)

    // What the application needs: its registration and scopes, one call that only reads, and the operations it calls.
    private val registrationId = "orders"
    private val scopes = setOf("orders.read", "orders.write")
    private val read = "/orders?size=1"
    private val operations = listOf(
        Operation("GET", "/orders/{id}", response = Order::class.java),
        Operation("POST", "/orders", request = NewOrder::class.java, response = Order::class.java),
    )

    class Operation(val method: String, val path: String, val request: Class<*>? = null, val response: Class<*>? = null)

    /** 5 seconds to connect and to read, for the token and for the API: the default clients wait for ever. */
    private val requestFactory = JdkClientHttpRequestFactory(
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(),
    ).apply { setReadTimeout(Duration.ofSeconds(5)) }

    private val api = restClientBuilder.baseUrl(baseUrl).requestFactory(requestFactory).build()

    private val tokens = AuthorizedClientServiceOAuth2AuthorizedClientManager(registrations, authorizedClients).apply {
        val tokenClient = RestClientClientCredentialsTokenResponseClient()
        tokenClient.setRestClient(
            RestClient.builder()
                .requestFactory(requestFactory)
                .messageConverters { converters ->
                    converters.clear()
                    converters.add(FormHttpMessageConverter())
                    converters.add(OAuth2AccessTokenResponseHttpMessageConverter())
                }
                .defaultStatusHandler(OAuth2ErrorResponseErrorHandler())
                .build(),
        )
        setAuthorizedClientProvider(ClientCredentialsOAuth2AuthorizedClientProvider().apply { setAccessTokenResponseClient(tokenClient) })
    }

    override fun run(args: ApplicationArguments) {
        var token = ""
        if (!check("token for $registrationId with $scopes") { token = token() }) return
        val readable = check("GET $read") {
            api.get().uri(read).headers { it.setBearerAuth(token) }.retrieve().toBodilessEntity()
        }
        if (!readable) return
        var docs: Map<*, *> = emptyMap<String, Any>()
        if (!check("OpenAPI at $apiDocs") { docs = api.get().uri(apiDocs).headers { it.setBearerAuth(token) }.retrieve().body(Map::class.java)!! }) return
        for (operation in operations) {
            check("${operation.method} ${operation.path} in the OpenAPI") { compare(docs, operation) }
        }
        checkDryRun(token)
    }

    /** The token, with every scope the application needs. */
    private fun token(): String {
        val request = OAuth2AuthorizeRequest.withClientRegistrationId(registrationId).principal("startup-check").build()
        val token = tokens.authorize(request)?.accessToken ?: error("no token")
        val missing = scopes - token.scopes
        if (missing.isNotEmpty()) error("missing scopes $missing, has ${token.scopes.sorted()}")
        return token.tokenValue
    }

    /** Only when the API documents a dry run: it validates and authorizes the request, and stores nothing. Delete it otherwise. */
    private fun checkDryRun(token: String) =
        check("POST /orders?dryRun=true") {
            api.post().uri("/orders?dryRun=true").headers { it.setBearerAuth(token) }
                .body(NewOrder("startup-check", 1)).retrieve().toBodilessEntity()
        }

    /** The operation exists, the request has every required field and no unknown one, the response has every field read. */
    private fun compare(docs: Map<*, *>, operation: Operation) {
        val path = (docs["paths"] as Map<*, *>)[operation.path] as Map<*, *>?
        val found = path?.get(operation.method.lowercase()) as Map<*, *>?
            ?: error("the API has no ${operation.method} ${operation.path}")
        val problems = mutableListOf<String>()
        operation.request?.let { type ->
            val schema = schema(docs, found["requestBody"])
            val required = (schema["required"] as List<*>?).orEmpty().map { it.toString() }
            val known = (schema["properties"] as Map<*, *>?).orEmpty().keys.map { it.toString() }
            val missing = required - fields(type)
            val unknown = fields(type) - known.toSet()
            if (missing.isNotEmpty()) problems += "${type.simpleName} lacks the required $missing"
            if (unknown.isNotEmpty()) problems += "${type.simpleName} sends $unknown, which the API does not know"
        }
        operation.response?.let { type ->
            val success = (found["responses"] as Map<*, *>).entries.first { it.key.toString().startsWith("2") }.value
            val known = (schema(docs, success)["properties"] as Map<*, *>?).orEmpty().keys.map { it.toString() }
            val missing = fields(type) - known.toSet()
            if (missing.isNotEmpty()) problems += "${type.simpleName} reads $missing, which the API does not return"
        }
        if (problems.isNotEmpty()) error(problems.joinToString("; "))
    }

    /** The schema of the first media type of a request body or a response, with its reference resolved. */
    private fun schema(docs: Map<*, *>, body: Any?): Map<*, *> {
        val content = (body as Map<*, *>)["content"] as Map<*, *>
        val schema = (content.values.first() as Map<*, *>)["schema"] as Map<*, *>
        val ref = schema["\$ref"] as String? ?: return schema
        return ref.removePrefix("#/").split("/").fold<String, Any?>(docs) { node, key -> (node as Map<*, *>)[key] } as Map<*, *>
    }

    /** The JSON names of a record or a data class, when no @JsonProperty renames them. */
    private fun fields(type: Class<*>): Set<String> =
        type.declaredFields.filter { !Modifier.isStatic(it.modifiers) && !it.isSynthetic }.map { it.name }.toSet()

    private fun check(name: String, block: () -> Unit): Boolean =
        try {
            block()
            log.info("Startup check OK: {}", name)
            true
        } catch (e: Exception) {
            // A 401 or 403 says why in WWW-Authenticate, such as a missing audience or scope.
            val reason = (e as? HttpStatusCodeException)?.responseHeaders?.getFirst(HttpHeaders.WWW_AUTHENTICATE).orEmpty()
            log.error("Startup check FAILED: {} {}", name, reason, e)
            false
        }
}
```

## Java

```java
import java.lang.reflect.Modifier;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.converter.FormHttpMessageConverter;
import org.springframework.security.oauth2.client.AuthorizedClientServiceOAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.ClientCredentialsOAuth2AuthorizedClientProvider;
import org.springframework.security.oauth2.client.OAuth2AuthorizeRequest;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientService;
import org.springframework.security.oauth2.client.endpoint.RestClientClientCredentialsTokenResponseClient;
import org.springframework.security.oauth2.client.http.OAuth2ErrorResponseErrorHandler;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.http.converter.OAuth2AccessTokenResponseHttpMessageConverter;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClient;

/** Checks what the application needs from the orders API, without calling an operation that changes anything. */
@Component
public class OrdersApiStartupCheck implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(OrdersApiStartupCheck.class);

    // What the application needs: its registration and scopes, one call that only reads, and the operations it calls.
    private static final String REGISTRATION_ID = "orders";
    private static final Set<String> SCOPES = new TreeSet<>(List.of("orders.read", "orders.write"));
    private static final String READ = "/orders?size=1";
    private static final List<Operation> OPERATIONS = List.of(
            new Operation("GET", "/orders/{id}", null, Order.class),
            new Operation("POST", "/orders", NewOrder.class, Order.class));

    record Operation(String method, String path, Class<?> request, Class<?> response) {
    }

    private final RestClient api;
    private final AuthorizedClientServiceOAuth2AuthorizedClientManager tokens;
    private final String apiDocs;

    public OrdersApiStartupCheck(
            ClientRegistrationRepository registrations,
            OAuth2AuthorizedClientService authorizedClients,
            RestClient.Builder restClientBuilder,
            @Value("${app.orders.base-url}") String baseUrl,
            @Value("${app.orders.api-docs}") String apiDocs) {
        // 5 seconds to connect and to read, for the token and for the API: the default clients wait for ever.
        var requestFactory = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
        requestFactory.setReadTimeout(Duration.ofSeconds(5));
        this.api = restClientBuilder.baseUrl(baseUrl).requestFactory(requestFactory).build();
        var tokenClient = new RestClientClientCredentialsTokenResponseClient();
        tokenClient.setRestClient(RestClient.builder()
                .requestFactory(requestFactory)
                .messageConverters(converters -> {
                    converters.clear();
                    converters.add(new FormHttpMessageConverter());
                    converters.add(new OAuth2AccessTokenResponseHttpMessageConverter());
                })
                .defaultStatusHandler(new OAuth2ErrorResponseErrorHandler())
                .build());
        var provider = new ClientCredentialsOAuth2AuthorizedClientProvider();
        provider.setAccessTokenResponseClient(tokenClient);
        this.tokens = new AuthorizedClientServiceOAuth2AuthorizedClientManager(registrations, authorizedClients);
        this.tokens.setAuthorizedClientProvider(provider);
        this.apiDocs = apiDocs;
    }

    @Override
    public void run(ApplicationArguments args) {
        var token = new AtomicReference<String>();
        if (!check("token for " + REGISTRATION_ID + " with " + SCOPES, () -> token.set(token()))) {
            return;
        }
        boolean read = check("GET " + READ,
                () -> api.get().uri(READ).headers(h -> h.setBearerAuth(token.get())).retrieve().toBodilessEntity());
        if (!read) {
            return;
        }
        var docs = new AtomicReference<Map<?, ?>>();
        if (!check("OpenAPI at " + apiDocs,
                () -> docs.set(api.get().uri(apiDocs).headers(h -> h.setBearerAuth(token.get())).retrieve().body(Map.class)))) {
            return;
        }
        for (Operation operation : OPERATIONS) {
            check(operation.method() + " " + operation.path() + " in the OpenAPI", () -> compare(docs.get(), operation));
        }
        checkDryRun(token.get());
    }

    /** The token, with every scope the application needs. */
    private String token() {
        var request = OAuth2AuthorizeRequest.withClientRegistrationId(REGISTRATION_ID).principal("startup-check").build();
        OAuth2AuthorizedClient client = tokens.authorize(request);
        if (client == null) {
            throw new IllegalStateException("no token");
        }
        OAuth2AccessToken token = client.getAccessToken();
        var missing = new TreeSet<>(SCOPES);
        missing.removeAll(token.getScopes());
        if (!missing.isEmpty()) {
            throw new IllegalStateException("missing scopes " + missing + ", has " + new TreeSet<>(token.getScopes()));
        }
        return token.getTokenValue();
    }

    /** Only when the API documents a dry run: it validates and authorizes the request, and stores nothing. Delete it otherwise. */
    private void checkDryRun(String token) {
        check("POST /orders?dryRun=true", () -> api.post().uri("/orders?dryRun=true").headers(h -> h.setBearerAuth(token))
                .body(new NewOrder("startup-check", 1)).retrieve().toBodilessEntity());
    }

    /** The operation exists, the request has every required field and no unknown one, the response has every field read. */
    private static void compare(Map<?, ?> docs, Operation operation) {
        var path = (Map<?, ?>) ((Map<?, ?>) docs.get("paths")).get(operation.path());
        var found = path == null ? null : (Map<?, ?>) path.get(operation.method().toLowerCase(Locale.ROOT));
        if (found == null) {
            throw new IllegalStateException("the API has no " + operation.method() + " " + operation.path());
        }
        List<String> problems = new ArrayList<>();
        if (operation.request() != null) {
            Map<?, ?> schema = schema(docs, found.get("requestBody"));
            String name = operation.request().getSimpleName();
            var missing = new TreeSet<>(names((List<?>) schema.get("required")));
            missing.removeAll(fields(operation.request()));
            var unknown = new TreeSet<>(fields(operation.request()));
            unknown.removeAll(keys((Map<?, ?>) schema.get("properties")));
            if (!missing.isEmpty()) {
                problems.add(name + " lacks the required " + missing);
            }
            if (!unknown.isEmpty()) {
                problems.add(name + " sends " + unknown + ", which the API does not know");
            }
        }
        if (operation.response() != null) {
            Object success = ((Map<?, ?>) found.get("responses")).entrySet().stream()
                    .filter(e -> e.getKey().toString().startsWith("2")).findFirst().orElseThrow().getValue();
            var missing = new TreeSet<>(fields(operation.response()));
            missing.removeAll(keys((Map<?, ?>) schema(docs, success).get("properties")));
            if (!missing.isEmpty()) {
                problems.add(operation.response().getSimpleName() + " reads " + missing + ", which the API does not return");
            }
        }
        if (!problems.isEmpty()) {
            throw new IllegalStateException(String.join("; ", problems));
        }
    }

    /** The schema of the first media type of a request body or a response, with its reference resolved. */
    private static Map<?, ?> schema(Map<?, ?> docs, Object body) {
        var content = (Map<?, ?>) ((Map<?, ?>) body).get("content");
        var schema = (Map<?, ?>) ((Map<?, ?>) content.values().iterator().next()).get("schema");
        if (!(schema.get("$ref") instanceof String ref)) {
            return schema;
        }
        Object node = docs;
        for (String key : ref.substring(2).split("/")) {
            node = ((Map<?, ?>) node).get(key);
        }
        return (Map<?, ?>) node;
    }

    /** The JSON names of a record or a class, when no @JsonProperty renames them. */
    private static Set<String> fields(Class<?> type) {
        return Arrays.stream(type.getDeclaredFields())
                .filter(f -> !Modifier.isStatic(f.getModifiers()) && !f.isSynthetic())
                .map(f -> f.getName())
                .collect(Collectors.toSet());
    }

    private static Set<String> names(List<?> values) {
        return values == null ? Set.of() : values.stream().map(Object::toString).collect(Collectors.toSet());
    }

    private static Set<String> keys(Map<?, ?> map) {
        return map == null ? Set.of() : new HashSet<>(names(new ArrayList<>(map.keySet())));
    }

    @FunctionalInterface
    private interface Check {
        void run() throws Exception;
    }

    private boolean check(String name, Check check) {
        try {
            check.run();
            log.info("Startup check OK: {}", name);
            return true;
        } catch (Exception e) {
            // A 401 or 403 says why in WWW-Authenticate, such as a missing audience or scope.
            String reason = e instanceof HttpStatusCodeException status && status.getResponseHeaders() != null
                    ? status.getResponseHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE)
                    : null;
            log.error("Startup check FAILED: {} {}", name, reason == null ? "" : reason, e);
            return false;
        }
    }
}
```
