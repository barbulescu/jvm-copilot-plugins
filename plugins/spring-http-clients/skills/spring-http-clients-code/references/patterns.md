# HTTP client patterns

Each example is a complete test. The comment on its first line says from which Spring Boot version it works; the
examples use the packages of Spring Boot 4, and `spring-http-clients-upgrade` lists the packages of Spring Boot 3. They
need `spring-boot-starter-restclient` and `spring-boot-starter-restclient-test` on Spring Boot 4,
`spring-boot-starter-web` on Spring Boot 3, and `org.wiremock:wiremock-standalone` for the tests with WireMock.

## A client from the builder of Spring Boot

The client takes the `RestClient.Builder` of Spring Boot, its base URL from a property, and values in URI templates.
It decides what each status means: a 404 is an empty result, a 5xx is its own exception. `@RestClientTest` starts only
the client, with a `MockRestServiceServer` in place of the remote service.

```java
// spring-http-clients: 3.5
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.restclient.test.autoconfigure.RestClientTest;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withResourceNotFound;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

@RestClientTest(components = WeatherClient.class, properties = "weather.url=https://weather.example")
class WeatherClientTest {
    @Autowired
    WeatherClient weather;

    @Autowired
    MockRestServiceServer server;

    @Test
    void readsTheForecastOfACity() {
        server.expect(requestTo("https://weather.example/forecasts?city=St.%20Gallen"))
                .andRespond(withSuccess("{\"city\":\"St. Gallen\",\"celsius\":4}", MediaType.APPLICATION_JSON));

        assertThat(weather.forecast("St. Gallen")).contains(new Forecast("St. Gallen", 4));
    }

    @Test
    void anUnknownCityHasNoForecast() {
        server.expect(requestTo("https://weather.example/forecasts?city=Atlantis")).andRespond(withResourceNotFound());

        assertThat(weather.forecast("Atlantis")).isEmpty();
    }

    @Test
    void aServerErrorIsAnException() {
        server.expect(requestTo("https://weather.example/forecasts?city=Bern")).andRespond(withServerError());

        assertThatThrownBy(() -> weather.forecast("Bern")).isInstanceOf(WeatherUnavailableException.class);
    }
}

record Forecast(String city, int celsius) {
}

class WeatherUnavailableException extends RuntimeException {
    WeatherUnavailableException(String message) {
        super(message);
    }
}

@Component
class WeatherClient {
    private final RestClient client;

    WeatherClient(RestClient.Builder builder, @Value("${weather.url}") String url) {
        this.client = builder.baseUrl(url).build();
    }

    Optional<Forecast> forecast(String city) {
        try {
            return Optional.ofNullable(client.get()
                    .uri("/forecasts?city={city}", city)
                    .retrieve()
                    .onStatus(HttpStatusCode::is5xxServerError, (request, response) -> {
                        throw new WeatherUnavailableException("The weather service answered " + response.getStatusCode());
                    })
                    .body(Forecast.class));
        } catch (HttpClientErrorException.NotFound e) {
            return Optional.empty();
        }
    }
}
```

## An HTTP interface

An interface with `@HttpExchange` methods describes the remote API, and `HttpServiceProxyFactory` implements it on a
`RestClient`. The test runs against WireMock, and checks the read timeout with a slow answer.

```java
// spring-http-clients: 3.5
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.support.RestClientAdapter;
import org.springframework.web.service.annotation.GetExchange;
import org.springframework.web.service.annotation.HttpExchange;
import org.springframework.web.service.annotation.PostExchange;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;

import java.math.BigDecimal;

import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.created;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = "spring.http.clients.read-timeout=1s")
class QuoteApiTest {
    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

    @DynamicPropertySource
    static void urls(DynamicPropertyRegistry registry) {
        registry.add("quotes.url", wireMock::baseUrl);
    }

    @Autowired
    QuoteApi quotes;

    @Test
    void readsAQuote() {
        wireMock.stubFor(get("/quotes/ACME").willReturn(okJson("{\"symbol\":\"ACME\",\"price\":12.5}")));

        assertThat(quotes.quote("ACME")).isEqualTo(new Quote("ACME", new BigDecimal("12.5")));
    }

    @Test
    void sendsAQuote() {
        wireMock.stubFor(post("/quotes").willReturn(created()));

        quotes.publish(new Quote("ACME", new BigDecimal("13.0")));

        wireMock.verify(postRequestedFor(urlEqualTo("/quotes")).withRequestBody(equalToJson("{\"symbol\":\"ACME\",\"price\":13.0}")));
    }

    @Test
    void aSlowAnswerTimesOut() {
        wireMock.stubFor(get("/quotes/SLOW").willReturn(okJson("{}").withFixedDelay(3000)));

        assertThatThrownBy(() -> quotes.quote("SLOW")).isInstanceOf(ResourceAccessException.class);
    }
}

record Quote(String symbol, BigDecimal price) {
}

@HttpExchange("/quotes")
interface QuoteApi {
    @GetExchange("/{symbol}")
    Quote quote(@PathVariable String symbol);

    @PostExchange
    void publish(@RequestBody Quote quote);
}

@Configuration(proxyBeanMethods = false)
class QuoteApiConfiguration {
    @Bean
    QuoteApi quoteApi(RestClient.Builder builder, @Value("${quotes.url}") String url) {
        RestClient client = builder.baseUrl(url).build();
        return HttpServiceProxyFactory.builderFor(RestClientAdapter.create(client)).build().createClient(QuoteApi.class);
    }
}
```

