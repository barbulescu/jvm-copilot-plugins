# Testing OAuth2 with a key pair in memory

The test plays the identity provider: it creates a key pair in memory, signs the tokens itself and serves the public
key as a JWK Set. The application checks them with its real decoder, validators and authorities converter, as in
production. No identity provider, no container, no key in the repository.

Each row below was tested on Spring Boot 3.5.16 (Spring Security 6.5.11) and 4.2.1 (Spring Security 7.2.1), with a
resource server configured by `issuer-uri` and `audiences` and no own `JwtDecoder` bean. The two classes below were run
as they are.

## Why not `jwt()`

`jwt()`, `opaqueToken()`, `@WithMockUser` and a mocked `JwtDecoder` put an `Authentication` in place without decoding
anything. Tested: `jwt()` with another issuer and another audience got 200 where the real decoder answers 401. They test
the request rules, not the token checks. Keep them for the rules, and add the tests below for the checks.

## Give the test key to the application

| How | What is still checked | Tested on |
|---|---|---|
| `jwk-set-uri` pointing to the test, `issuer-uri` and `audiences` as in production | Signature, times, issuer and audience. The issuer is not called | Boot 3.5, Boot 4.2 |
| Only `issuer-uri`, as in production | Nothing: the decoder calls the issuer at the first request. MockMvc throws `JwtDecoderInitializationException` instead of answering | Boot 3.5, Boot 4.2 |
| `public-key-location` with a PEM file of the test, `issuer-uri` set too | The same as only `issuer-uri`: `public-key-location` is ignored | Boot 3.5, Boot 4.2 |
| `public-key-location` without `issuer-uri` | Signature, times and audience. **Not the issuer** | Boot 3.5, Boot 4.2 |
| An own `JwtDecoder` bean in the test, such as `NimbusJwtDecoder.withPublicKey(...)` | Only what the test sets: the production validators are gone | |

Serve the JWK Set from the test. If the application declares its own `JwtDecoder` from a JWK Set URI property, point
that property to the test in the same way. With a `jwk-set-uri` and no `issuer-uri`, add the issuer check first, see
`oauth2.md`.

## The identity provider of the tests

Spring Security 5.6 or later for `NimbusJwtEncoder`, JDK 8 or later for the HTTP server of the JDK. From 7.0,
`NimbusJwtEncoder.withKeyPair(publicKey, privateKey).build()` creates the encoder without the `JWKSet`.

```java
// oauth2-test: TestIdentityProvider
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.UUID;
import java.util.function.Consumer;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

/**
 * Stands in for the identity provider in tests: signs tokens with a key pair that exists only in memory, and serves
 * the public key as a JWK Set, so that the application checks them with its own decoder and validators.
 */
public final class TestIdentityProvider implements AutoCloseable {
    public static final String ISSUER = "https://idp.example.com/realms/shop";

    private final RSAKey key;
    private final JwtEncoder encoder;
    private final HttpServer server;

    public TestIdentityProvider() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            KeyPair pair = generator.generateKeyPair();
            key = new RSAKey.Builder((RSAPublicKey) pair.getPublic())
                    .privateKey(pair.getPrivate())
                    .keyID(UUID.randomUUID().toString())
                    .build();
            encoder = new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(key)));
            byte[] jwks = new JWKSet(key.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.createContext("/jwks", exchange -> {
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, jwks.length);
                try (OutputStream body = exchange.getResponseBody()) {
                    body.write(jwks);
                }
            });
            server.start();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** For spring.security.oauth2.resourceserver.jwt.jwk-set-uri. */
    public String jwkSetUri() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/jwks";
    }

    /** A valid token for 5 minutes. */
    public String token(String subject, String audience, String scope) {
        return token(claims -> claims.subject(subject).audience(Collections.singletonList(audience)).claim("scope", scope));
    }

    /** A token whose claims the test changes, such as another issuer or an expiry in the past. */
    public String token(Consumer<JwtClaimsSet.Builder> changes) {
        Instant now = Instant.now();
        JwtClaimsSet.Builder claims = JwtClaimsSet.builder()
                .issuer(ISSUER)
                .issuedAt(now)
                .expiresAt(now.plus(Duration.ofMinutes(5)));
        changes.accept(claims);
        JwsHeader header = JwsHeader.with(SignatureAlgorithm.RS256).keyId(key.getKeyID()).build();
        return encoder.encode(JwtEncoderParameters.from(header, claims.build())).getTokenValue();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
```

In Kotlin, the same identity provider (compiled, not run):

```kotlin
// security: 5.6
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.source.ImmutableJWKSet
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm
import org.springframework.security.oauth2.jwt.JwsHeader
import org.springframework.security.oauth2.jwt.JwtClaimsSet
import org.springframework.security.oauth2.jwt.JwtEncoderParameters
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder

class TestIdentityProvider : AutoCloseable {
    private val key: RSAKey = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair().let { pair ->
        RSAKey.Builder(pair.public as RSAPublicKey).privateKey(pair.private).keyID(UUID.randomUUID().toString()).build()
    }
    private val encoder = NimbusJwtEncoder(ImmutableJWKSet(JWKSet(key)))
    private val server: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        val jwks = JWKSet(key.toPublicJWK()).toString().toByteArray()
        createContext("/jwks") { exchange ->
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, jwks.size.toLong())
            exchange.responseBody.use { it.write(jwks) }
        }
        start()
    }

    val jwkSetUri: String get() = "http://127.0.0.1:${server.address.port}/jwks"

    fun token(subject: String, audience: String, scope: String): String = token {
        subject(subject).audience(listOf(audience)).claim("scope", scope)
    }

    fun token(changes: JwtClaimsSet.Builder.() -> Unit): String {
        val now = Instant.now()
        val claims = JwtClaimsSet.builder().issuer(ISSUER).issuedAt(now).expiresAt(now.plus(Duration.ofMinutes(5))).apply(changes)
        val header = JwsHeader.with(SignatureAlgorithm.RS256).keyId(key.keyID).build()
        return encoder.encode(JwtEncoderParameters.from(header, claims.build())).tokenValue
    }

    override fun close() = server.stop(0)

    companion object {
        const val ISSUER = "https://idp.example.com/realms/shop"
    }
}
```

