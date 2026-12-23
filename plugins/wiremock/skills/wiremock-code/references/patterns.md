# WireMock test patterns

The test of this skill runs each Java and Kotlin block that starts with `// wiremock: 3` on WireMock 3.13.3 and
4.0.0-beta.47, and the Spring Boot block with Maven on Spring Boot 3.5 and 4.2.

## A client test in Java

The client is in the same file, so that the example runs as it is.

```java
// wiremock: 3
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Optional;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.junit.jupiter.api.Assertions.assertEquals;

class UserClientTest {

    @RegisterExtension
    static WireMockExtension userService = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .failOnUnmatchedRequests(true)
            .build();

    UserClient client = new UserClient(userService.baseUrl());

    @Test
    void findsUser() throws Exception {
        userService.stubFor(get(urlPathEqualTo("/users/1"))
                .withHeader("Accept", equalTo("application/json"))
                .willReturn(okJson("""
                        {"id": 1, "name": "Ada"}""")));

        assertEquals(Optional.of("{\"id\": 1, \"name\": \"Ada\"}"), client.find(1));
    }

    @Test
    void returnsNothingForUnknownUser() throws Exception {
        userService.stubFor(get(urlPathEqualTo("/users/2")).willReturn(notFound()));

        assertEquals(Optional.empty(), client.find(2));
    }
}

class UserClient {
    private final HttpClient http = HttpClient.newHttpClient();
    private final String baseUrl;

    UserClient(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    Optional<String> find(long id) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(baseUrl + "/users/" + id)).header("Accept", "application/json").build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        return response.statusCode() == 404 ? Optional.empty() : Optional.of(response.body());
    }
}
```

- `failOnUnmatchedRequests(true)` makes a request without a stub fail the test. That is why the second test stubs the 404:
  the stub says that the test expects it.
- `WireMockExtension` resets stubs and requests before each test.
- With several remote services, register one extension per service.
- `@WireMockTest` is shorter, but it cannot fail on unmatched requests. Use it only when every call is verified.

## The same test in Kotlin

```kotlin
// wiremock: 3
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.notFound
import com.github.tomakehurst.wiremock.client.WireMock.okJson
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig
import com.github.tomakehurst.wiremock.junit5.WireMockExtension
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

class UserClientTest {
    companion object {
        @JvmField
        @RegisterExtension
        val userService: WireMockExtension = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .failOnUnmatchedRequests(true)
            .build()
    }

    private val client = UserClient(userService.baseUrl())

    @Test
    fun `finds a user`() {
        userService.stubFor(
            get(urlPathEqualTo("/users/1"))
                .withHeader("Accept", equalTo("application/json"))
                .willReturn(okJson("""{"id": 1, "name": "Ada"}""")),
        )

        assertEquals("""{"id": 1, "name": "Ada"}""", client.find(1))
    }

    @Test
    fun `returns nothing for an unknown user`() {
        userService.stubFor(get(urlPathEqualTo("/users/2")).willReturn(notFound()))

        assertEquals(null, client.find(2))
    }
}

class UserClient(private val baseUrl: String) {
    private val http = HttpClient.newHttpClient()

    fun find(id: Long): String? {
        val request = HttpRequest.newBuilder(URI.create("$baseUrl/users/$id")).header("Accept", "application/json").build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        return if (response.statusCode() == 404) null else response.body()
    }
}
```

## Failure paths

