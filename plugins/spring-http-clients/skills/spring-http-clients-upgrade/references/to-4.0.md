# HTTP clients from Spring Boot 3.5 to 4.x

Spring Boot 4.0 brings Spring Framework 7.0 and Jackson 3, and moves the HTTP clients to their own modules. Spring
Boot 4.2 brings Spring Framework 7.1, which deprecates `RestTemplate` for removal.

## Dependencies

| What the code uses | Spring Boot 3.5 | Spring Boot 4 |
|---|---|---|
| The `RestClient.Builder` and `RestTemplateBuilder` beans, `@ImportHttpServices` groups | `spring-boot-starter-web` | `spring-boot-starter-restclient` |
| The `WebClient.Builder` bean | `spring-boot-starter-webflux` | `spring-boot-starter-webclient` |
| `@RestClientTest`, `MockServerRestClientCustomizer` | `spring-boot-starter-test` | `spring-boot-starter-restclient-test` |

## Properties

The old names are only metadata in Spring Boot 4: the clients ignore them.

| Spring Boot 3.5 | Spring Boot 4 |
|---|---|
| `spring.http.client.connect-timeout` | `spring.http.clients.connect-timeout` |
| `spring.http.client.read-timeout` | `spring.http.clients.read-timeout` |
| `spring.http.client.redirects` | `spring.http.clients.redirects` |
| `spring.http.client.ssl.bundle` | `spring.http.clients.ssl.bundle` |
| `spring.http.client.factory` | `spring.http.clients.imperative.factory` |
| `spring.http.reactiveclient.connect-timeout` | `spring.http.clients.connect-timeout` |
| `spring.http.reactiveclient.read-timeout` | `spring.http.clients.read-timeout` |
| `spring.http.reactiveclient.connector` | `spring.http.clients.reactive.connector` |

## New packages

| Spring Boot 3.5 | Spring Boot 4 | Module |
|---|---|---|
| `org.springframework.boot.web.client.RestTemplateBuilder` | `org.springframework.boot.restclient.RestTemplateBuilder` | `spring-boot-restclient` |
| `org.springframework.boot.web.client.RestTemplateCustomizer` | `org.springframework.boot.restclient.RestTemplateCustomizer` | `spring-boot-restclient` |
| `org.springframework.boot.web.client.RestClientCustomizer` | `org.springframework.boot.restclient.RestClientCustomizer` | `spring-boot-restclient` |
| `org.springframework.boot.autoconfigure.web.client.RestClientSsl` | `org.springframework.boot.restclient.autoconfigure.RestClientSsl` | `spring-boot-restclient` |
| `org.springframework.boot.web.reactive.function.client.WebClientCustomizer` | `org.springframework.boot.webclient.WebClientCustomizer` | `spring-boot-webclient` |
| `org.springframework.boot.autoconfigure.http.client.HttpClientProperties` | `org.springframework.boot.http.client.autoconfigure.HttpClientProperties` | `spring-boot-http-client` |
| `org.springframework.boot.test.autoconfigure.web.client.RestClientTest` | `org.springframework.boot.restclient.test.autoconfigure.RestClientTest` | `spring-boot-restclient-test` |
| `org.springframework.boot.test.autoconfigure.web.client.AutoConfigureMockRestServiceServer` | `org.springframework.boot.restclient.test.autoconfigure.AutoConfigureMockRestServiceServer` | `spring-boot-restclient-test` |
| `org.springframework.boot.test.web.client.MockServerRestClientCustomizer` | `org.springframework.boot.restclient.test.MockServerRestClientCustomizer` | `spring-boot-restclient-test` |

`ClientHttpRequestFactoryBuilder`, `HttpRedirects` and `HttpClientSettings` keep their package,
`org.springframework.boot.http.client`.

## Does not compile

| Spring Boot 3.5 | Spring Boot 4 |
|---|---|
| `ClientHttpRequestFactorySettings` | `HttpClientSettings`, which Spring Boot 3.5 has too |
| `org.springframework.boot.autoconfigure.http.HttpMessageConverters` | A `ClientHttpMessageConvertersCustomizer` bean for the clients and a `ServerHttpMessageConvertersCustomizer` bean for the server. Spring Boot 4.0 still has `HttpMessageConverters`, deprecated, in `org.springframework.boot.http.converter.autoconfigure`, and 4.2 removes it |

## Behaves differently

| Change | What happens | Fix | Tested on |
|---|---|---|---|
| `spring.http.client.read-timeout` on Spring Boot 4 | Ignored, with no warning: the clients have no read timeout, and a slow server holds the thread | The names of the table above. `spring-boot-properties-migrator` maps the old names at startup and logs `The use of configuration keys that have been renamed was found in the environment` | Boot 3.5, 4.2 |
| `spring-boot-starter-web` without `spring-boot-starter-restclient` | The context does not start: `No qualifying bean of type 'org.springframework.web.client.RestClient$Builder'` | `spring-boot-starter-restclient` | Boot 3.5, 4.2 |
| `spring-boot-starter-webflux` without `spring-boot-starter-webclient` | The context does not start: `No qualifying bean of type 'org.springframework.web.reactive.function.client.WebClient$Builder'` | `spring-boot-starter-webclient` | Boot 3.5, 4.2 |
| A Jackson 2 `ObjectMapper` bean | Spring Boot 3.5 uses it for the JSON of the clients. Spring Boot 4 uses Jackson 3 and ignores it: with a `SNAKE_CASE` naming strategy in the bean, the client sends `{"firstName":"Ada"}` instead of `{"first_name":"Ada"}`, and there is no error | `spring.jackson.property-naming-strategy=SNAKE_CASE` and the other `spring.jackson.*` properties, which work on both versions, or a `JsonMapperBuilderCustomizer` bean with `tools.jackson.databind.PropertyNamingStrategies` | Boot 3.5, 4.2 |
| `RestTemplate` and `RestTemplateBuilder` on Spring Boot 4.2 | Deprecated for removal: compiler warnings, and a build with `-Werror` fails | Move to `RestClient`: `references/to-rest-client.md` | Boot 4.2 |
