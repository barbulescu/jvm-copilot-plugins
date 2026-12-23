---
name: observability-code
description: Write, review and fix metrics, traces and log correlation in Spring Boot applications in Java and Kotlin - Micrometer meters, the Observation API and @Observed, Micrometer Tracing with OpenTelemetry or Brave, export over OTLP, to Prometheus or Zipkin, and tests of observations - with the features of the project's Spring Boot and Micrometer version (Spring Boot 3.5 to 4.2). Knows the pitfalls that lose traces or flood the metrics backend without an error, each tested on Spring Boot 3.5 and 4.2 - @Observed without its property, the default sampling of 10 percent, URIs built by concatenation, HTTP clients built without the Spring Boot builder, executors that drop the trace, services downstream that read only B3, IDs as tags, log patterns without the trace ID, tests that export nothing. Use when adding metrics or tracing, reviewing instrumentation, or when traces are missing or broken. To upgrade use observability-upgrade.
---

# Observability in Spring Boot

**Tracing samples 10 percent by default:** `management.tracing.sampling.probability` is `0.1`, so about 9 requests in
10 have no trace. **And an HTTP client built with `RestClient.create()` or `new RestTemplate()` records no metric and
sends no trace header:** the trace stops at that call. Check both first, with `references/pitfalls.md`.

## Rules

- **Instrument with the Observation API:** one `Observation` or `@Observed` gives a timer and a span. Write `Counter`
  or `Gauge` code only for values that are not the duration of some work.
- **Keep tag values bounded:** each value of a low cardinality key value is a new time series. Put IDs in
  `highCardinalityKeyValue`, which goes to the span only.
- **Build HTTP clients from the Spring Boot builder:** `RestClient.Builder`, `RestTemplateBuilder` or
  `WebClient.Builder`, and pass URI templates with variables, never a URI built by concatenation.
- **Set the sampling on purpose:** `management.tracing.sampling.probability=1.0` traces each request; lower it when
  the volume costs too much.
- **Pass the context to other threads:** a `ContextPropagatingTaskDecorator` bean for the executors of Spring Boot.
- **Send the headers that the services downstream read:** `traceparent` by default, B3 with
  `management.tracing.propagation.produce`.
- **Test observations:** `TestObservationRegistry` in unit tests; the `MeterRegistry` and an in-memory span exporter
  in a `@SpringBootTest`.

## 1. Find the setup

| What | Where |
|---|---|
| Spring Boot, Micrometer, Micrometer Tracing and OpenTelemetry versions | The parent POM, the Spring Boot plugin, or the BOM |
| The tracer | A bridge, `micrometer-tracing-bridge-otel` or `micrometer-tracing-bridge-brave`, or on Spring Boot 4 a starter |
| Where metrics and traces go | `micrometer-registry-*` dependencies, the OTLP and Zipkin properties |
| Sampling and propagation | `management.tracing.sampling.probability`, `management.tracing.propagation.*` |
| Instrumentation in the code | `ObservationRegistry`, `MeterRegistry`, `@Observed`, `@Timed`, `@Counted` |

Versions:

| Spring Boot | Micrometer | Micrometer Tracing | OpenTelemetry |
|---|---|---|---|
| 3.5 | 1.15 | 1.5 | 1.49 |
| 4.0 | 1.16 | 1.6 | 1.55 |
| 4.1 | 1.17 | 1.7 | 1.62 |
| 4.2 | 1.18 | 1.8 | 1.68 |

Dependencies:

| Goal | Spring Boot 4 | Spring Boot 3.5 |
|---|---|---|
| Traces and metrics over OTLP, with OpenTelemetry | `spring-boot-starter-opentelemetry` | `micrometer-tracing-bridge-otel`, `opentelemetry-exporter-otlp`, `micrometer-registry-otlp` |
| Traces to Zipkin, with Brave | `spring-boot-starter-zipkin` | `micrometer-tracing-bridge-brave`, `zipkin-reporter-brave` |
| `@Observed`, `@Timed`, `@Counted` | `spring-boot-starter-aspectj` | `spring-boot-starter-aop` |
| Metrics for Prometheus | `micrometer-registry-prometheus` | `micrometer-registry-prometheus` |
| Tests | `spring-boot-starter-opentelemetry-test` | `spring-boot-starter-test` |

On Spring Boot 3.5 each of them also needs `spring-boot-starter-actuator`. On Spring Boot 4 it is needed for the
endpoints, such as `/actuator/prometheus`.

Features by version:

| Feature | Spring Boot | Micrometer | Before that |
|---|---|---|---|
| The Observation API and Micrometer Tracing | 3.0 | 1.10 | Spring Cloud Sleuth |
| `@Observed`, `@Timed`, `@Counted` with `management.observations.annotations.enabled` | 3.2.3 | 1.12 | An `ObservedAspect`, `TimedAspect` or `CountedAspect` bean |
| `spring-boot-starter-opentelemetry` | 4.0 | 1.16 | The bridge and the exporter as dependencies |
| `@AutoConfigureTracing`, `@AutoConfigureMetrics` | 4.0 | 1.16 | `@AutoConfigureObservability` |

## 2. Instrument

`references/patterns.md` has complete examples in Java and Kotlin with their tests: an observation with low and high
cardinality key values, `@Observed` with its timer and span, spans sent to a collector, and meters in Kotlin.

- Work that takes time: `Observation.createNotStarted("name", registry).lowCardinalityKeyValue(...).observe(...)`, or
  `@Observed(name = ...)` on a method of a Spring bean.
- Counts and amounts: `Counter.builder("name").tag(...).register(meterRegistry)`, `DistributionSummary`, `Gauge`.
- Names: lower case, separated by dots, such as `orders.placed`. Each registry converts them to its own format.

## 3. Check the pitfalls

Read `references/pitfalls.md`. Search the code and the configuration for each one and report which apply. Each one was
tested on the versions in the last column.

## 4. Verify

- Test each observation: its name, the low cardinality key values for the metric, the high cardinality ones for the
  span.
- Follow one request across two services: the same trace ID in the logs of both.
- After a load test, count the time series in the backend: the number should not grow with the requests.

## Report

List the observations and meters you added or changed, the pitfalls you found, and what you could not check.

## Sources

- [Spring Boot: observability](https://docs.spring.io/spring-boot/reference/actuator/observability.html)
- [Spring Boot: tracing](https://docs.spring.io/spring-boot/reference/actuator/tracing.html)
- [Spring Boot: metrics](https://docs.spring.io/spring-boot/reference/actuator/metrics.html)
- [Micrometer Observation](https://docs.micrometer.io/micrometer/reference/observation.html)
- [Micrometer Tracing](https://docs.micrometer.io/tracing/reference/)
- [OpenTelemetry Java](https://opentelemetry.io/docs/languages/java/)
