# SSL bundle patterns

Each example is complete, with its test. The tests start the application with mutual TLS on a free port and call its
`/whoami` endpoint, which answers with the subject of the client certificate. They use the certificates of
`certificates.md` in `src/test/resources/certs`, with a second client certificate for the rotation test:

```bash
issue client-next "CN=orders-service-next" -ext EKU=clientAuth
```

The examples need `spring-boot-starter-webmvc` and `spring-boot-starter-restclient` on Spring Boot 4
(`spring-boot-starter-web` on 3.5), `spring-boot-starter-webclient` for the `WebClient` (`spring-boot-starter-webflux`
on 3.5), and `spring-boot-starter-test`. On Spring Boot 3.5, `RestClientSsl` is in
`org.springframework.boot.autoconfigure.web.client`, `WebClientSsl` in
`org.springframework.boot.autoconfigure.web.reactive.function.client`, and the client property is
`spring.http.client.ssl.bundle`.

## The test configuration

The server requires a client certificate. `inventory` is the identity of the client, `ca` trusts the CA and nothing more.
The password is in the file because the stores are for tests only; in production it comes from the environment.

```yaml
# ssl: src/test/resources/application.yaml
server:
  ssl:
    bundle: server
    client-auth: need
spring:
  ssl:
    bundle:
      jks:
        server:
          keystore:
            location: classpath:certs/server.p12
            password: ${SSL_STORE_PASSWORD}
          truststore:
            location: classpath:certs/truststore.p12
            password: ${SSL_STORE_PASSWORD}
        inventory:
          keystore:
            location: classpath:certs/client.p12
            password: ${SSL_STORE_PASSWORD}
          truststore:
            location: classpath:certs/truststore.p12
            password: ${SSL_STORE_PASSWORD}
        ca:
          truststore:
            location: classpath:certs/truststore.p12
            password: ${SSL_STORE_PASSWORD}
# Test stores only.
SSL_STORE_PASSWORD: changeit
```

## A RestClient with a client certificate, and the server that reads it

```java
// ssl: 3.5
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.restclient.autoconfigure.RestClientSsl;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.stereotype.Component;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.security.cert.X509Certificate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Component
class InventoryClient {
    private final RestClient client;

    InventoryClient(RestClient.Builder builder, RestClientSsl ssl, @Value("${inventory.url}") String url) {
        this.client = builder.baseUrl(url).apply(ssl.fromBundle("inventory")).build();
    }

    String whoAmI() {
        return client.get().uri("/whoami").retrieve().body(String.class);
    }
}

@RestController
class WhoAmIController {
    // With client-auth: need, the chain is always there.
    @GetMapping("/whoami")
    String whoAmI(@RequestAttribute("jakarta.servlet.request.X509Certificate") X509Certificate[] chain) {
        return chain[0].getSubjectX500Principal().getName();
    }
}

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
class InventoryClientTest {
    static final int PORT = freePort();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("server.port", () -> PORT);
        registry.add("inventory.url", () -> "https://localhost:" + PORT);
    }

    @Autowired
    InventoryClient inventory;

    @Autowired
    RestClient.Builder builder;

    @Autowired
    RestClientSsl ssl;

    @Test
    void sendsItsCertificate() {
        assertThat(inventory.whoAmI()).isEqualTo("CN=orders-service");
    }

    @Test
    void aClientWithoutCertificateFailsInTheHandshake() {
        RestClient anonymous = builder.baseUrl("https://localhost:" + PORT).apply(ssl.fromBundle("ca")).build();
        assertThatThrownBy(() -> anonymous.get().uri("/whoami").retrieve().body(String.class))
                .isInstanceOf(ResourceAccessException.class);
    }

    static int freePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
```

## A client that follows its certificate when it rotates

`reload-on-update` reloads the bundle, but a client keeps the `SSLContext` it was built with. Build it again when the
bundle changes.

