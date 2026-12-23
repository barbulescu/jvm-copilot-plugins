# From RestTemplate and Feign to RestClient

`RestClient` comes with Spring Framework 6.1, in Spring Boot 3.2. `RestTemplate` is deprecated for removal from Spring
Framework 7.1, in Spring Boot 4.2, and so is the `RestTemplateBuilder` of Spring Boot.

## RestTemplate

Move in two steps. First the calls: `RestClient.create(restTemplate)` gives a `RestClient` with the request factory,
the interceptors and the converters of an existing `RestTemplate`, so each class can move on its own. Then the setup:
build the clients from the `RestClient.Builder` of Spring Boot, and remove the `RestTemplate` beans.

| `RestTemplate` | `RestClient` |
|---|---|
| `getForObject(url, Quote.class, vars)` | `get().uri(url, vars).retrieve().body(Quote.class)` |
| `getForEntity(url, Quote.class, vars)` | `get().uri(url, vars).retrieve().toEntity(Quote.class)` |
| `postForObject(url, body, Quote.class)` | `post().uri(url).body(body).retrieve().body(Quote.class)` |
| `postForLocation(url, body)` | `post().uri(url).body(body).retrieve().toBodilessEntity().getHeaders().getLocation()` |
| `put(url, body)`, `delete(url)` | `put().uri(url).body(body).retrieve().toBodilessEntity()`, `delete().uri(url).retrieve().toBodilessEntity()` |
| `exchange(url, HttpMethod.GET, new HttpEntity<>(headers), new ParameterizedTypeReference<List<Quote>>() {})` | `get().uri(url).headers(h -> h.addAll(headers)).retrieve().body(new ParameterizedTypeReference<List<Quote>>() {})` |
| `RestTemplateBuilder` | `RestClient.Builder` |
| `rootUri(url)` | `baseUrl(url)` |
| `setConnectTimeout`, `setReadTimeout` on the builder | `spring.http.clients.connect-timeout` and `read-timeout`, or `requestFactory(...)` on the builder |
| `errorHandler(handler)` | `defaultStatusHandler(handler)`, or `onStatus` per call |
| `additionalInterceptors(interceptor)` | `requestInterceptor(interceptor)` |
| `@RestClientTest` with `MockRestServiceServer` | The same: it binds to the `RestClient.Builder` too |

The Spring Framework reference has the full table, in the section "Migrating to RestClient".

### Behaves differently

| Change | What happens | Tested on |
|---|---|---|
| A plus sign in a URI variable | `RestTemplate` sends `getForObject("/echo?q={q}", String.class, "1+1")` as `q=1+1`, and Spring MVC reads `1 1`. `RestClient` sends `q=1%2B1`, also when it is created with `RestClient.create(restTemplate)`, and Spring MVC reads `1+1`. A server that worked around the old encoding now gets something else | Boot 3.5, 4.2 |
| Errors | The same exceptions: `HttpClientErrorException` and `HttpServerErrorException`, with their subclasses | Boot 3.5, 4.2 |

An example of both clients against one fake server:

```java
// spring-http-clients: 3.5
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class PriceMigrationTest {
    @Test
    void bothClientsReadTheSamePrice() {
        RestTemplate template = new RestTemplate();
        MockRestServiceServer templateServer = MockRestServiceServer.bindTo(template).build();
        templateServer.expect(once(), requestTo("https://prices.example/prices/ACME"))
                .andRespond(withSuccess("{\"symbol\":\"ACME\",\"cents\":1250}", MediaType.APPLICATION_JSON));

        RestClient.Builder builder = RestClient.builder().baseUrl("https://prices.example");
        MockRestServiceServer clientServer = MockRestServiceServer.bindTo(builder).build();
        clientServer.expect(once(), requestTo("https://prices.example/prices/ACME"))
                .andRespond(withSuccess("{\"symbol\":\"ACME\",\"cents\":1250}", MediaType.APPLICATION_JSON));

        Price before = new TemplatePrices(template).price("ACME");
        Price after = new ClientPrices(builder.build()).price("ACME");

        assertThat(after).isEqualTo(before).isEqualTo(new Price("ACME", 1250));
        templateServer.verify();
        clientServer.verify();
    }
}

record Price(String symbol, long cents) {
}

class TemplatePrices {
    private final RestTemplate template;

    TemplatePrices(RestTemplate template) {
        this.template = template;
    }

    Price price(String symbol) {
        return template.getForObject("https://prices.example/prices/{symbol}", Price.class, symbol);
    }
}

class ClientPrices {
    private final RestClient client;

    ClientPrices(RestClient client) {
        this.client = client;
    }

    Price price(String symbol) {
        return client.get().uri("/prices/{symbol}", symbol).retrieve().body(Price.class);
    }
}
```

