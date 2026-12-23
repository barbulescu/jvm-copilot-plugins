# Observability from Spring Boot 3.5 to 4.x

Spring Boot 4.0 brings Micrometer 1.16, Micrometer Tracing 1.6 and OpenTelemetry 1.55, 4.1 brings Micrometer 1.17,
Micrometer Tracing 1.7 and OpenTelemetry 1.62, and 4.2 brings Micrometer 1.18, Micrometer Tracing 1.8 and
OpenTelemetry 1.68. Spring Boot 3.5 has Micrometer 1.15, Micrometer Tracing 1.5 and OpenTelemetry 1.49.

## Dependencies

| Spring Boot 3.5 | Spring Boot 4 |
|---|---|
| `micrometer-tracing-bridge-otel` and `opentelemetry-exporter-otlp` | `spring-boot-starter-opentelemetry` |
| `micrometer-tracing-bridge-brave` and `zipkin-reporter-brave` | `spring-boot-starter-zipkin` |
| `spring-boot-starter-aop` | `spring-boot-starter-aspectj` |
| `spring-boot-starter-test`, for `@AutoConfigureObservability` | `spring-boot-starter-opentelemetry-test` or `spring-boot-starter-zipkin-test` |

## New packages

| Spring Boot 3.5 | Spring Boot 4 | Module |
|---|---|---|
| `org.springframework.boot.actuate.autoconfigure.metrics.MeterRegistryCustomizer` | `org.springframework.boot.micrometer.metrics.autoconfigure.MeterRegistryCustomizer` | `spring-boot-micrometer-metrics` |
| `org.springframework.boot.actuate.autoconfigure.observation.ObservationRegistryCustomizer` | `org.springframework.boot.micrometer.observation.autoconfigure.ObservationRegistryCustomizer` | `spring-boot-micrometer-observation` |
| `org.springframework.boot.actuate.autoconfigure.tracing.otlp.OtlpTracingConnectionDetails` | `org.springframework.boot.micrometer.tracing.opentelemetry.autoconfigure.otlp.OtlpTracingConnectionDetails` | `spring-boot-micrometer-tracing-opentelemetry` |
| `org.springframework.boot.actuate.autoconfigure.tracing.zipkin.ZipkinConnectionDetails` | `org.springframework.boot.zipkin.autoconfigure.ZipkinConnectionDetails` | `spring-boot-zipkin` |
| `org.springframework.boot.actuate.health.HealthIndicator` | `org.springframework.boot.health.contributor.HealthIndicator` | `spring-boot-health` |
| `org.springframework.boot.actuate.health.AbstractHealthIndicator` | `org.springframework.boot.health.contributor.AbstractHealthIndicator` | `spring-boot-health` |
| `org.springframework.boot.actuate.health.Health` | `org.springframework.boot.health.contributor.Health` | `spring-boot-health` |
| `org.springframework.boot.actuate.health.Status` | `org.springframework.boot.health.contributor.Status` | `spring-boot-health` |
| `org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability` | `org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing` for spans, `org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics` for metrics | `spring-boot-micrometer-tracing-test`, `spring-boot-micrometer-metrics-test` |

## Properties

| Spring Boot 3.5 | Spring Boot 4 |
|---|---|
| `management.tracing.enabled` | `management.tracing.export.enabled` |
| `management.otlp.tracing.endpoint` | `management.opentelemetry.tracing.export.otlp.endpoint` |
| `management.otlp.tracing.headers` | `management.opentelemetry.tracing.export.otlp.headers` |
| `management.otlp.tracing.timeout` | `management.opentelemetry.tracing.export.otlp.timeout` |
| `management.otlp.tracing.compression` | `management.opentelemetry.tracing.export.otlp.compression` |
| `management.otlp.tracing.transport` | `management.opentelemetry.tracing.export.otlp.transport` |
| `management.otlp.tracing.export.enabled` | `management.tracing.export.otlp.enabled` |
| `management.tracing.opentelemetry.export.max-batch-size` | `management.opentelemetry.tracing.export.max-batch-size` |
| `management.tracing.opentelemetry.export.schedule-delay` | `management.opentelemetry.tracing.export.schedule-delay` |
| `management.otlp.logging.endpoint` | `management.opentelemetry.logging.export.otlp.endpoint` |
| `management.otlp.logging.export.enabled` | `management.logging.export.otlp.enabled` |
| `management.zipkin.tracing.endpoint` | `management.tracing.export.zipkin.endpoint` |
| `management.zipkin.tracing.encoding` | `management.tracing.export.zipkin.encoding` |

The OTLP metrics keep their names: `management.otlp.metrics.export.url` and the other
`management.otlp.metrics.export.*` properties.

## Behaves differently

| Change | What happens | Fix | Tested on |
|---|---|---|---|
| The tracing dependencies of Spring Boot 3.5 on Spring Boot 4: `micrometer-tracing-bridge-otel` and `opentelemetry-exporter-otlp`, without the starter | The application starts, but there is no `Tracer` bean, and the requests carry no `traceparent` header | `spring-boot-starter-opentelemetry`, or `spring-boot-starter-zipkin` for Brave | Boot 3.5, 4.2 |
| An old property name, such as `management.otlp.tracing.endpoint` | Spring Boot 4 ignores it: no span reaches that endpoint | The new name, from the properties table. `spring-boot-properties-migrator` logs `The use of configuration keys that have been renamed was found in the environment`, with each old name | Boot 3.5, 4.2 |