```java
// ssl: 3.5
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.restclient.autoconfigure.RestClientSsl;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@Component
class PartnerClient {
    private final RestClient.Builder builder;
    private final RestClientSsl ssl;
    private volatile RestClient client;

    PartnerClient(RestClient.Builder builder, RestClientSsl ssl, SslBundles bundles, @Value("${partner.url}") String url) {
        this.builder = builder.baseUrl(url);
        this.ssl = ssl;
        this.client = build(bundles.getBundle("partner"));
        bundles.addBundleUpdateHandler("partner", bundle -> this.client = build(bundle));
    }

    private RestClient build(SslBundle bundle) {
        return builder.clone().apply(ssl.fromBundle(bundle)).build();
    }

    String whoAmI() {
        return client.get().uri("/whoami").retrieve().body(String.class);
    }
}

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
class PartnerClientTest {
    static final int PORT = freePort();
    static final Path DIR = copy("certs/client.p12");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("server.port", () -> PORT);
        registry.add("partner.url", () -> "https://localhost:" + PORT);
        registry.add("spring.ssl.bundle.jks.partner.reload-on-update", () -> "true");
        registry.add("spring.ssl.bundle.jks.partner.keystore.location", () -> "file:" + DIR.resolve("partner.p12"));
        registry.add("spring.ssl.bundle.jks.partner.keystore.password", () -> "${SSL_STORE_PASSWORD}");
        registry.add("spring.ssl.bundle.jks.partner.truststore.location", () -> "classpath:certs/truststore.p12");
        registry.add("spring.ssl.bundle.jks.partner.truststore.password", () -> "${SSL_STORE_PASSWORD}");
        registry.add("spring.ssl.bundle.watch.file.quiet-period", () -> "1s");
    }

    @Autowired
    PartnerClient partner;

    @Test
    void sendsTheNewCertificateAfterTheFileChanges() throws IOException {
        assertThat(partner.whoAmI()).isEqualTo("CN=orders-service");

        Path next = DIR.resolve("next.p12");
        try (InputStream in = new ClassPathResource("certs/client-next.p12").getInputStream()) {
            Files.copy(in, next);
        }
        Files.move(next, DIR.resolve("partner.p12"), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);

        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(partner.whoAmI()).isEqualTo("CN=orders-service-next"));
    }

    static Path copy(String resource) {
        try (InputStream in = new ClassPathResource(resource).getInputStream()) {
            Path dir = Files.createTempDirectory("partner");
            Files.copy(in, dir.resolve("partner.p12"));
            return dir;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static int freePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
```

## A WebClient with a client certificate

```java
// ssl: 3.5
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webclient.autoconfigure.WebClientSsl;
import org.springframework.stereotype.Component;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;

@Component
class StockClient {
    private final WebClient client;

    StockClient(WebClient.Builder builder, WebClientSsl ssl, @Value("${stock.url}") String url) {
        this.client = builder.baseUrl(url).apply(ssl.fromBundle("inventory")).build();
    }

    Mono<String> whoAmI() {
        return client.get().uri("/whoami").retrieve().bodyToMono(String.class);
    }
}

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
class StockClientTest {
    static final int PORT = freePort();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("server.port", () -> PORT);
        registry.add("stock.url", () -> "https://localhost:" + PORT);
    }

    @Autowired
    StockClient stock;

    @Test
    void sendsItsCertificate() {
        StepVerifier.create(stock.whoAmI()).expectNext("CN=orders-service").verifyComplete();
    }

    static int freePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
```

## Every RestClient of the application with one bundle, in Kotlin

`spring.http.clients.ssl.bundle` gives the bundle to the `RestClient.Builder` of Spring Boot, so each client built from
it has the certificate.

```kotlin
// ssl: 3.5
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.stereotype.Component
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.web.client.RestClient
import org.springframework.web.client.body
import java.net.ServerSocket

@Component
class CatalogClient(builder: RestClient.Builder, @Value("\${catalog.url}") url: String) {
    private val client = builder.baseUrl(url).build()

    fun whoAmI(): String = client.get().uri("/whoami").retrieve().body<String>()!!
}

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
class CatalogClientTest(@Autowired private val catalog: CatalogClient) {
    @Test
    fun `sends its certificate`() {
        assertThat(catalog.whoAmI()).isEqualTo("CN=orders-service")
    }

    companion object {
        private val port = ServerSocket(0).use { it.localPort }

        @JvmStatic
        @DynamicPropertySource
        fun properties(registry: DynamicPropertyRegistry) {
            registry.add("server.port") { port }
            registry.add("catalog.url") { "https://localhost:$port" }
            registry.add("spring.http.clients.ssl.bundle") { "inventory" }
        }
    }
}
```

## An HTTP service group with a bundle, in Kotlin (Spring Boot 4)

```kotlin
// ssl: 4.0
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Configuration
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.web.service.annotation.GetExchange
import org.springframework.web.service.annotation.HttpExchange
import org.springframework.web.service.registry.ImportHttpServices
import java.net.ServerSocket

@HttpExchange("/whoami")
interface WhoAmIApi {
    @GetExchange
    fun whoAmI(): String
}

@Configuration(proxyBeanMethods = false)
@ImportHttpServices(group = "inventory", types = [WhoAmIApi::class])
class InventoryApiConfiguration

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
class WhoAmIApiTest(@Autowired private val api: WhoAmIApi) {
    @Test
    fun `sends the certificate of the group`() {
        assertThat(api.whoAmI()).isEqualTo("CN=orders-service")
    }

    companion object {
        private val port = ServerSocket(0).use { it.localPort }

        @JvmStatic
        @DynamicPropertySource
        fun properties(registry: DynamicPropertyRegistry) {
            registry.add("server.port") { port }
            registry.add("spring.http.serviceclient.inventory.base-url") { "https://localhost:$port" }
            registry.add("spring.http.serviceclient.inventory.ssl.bundle") { "inventory" }
        }
    }
}
```