## Spring Cloud OpenFeign

Spring Cloud OpenFeign is feature-complete: it gets bug fixes, and its documentation suggests HTTP service clients
instead. An HTTP interface is the same idea, with the annotations of Spring:

| Feign | HTTP interface |
|---|---|
| `@FeignClient(name = "stock", url = "${stock.url}")` | `@HttpExchange` on the interface, `@ImportHttpServices(group = "stock", types = StockApi.class)`, and `spring.http.serviceclient.stock.base-url` (Spring Boot 4) |
| `@EnableFeignClients` | `@ImportHttpServices`, or `HttpServiceProxyFactory` on Spring Boot 3 |
| `@GetMapping`, `@PostMapping` on the methods | `@GetExchange`, `@PostExchange` |
| `@PathVariable`, `@RequestParam`, `@RequestHeader`, `@RequestBody` | The same annotations |
| `spring.cloud.openfeign.client.config.stock.read-timeout` | `spring.http.serviceclient.stock.read-timeout` |
| `RequestInterceptor`, `ErrorDecoder` | A `RestClientHttpServiceGroupConfigurer` bean, which sets `requestInterceptor` and `defaultStatusHandler` on the builder of each group |
| `Retryer` | `@Retryable` of Spring Framework 7, with `@EnableResilientMethods`, on the method that calls the client |
| A fallback | A `try` and `catch` in the caller |

An example with a group, its properties, and a status handler for the group:

```java
// spring-http-clients: 4.0
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatusCode;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.client.support.RestClientHttpServiceGroupConfigurer;
import org.springframework.web.service.annotation.GetExchange;
import org.springframework.web.service.annotation.HttpExchange;
import org.springframework.web.service.registry.ImportHttpServices;

import java.util.List;

import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.notFound;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
class InventoryApiTest {
    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

    @DynamicPropertySource
    static void urls(DynamicPropertyRegistry registry) {
        registry.add("spring.http.serviceclient.inventory.base-url", wireMock::baseUrl);
    }

    @Autowired
    InventoryApi inventory;

    @Test
    void searchesWithQueryParameters() {
        wireMock.stubFor(get(urlEqualTo("/items?warehouse=north&tag=a%2Bb")).willReturn(okJson("[{\"sku\":\"S-1\",\"count\":2}]")));

        assertThat(inventory.search("north", "a+b")).containsExactly(new Item("S-1", 2));
    }

    @Test
    void aMissingItemIsTheExceptionOfTheGroup() {
        wireMock.stubFor(get("/items/S-9").willReturn(notFound()));

        assertThatThrownBy(() -> inventory.item("S-9")).isInstanceOf(ItemNotFoundException.class);
    }
}

record Item(String sku, int count) {
}

class ItemNotFoundException extends RuntimeException {
    ItemNotFoundException(String message) {
        super(message);
    }
}

@HttpExchange("/items")
interface InventoryApi {
    @GetExchange
    List<Item> search(@RequestParam String warehouse, @RequestParam String tag);

    @GetExchange("/{sku}")
    Item item(@PathVariable String sku);
}

@Configuration(proxyBeanMethods = false)
@ImportHttpServices(group = "inventory", types = InventoryApi.class)
class InventoryConfiguration {
    @Bean
    RestClientHttpServiceGroupConfigurer inventoryErrors() {
        return groups -> groups.filterByName("inventory").forEachClient((group, builder) -> builder
                .defaultStatusHandler(HttpStatusCode::is4xxClientError, (request, response) -> {
                    throw new ItemNotFoundException(request.getURI().getPath());
                }));
    }
}
```