## HTTP interfaces with `@ImportHttpServices`

From Spring Boot 4, `@ImportHttpServices` registers the interfaces of a group as beans, and
`spring.http.serviceclient.<group>.*` sets the base URL and the timeouts of each group. There is no factory code.

```java
// spring-http-clients: 4.0
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.service.annotation.GetExchange;
import org.springframework.web.service.annotation.HttpExchange;
import org.springframework.web.service.registry.ImportHttpServices;

import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = "spring.http.serviceclient.stock.read-timeout=1s")
class StockApiTest {
    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

    @DynamicPropertySource
    static void urls(DynamicPropertyRegistry registry) {
        registry.add("spring.http.serviceclient.stock.base-url", wireMock::baseUrl);
    }

    @Autowired
    StockApi stock;

    @Test
    void readsTheStockOfAProduct() {
        wireMock.stubFor(get("/stock/P-1").willReturn(okJson("{\"product\":\"P-1\",\"available\":3}")));

        assertThat(stock.of("P-1")).isEqualTo(new Stock("P-1", 3));
    }

    @Test
    void theGroupHasItsOwnTimeout() {
        wireMock.stubFor(get("/stock/SLOW").willReturn(okJson("{}").withFixedDelay(3000)));

        assertThatThrownBy(() -> stock.of("SLOW")).isInstanceOf(ResourceAccessException.class);
    }
}

record Stock(String product, int available) {
}

@HttpExchange("/stock")
interface StockApi {
    @GetExchange("/{product}")
    Stock of(@PathVariable String product);
}

@Configuration(proxyBeanMethods = false)
@ImportHttpServices(group = "stock", types = StockApi.class)
class HttpServicesConfiguration {
}
```

## Kotlin

`body<Forecast>()` is the Kotlin extension of `body(Class)`. A test of one client needs no Spring context:
`MockRestServiceServer.bindTo` takes the builder before the client is built.

```kotlin
// spring-http-clients: 3.5
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.test.web.client.MockRestServiceServer
import org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo
import org.springframework.test.web.client.response.MockRestResponseCreators.withResourceNotFound
import org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.RestClient
import org.springframework.web.client.body

class ForecastClientTest {
    private val builder = RestClient.builder().baseUrl("https://weather.example")
    private val server = MockRestServiceServer.bindTo(builder).build()
    private val forecasts = ForecastClient(builder.build())

    @Test
    fun `reads the forecast of a city`() {
        server.expect(requestTo("https://weather.example/forecasts?city=Z%C3%BCrich"))
            .andRespond(withSuccess("""{"city":"Zürich","celsius":3}""", MediaType.APPLICATION_JSON))

        assertThat(forecasts.forecast("Zürich")).isEqualTo(CityForecast("Zürich", 3))
    }

    @Test
    fun `an unknown city has no forecast`() {
        server.expect(requestTo("https://weather.example/forecasts?city=Atlantis")).andRespond(withResourceNotFound())

        assertThat(forecasts.forecast("Atlantis")).isNull()
    }
}

data class CityForecast(val city: String, val celsius: Int)

class ForecastClient(private val client: RestClient) {
    fun forecast(city: String): CityForecast? =
        try {
            client.get().uri("/forecasts?city={city}", city).retrieve().body<CityForecast>()
        } catch (e: HttpClientErrorException.NotFound) {
            null
        }
}
```

In the application, build the `RestClient` from the `RestClient.Builder` of Spring Boot:
`ForecastClient(builder.baseUrl(url).build())`.
