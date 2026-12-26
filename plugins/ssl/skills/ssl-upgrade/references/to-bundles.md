# From legacy SSL code to bundles

Each section moves one kind of legacy setup. The bundles and the tests follow the `ssl-code` skill.

## Trust-all code

| Legacy code | What it does | Replace with |
|---|---|---|
| An `X509TrustManager` with empty `checkServerTrusted` | Accepts every certificate, also one of an attacker | A bundle with a truststore of your CA |
| `TrustAllStrategy`, `TrustSelfSignedStrategy` (Apache HttpClient) | The same | A bundle with a truststore that holds the self-signed certificate or its CA |
| `NoopHostnameVerifier`, `ALLOW_ALL_HOSTNAME_VERIFIER`, `(host, session) -> true` | Accepts a valid certificate for any other host | A server certificate whose SAN names the host; the default host name check |
| `InsecureTrustManagerFactory` (Netty) | Accepts every certificate | `WebClientSsl` with a bundle |
| `HttpsURLConnection.setDefaultSSLSocketFactory` or `setDefaultHostnameVerifier` | Changes TLS for every connection of the JVM | A bundle for the one client that needs it |
| A `RestTemplate` or `RestClient` on an `SSLContext` built in code | Its own keystore and truststore loading, often with a password in the code | `RestClientSsl` or `spring.http.clients.ssl.bundle` |

Trust-all code is often there because the certificate did not fit: a self-signed certificate, a missing intermediate CA,
or a host name that is not in the SAN. Find out which one with `keytool -printcert -sslserver host:port`, and fix the
certificate or the truststore, not the check.

Code that needs an `SSLContext` of its own, such as a client library without Spring support, takes it from the bundle:

```java
// ssl: 3.5
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.stereotype.Component;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;

@Component
class GatewayClient {
    private final HttpClient http;
    private final URI base;

    GatewayClient(SslBundles bundles, @Value("${gateway.url}") String url) {
        SslBundle bundle = bundles.getBundle("inventory");
        this.http = HttpClient.newBuilder().sslContext(bundle.createSslContext()).build();
        this.base = URI.create(url);
    }

    String whoAmI() throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(base.resolve("/whoami")).build();
        return http.send(request, HttpResponse.BodyHandlers.ofString()).body();
    }
}

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
class GatewayClientTest {
    static final int PORT = freePort();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("server.port", () -> PORT);
        registry.add("gateway.url", () -> "https://localhost:" + PORT);
    }

    @Autowired
    GatewayClient gateway;

    @Test
    void sendsTheCertificateOfTheBundle() throws Exception {
        assertThat(gateway.whoAmI()).isEqualTo("CN=orders-service");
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

`createSslContext()` holds the keys and the CAs. The protocols and ciphers of the bundle's `options` are in
`getOptions()`: set them on the `SSLParameters` of the client if the bundle has them.

## `server.ssl` stores

The server keeps its certificate, and gains the reload of the bundle. Each `server.ssl` property has its place in a
bundle:

| `server.ssl` | Bundle |
|---|---|
| `server.ssl.key-store` | `spring.ssl.bundle.jks.server.keystore.location` |
| `server.ssl.key-store-password` | `spring.ssl.bundle.jks.server.keystore.password` |
| `server.ssl.key-store-type` | `spring.ssl.bundle.jks.server.keystore.type` |
| `server.ssl.key-alias` | `spring.ssl.bundle.jks.server.key.alias` |
| `server.ssl.key-password` | `spring.ssl.bundle.jks.server.key.password` |
| `server.ssl.trust-store` | `spring.ssl.bundle.jks.server.truststore.location` |
| `server.ssl.trust-store-password` | `spring.ssl.bundle.jks.server.truststore.password` |
| `server.ssl.trust-store-type` | `spring.ssl.bundle.jks.server.truststore.type` |
| `server.ssl.certificate` | `spring.ssl.bundle.pem.server.keystore.certificate` |
| `server.ssl.certificate-private-key` | `spring.ssl.bundle.pem.server.keystore.private-key` |
| `server.ssl.trust-certificate` | `spring.ssl.bundle.pem.server.truststore.certificate` |
| `server.ssl.protocol` | `spring.ssl.bundle.jks.server.protocol` |
| `server.ssl.enabled-protocols` | `spring.ssl.bundle.jks.server.options.enabled-protocols` |
| `server.ssl.ciphers` | `spring.ssl.bundle.jks.server.options.ciphers` |

Then set `server.ssl.bundle: server`, and remove every `server.ssl` property of the left column in the same commit:
with both, the server takes the bundle and ignores the rest without a warning. `server.ssl.client-auth` stays as it is.

## The SSL properties of the libraries

| Legacy properties | Bundle |
|---|---|
| `spring.kafka.ssl.key-store-location`, `key-store-password`, `trust-store-location`, `trust-store-password` | `spring.kafka.ssl.bundle`, and keep `spring.kafka.security.protocol: SSL` |
| `spring.kafka.producer.ssl.*`, `consumer.ssl.*`, `admin.ssl.*`, `streams.ssl.*` | `spring.kafka.producer.ssl.bundle` and the like |
| `spring.rabbitmq.ssl.key-store`, `trust-store` and their passwords | `spring.rabbitmq.ssl.bundle` |
| `spring.data.redis.ssl.enabled: true` with `javax.net.ssl.*` | `spring.data.redis.ssl.bundle` |

A Kafka bundle without `security.protocol: SSL` leaves the clients on `PLAINTEXT`; the legacy properties had the same
need, so keep the line.

## `javax.net.ssl` system properties

`-Djavax.net.ssl.trustStore` and `-Djavax.net.ssl.keyStore` change the default of the whole JVM. A client with a
bundle ignores them: it uses only the stores of its bundle. Move each client to a bundle, then check what still uses the
default, such as JDBC drivers, mail and calls to public services, before you remove the properties. A truststore in the
system properties that holds only your CA breaks the calls to public services; the bundle for the internal CA lets the
JVM default go back to the CAs of the JDK.