## The test

```java
// oauth2-test: OrdersApiTest
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.Collections;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

/** The real decoder, validators and authorities converter, with tokens that the test signs. */
@SpringBootTest
class OrdersApiTest {
    static final TestIdentityProvider idp = new TestIdentityProvider();

    /** Only the keys come from the test. issuer-uri and audiences stay as in application.yml. */
    @DynamicPropertySource
    static void keys(DynamicPropertyRegistry registry) {
        registry.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri", idp::jwkSetUri);
    }

    @AfterAll
    static void stop() {
        idp.close();
    }

    @Autowired
    WebApplicationContext context;

    MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    @Test
    void acceptsATokenForThisService() throws Exception {
        String token = idp.token("alice", "orders-service", "orders.read");
        mvc.perform(get("/orders").header("Authorization", "Bearer " + token)).andExpect(status().isOk());
    }

    @Test
    void refusesATokenForAnotherService() throws Exception {
        String token = idp.token("alice", "billing-service", "orders.read");
        mvc.perform(get("/orders").header("Authorization", "Bearer " + token)).andExpect(status().isUnauthorized());
    }

    @Test
    void refusesATokenOfAnotherIssuer() throws Exception {
        String token = idp.token(claims -> claims.issuer("https://other.example.com").subject("alice")
                .audience(Collections.singletonList("orders-service")).claim("scope", "orders.read"));
        mvc.perform(get("/orders").header("Authorization", "Bearer " + token)).andExpect(status().isUnauthorized());
    }

    @Test
    void refusesATokenSignedWithAnotherKey() throws Exception {
        try (TestIdentityProvider other = new TestIdentityProvider()) {
            String token = other.token("alice", "orders-service", "orders.read");
            mvc.perform(get("/orders").header("Authorization", "Bearer " + token)).andExpect(status().isUnauthorized());
        }
    }

    /** More than the 60 seconds of clock skew that the decoder allows. */
    @Test
    void refusesAnExpiredToken() throws Exception {
        Instant past = Instant.now().minusSeconds(600);
        String token = idp.token(claims -> claims.subject("alice").audience(Collections.singletonList("orders-service")).claim("scope", "orders.read")
                .issuedAt(past).expiresAt(past.plusSeconds(300)));
        mvc.perform(get("/orders").header("Authorization", "Bearer " + token)).andExpect(status().isUnauthorized());
    }

    @Test
    void refusesATokenWithoutTheScope() throws Exception {
        String token = idp.token("alice", "orders-service", "orders.write");
        mvc.perform(get("/orders").header("Authorization", "Bearer " + token)).andExpect(status().isForbidden());
    }
}
```

`application.yml` of the application has the production values, which the test keeps:

```yaml
spring:
  security:
    oauth2:
      resourceserver:
        jwt:
          issuer-uri: https://idp.example.com/realms/shop
          audiences: orders-service
```

Rules:

- One test for each check: another audience, another issuer, another key, expired, and a missing scope or role. Each must
  be refused. Without them, removing a validator breaks nothing.
- Keep the identity provider `static`, for the whole test class: the application context reads its URL once.
- Expire tokens more than 60 seconds in the past. The decoder allows 60 seconds of clock skew.
- With `@SpringBootTest(webEnvironment = RANDOM_PORT)`, send the same tokens with a `RestClient` or `WebTestClient`.

## Calls to other services

To test the token requests of client credentials or token exchange, serve the token endpoint and the other service
with WireMock, see wiremock-code: answer the token request with a token of `TestIdentityProvider`, and check the form
parameters of the token request (`grant_type`, `subject_token`, `audience`) and the `Authorization` header that reaches
the other service. Set `token-uri` of the provider to WireMock, not `issuer-uri`, so that no discovery is needed.

## Traps

| Trap | What happens | Tested on |
|---|---|---|
| A token that expired 30 seconds ago | Accepted: 60 seconds of clock skew. 90 seconds ago is refused | Boot 3.5, Boot 4.2 |
| A token signed with an EC key (`ES256`) | 401: the decoder of Spring Boot accepts only `RS256` unless `jws-algorithms` names more | Boot 3.5, Boot 4.2 |
| A token without `kid` | Accepted when one key of the JWK Set fits | Boot 3.5, Boot 4.2 |
| `jwt()` with another issuer and audience | 200: nothing is checked | Boot 3.5, Boot 4.2 |
| `jwt()` without authorities | 403 for a rule on another scope: its only authority is `SCOPE_read` | Boot 3.5, Boot 4.2 |
