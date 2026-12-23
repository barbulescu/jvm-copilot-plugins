# Observability pitfalls

Each row was tested on the versions in the last column. Boot 3.5 is Spring Boot 3.5.16 with Micrometer 1.15.12,
Micrometer Tracing 1.5.12 and OpenTelemetry 1.49.0, Boot 4.2 is Spring Boot 4.2.1 with Micrometer 1.18.1, Micrometer
Tracing 1.8.1 and OpenTelemetry 1.68.0.

| Pitfall | What happens | Fix | Tested on |
|---|---|---|---|
| `@Observed` without `management.observations.annotations.enabled=true` | Nothing: no timer, no span, and no error | `management.observations.annotations.enabled=true`, with AspectJ: `spring-boot-starter-aspectj`, on Spring Boot 3.5 `spring-boot-starter-aop` | Boot 3.5, 4.2 |
| The default sampling | `management.tracing.sampling.probability` is `0.1`: about 1 request in 10 has a trace, the others have no span | `management.tracing.sampling.probability=1.0`, or a lower value chosen for the volume | Boot 3.5, 4.2 |
| A URI built by concatenation: `uri("/items/" + id)` | Each URI is a value of the `uri` tag of `http.client.requests`, and a time series. After 100 values Spring Boot logs `Reached the maximum number of 'uri' tags for 'http.client.requests'. Are you using 'uriVariables'?` and records no new value, not even `/items/{id}` | A URI template: `uri("/items/{id}", id)` gives one value, `/items/{id}` | Boot 3.5, 4.2 |
| An HTTP client built with `RestClient.create()` or `new RestTemplate()` | No `http.client.requests` metric and no `traceparent` header: the trace stops at this call | Build the client from the `RestClient.Builder` or `RestTemplateBuilder` of Spring Boot | Boot 3.5, 4.2 |
| Work on another thread, such as `applicationTaskExecutor.submit(...)` | The task has no current span: its spans and its logs belong to no trace | A `ContextPropagatingTaskDecorator` bean: Spring Boot applies it to its executors | Boot 3.5, 4.2 |
| A service downstream that reads only B3 headers | Spring Boot sends only `traceparent`, and the service downstream starts a new trace | `management.tracing.propagation.produce=w3c,b3_multi` sends `traceparent` and the `X-B3-*` headers, `w3c,b3` sends `traceparent` and the single `b3` header | Boot 3.5, 4.2 |
| An ID as a low cardinality key value: `lowCardinalityKeyValue("user.id", id)` | Each value is a new timer: 50 users, 50 timers, and in the backend 50 time series to store | `highCardinalityKeyValue("user.id", id)`: the value goes to the span, and the metric keeps one timer | Boot 3.5, 4.2 |
| A custom `logging.pattern.console` | The log lines have no trace ID and no span ID anymore | Add `%correlationId` to the pattern: it writes `[<trace ID>-<span ID>] ` | Boot 3.5, 4.2 |
| A `@SpringBootTest` that should export spans or metrics | Spring Boot turns the export off in tests: no span reaches the collector, and there is no `PrometheusMeterRegistry`, only the in-memory registry | `@AutoConfigureTracing` and `@AutoConfigureMetrics` on Spring Boot 4, `@AutoConfigureObservability` on Spring Boot 3.5 | Boot 3.5, 4.2 |
