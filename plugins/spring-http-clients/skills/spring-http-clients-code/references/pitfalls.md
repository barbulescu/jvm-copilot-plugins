# HTTP client pitfalls

Each row was tested on the versions in the last column. Boot 3.5 is Spring Boot 3.5.16 with Spring Framework 6.2.19,
Boot 4.2 is Spring Boot 4.2.1 with Spring Framework 7.1.1.

| Pitfall | What happens | Fix | Tested on |
|---|---|---|---|
| A client from `RestClient.create()`, `RestClient.builder()` or `new RestTemplate()` | It ignores `spring.http.clients.read-timeout` and has no read timeout: a call to a server that does not answer waits for as long as the server takes, and holds the thread | Inject the `RestClient.Builder` of Spring Boot | Boot 3.5, 4.2 |
| Redirects with `RestClient.create()` | Without another HTTP library on the class path it uses the JDK client, which does not follow redirects: the call returns the `302` without an error, and `body()` is empty. The builder of Spring Boot follows them | Inject the `RestClient.Builder` of Spring Boot | Boot 3.5, 4.2 |
| `retrieve()` without `body()`, `toEntity()` or `toBodilessEntity()` | Nothing is sent, and there is no error: `client.post().uri("/orders").body(order).retrieve();` does nothing | End each request with a terminal call | Boot 3.5, 4.2 |
| Values concatenated into the URI | `uri(base + "/search?q=" + "a&b")` sends `q=a&b`: the server sees `q=a` and a second parameter `b`. A template sends `q=a%26b` | `uri("/search?q={q}", value)` | Boot 3.5, 4.2 |
| A plus sign in `queryParam` | `uri(b -> b.path("/echo").queryParam("q", "1+1").build())` sends `q=1+1`, and Spring MVC reads `1 1`. A template sends `q=1%2B1` | `queryParam("q", "{q}").build(value)`, or `uri("/echo?q={q}", value)` | Boot 3.5, 4.2 |
| A plus sign in a `RestTemplate` URI variable | `getForObject("/echo?q={q}", String.class, "1+1")` sends `q=1+1`, and the server reads `1 1`. `RestClient` sends `q=1%2B1` with the same template | Move to `RestClient`, or encode the value | Boot 3.5, 4.2 |
| Apache HttpClient 5 on the class path | Spring Boot uses it, and its pool keeps at most 5 connections per host: 20 calls in parallel to one host take 4 times as long as one call. With the JDK client they take as long as one | A `ClientHttpRequestFactoryBuilder` bean: `ClientHttpRequestFactoryBuilder.httpComponents().withConnectionManagerCustomizer(pool -> pool.setMaxConnPerRoute(50).setMaxConnTotal(200))`. Or `spring.http.clients.imperative.factory=jdk` (`spring.http.client.factory` on 3.5) | Boot 3.5, 4.2 |
| Exception messages in the logs | The message of `HttpClientErrorException` contains the response body: `404 Not Found: "{"error":"none"}"`. Logging it writes what the server answered, personal data included | Log the status, `getStatusCode()`, and read the body only where it is needed | Boot 3.5, 4.2 |
| `block()` inside a `WebClient` operator | `map(first -> web.get()...block())` fails with `block()/blockFirst()/blockLast() are blocking, which is not supported in thread` | `flatMap` | Boot 3.5, 4.2 |
| An `ObjectMapper` bean built with `new ObjectMapper()` | It replaces the one of Spring Boot in the clients, with its defaults: an unknown field in a response fails with `UnrecognizedPropertyException`, so a new field on the server breaks every client | Customize the mapper of Spring Boot with `spring.jackson.*` properties or a `Jackson2ObjectMapperBuilderCustomizer` bean. On Spring Boot 4 see the `spring-http-clients-upgrade` skill | Boot 3.5 |
| Retries | A retry of a `POST` can create the resource twice when the first answer was lost | Retry `GET`, `PUT` and `DELETE`, or a `POST` with an idempotency key | Rule |