```java
// wiremock: 3
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class OrderServiceFailureTest {

    @RegisterExtension
    static WireMockExtension orders = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .failOnUnmatchedRequests(true)
            .build();

    HttpClient http = HttpClient.newHttpClient();

    HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create(orders.baseUrl() + path));
    }

    @Test
    void slowAnswerHitsTheTimeout() {
        orders.stubFor(get("/orders/1").willReturn(okJson("{}").withFixedDelay(2_000)));

        assertThrows(HttpTimeoutException.class, () -> send(request("/orders/1").timeout(Duration.ofMillis(200))));
    }

    @Test
    void brokenConnection() {
        orders.stubFor(get("/orders/1").willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));

        assertThrows(IOException.class, () -> send(request("/orders/1")));
    }

    @Test
    void secondAttemptSucceeds() throws Exception {
        orders.stubFor(get("/orders/1").inScenario("retry").whenScenarioStateIs(STARTED)
                .willReturn(serviceUnavailable()).willSetStateTo("recovered"));
        orders.stubFor(get("/orders/1").inScenario("retry").whenScenarioStateIs("recovered")
                .willReturn(okJson("{\"id\": 1}")));

        assertEquals(503, send(request("/orders/1")).statusCode());
        assertEquals(200, send(request("/orders/1")).statusCode());
    }

    @Test
    void createsTheOrderOnce() throws Exception {
        orders.stubFor(post(urlPathEqualTo("/orders"))
                .withRequestBody(equalToJson("""
                        {"item": "book"}""", false, true))
                .willReturn(created()));

        send(request("/orders").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"item\": \"book\", \"quantity\": 1}")));

        orders.verify(exactly(1), postRequestedFor(urlPathEqualTo("/orders")));
    }
}
```

- `withFixedDelay` needs a client timeout below the delay. Without a timeout in the client, the test only gets slower.
- A scenario returns one answer per state. Use it to test retries, and check the number of calls with `verify`.
- `equalToJson(json, false, true)` ignores fields that the stub does not name, but not a different array order. The
  second argument, `ignoreArrayOrder`, allows that.

## Response templates

```java
// wiremock: 3
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.junit.jupiter.api.Assertions.assertEquals;

class TemplateTest {

    @RegisterExtension
    static WireMockExtension service = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .failOnUnmatchedRequests(true)
            .build();

    @Test
    void echoesThePath() throws Exception {
        service.stubFor(get(urlPathMatching("/users/[0-9]+"))
                .willReturn(ok("{{request.path.[1]}}").withTransformers("response-template")));

        var response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(service.baseUrl() + "/users/42")).build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals("42", response.body());
    }
}
```

Since WireMock 3, templates work for each stub with `withTransformers("response-template")`, and for all stubs with
`wireMockConfig().globalTemplating(true)`. Without either, the answer is the template text. On WireMock 2, register the
transformer first: `wireMockConfig().extensions(new ResponseTemplateTransformer(false))`.

## Spring Boot with wiremock-spring-boot

`org.wiremock.integrations:wiremock-spring-boot` starts one WireMock server per `@ConfigureWireMock` and sets its URL in a
property before Spring creates the beans. It works with Spring Boot 3.5 and 4.2.

```java
// wiremock-spring-boot
package demo;

import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;
import org.wiremock.spring.ConfigureWireMock;
import org.wiremock.spring.EnableWireMock;
import org.wiremock.spring.InjectWireMock;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.junit.jupiter.api.Assertions.assertEquals;

@SpringBootTest(classes = UserServiceTest.Clients.class)
@EnableWireMock(@ConfigureWireMock(name = "user-service", baseUrlProperties = "user-service.url"))
class UserServiceTest {

    @Configuration
    static class Clients {
        @Bean
        RestClient userClient(@Value("${user-service.url}") String url) {
            return RestClient.create(url);
        }
    }

    @InjectWireMock("user-service")
    WireMockServer userService;

    @Autowired
    RestClient userClient;

    @AfterEach
    void noUnmatchedRequests() {
        userService.checkForUnmatchedRequests();
    }

    @Test
    void findsUser() {
        userService.stubFor(get(urlPathEqualTo("/users/1")).willReturn(okJson("""
                {"id": 1, "name": "Ada"}""")));

        assertEquals("{\"id\": 1, \"name\": \"Ada\"}", userClient.get().uri("/users/1").retrieve().body(String.class));
        userService.verify(exactly(1), getRequestedFor(urlPathEqualTo("/users/1")));
    }
}
```

- In the application, the `RestClient` bean reads the same property, `user-service.url`. The test does not replace any
  bean.
- `wiremock-spring-boot` does not fail on unmatched requests. `checkForUnmatchedRequests()` after each test does.
- Without `@ConfigureWireMock`, it sets `wiremock.server.baseUrl` and `wiremock.server.port`.
- Stubs and requests are reset between tests, and the static `stubFor` talks to the server.
