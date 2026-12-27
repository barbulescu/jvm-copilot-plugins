---
name: opentelemetry-code
description: Add and review OpenTelemetry in JVM applications - choose the Java agent, the OpenTelemetry Spring Boot starter, the SDK for jobs, or Spring Boot's own tracing; set the OTLP endpoint, protocol, service name, resource and sampling; add spans with @WithSpan or the Tracer API; keep spans together across threads and coroutines; correlate logs; run a Collector between application and backend. Knows the traps that send nothing without an error, tested against a real Collector on Java 25 with Spring Boot 3.5 and 4.2 - the agent on port 4317, the SDK on port 4318, a Collector that listens on localhost only, a hand-built SDK that loses the last spans at exit, unknown_service:java, @WithSpan without AspectJ in the starter, executors that start new traces, the agent together with Spring Boot's tracing that doubles the server spans, and the agent that exports every log line. Use when adding OpenTelemetry or when telemetry does not arrive. Micrometer is in observability-code, agent upgrades in opentelemetry-upgrade.
---

# Add OpenTelemetry to JVM applications

**Telemetry that does not arrive fails silently.** Wrong ports, wrong protocols and missing flushes give no error in
the application, at most a line in the log. Read `references/pitfalls.md` first, and `references/patterns.md` for the
configuration.

## Choose how

| Situation | Choice |
|---|---|
| Any JVM application, no code change wanted, many libraries to instrument | The Java agent: `-javaagent:opentelemetry-javaagent.jar` |
| Spring Boot, no agent allowed, for example in native images | The OpenTelemetry Spring Boot starter |
| Spring Boot that already uses Micrometer Observations and Spring Boot's tracing | Keep it, see observability-code; do not add the agent on top |
| A batch job, a CLI, a library or plain Java | The SDK with `opentelemetry-sdk-extension-autoconfigure` |

## Rules

- **One instrumentation per application:** the agent, the starter, or Spring Boot's tracing, never two.
- **The application sends to a Collector,** not to the backend: the Collector batches, retries, filters and switches
  backends without a new release.
- **Port and protocol together:** 4318 with `http/protobuf`, 4317 with `grpc`. The agent defaults to `http/protobuf`,
  the SDK to `grpc`.
- **A service name everywhere:** `OTEL_SERVICE_NAME`, or `spring.application.name` with the agent and the starter.
- **Spans that cross threads carry the context:** the agent does it; with the starter or the SDK, wrap the executor.
- **Stable semantic conventions** for own attributes: `http.request.method`, `url.path`, `http.response.status_code`.

## 1. Find the state

| What | Where |
|---|---|
| Agent | `-javaagent` in the start command, `JAVA_TOOL_OPTIONS`, the Dockerfile |
| Starter | `opentelemetry-spring-boot-starter` and the `opentelemetry-instrumentation-bom` |
| Spring Boot's tracing | `spring-boot-starter-opentelemetry` (4.x), `micrometer-tracing-bridge-otel` (3.x) |
| SDK | `opentelemetry-sdk`, `opentelemetry-sdk-extension-autoconfigure`, `OpenTelemetrySdk.builder()` |
| Configuration | `OTEL_*` variables, `-Dotel.*` properties, `otel.*` in `application.properties` for the starter |
| Collector | `otelcol` configuration: receivers, processors, exporters, pipelines |

## 2. Set it up

| Need | How |
|---|---|
| Endpoint | `OTEL_EXPORTER_OTLP_ENDPOINT=http://otel-collector:4318` |
| Environment | `OTEL_RESOURCE_ATTRIBUTES=deployment.environment.name=production` |
| Sampling | `OTEL_TRACES_SAMPLER=parentbased_traceidratio` and `OTEL_TRACES_SAMPLER_ARG=0.25`; the default keeps every trace |
| A span for a method | `@WithSpan` and `@SpanAttribute`; the starter needs AspectJ for them |
| Work on another thread | `Context.taskWrapping(executor)` with the starter or the SDK |
| Kotlin coroutines | The agent carries the context; with the starter or the SDK `withContext(Context.current().asContextElement())`, see `references/coroutines.md` |
| Trace IDs in log lines | `logging.pattern.correlation=[%X{trace_id:-} %X{span_id:-}] ` with the agent or the starter |
| Logs over OTLP | On by default with the agent and the starter; `OTEL_LOGS_EXPORTER=none` when logs are shipped otherwise |
| Metrics in tests | `OTEL_METRIC_EXPORT_INTERVAL=1000`, 60 s by default |

## 3. Review

| Look for | Why |
|---|---|
| Port 4317 without `OTEL_EXPORTER_OTLP_PROTOCOL=grpc` for the agent | Nothing arrives |
| Port 4318 without `OTEL_EXPORTER_OTLP_PROTOCOL=http/protobuf` for the SDK | Nothing arrives, without an error |
| A Collector receiver without `endpoint: 0.0.0.0:...` | It listens on localhost inside the container |
| `SdkTracerProvider` without `close()` | The last spans are lost at exit |
| The agent and `spring-boot-starter-opentelemetry` together | Two server spans per request |
| Executors from `Executors.new...` with the starter or the SDK | Their spans start new traces |
| `GlobalOpenTelemetry` with the starter | A no-op tracer: its spans never arrive. Use the `OpenTelemetry` bean |
| `makeCurrent()` in a `suspend` function, or coroutines with the starter or the SDK | Wrong parents and new traces after a suspension, see `references/coroutines.md` |
| High-cardinality values in span names | Span names are grouped in the backend: put IDs in attributes |

## Verify

1. A Collector with the `debug` exporter shows the spans, logs and metrics of one request, with the service name.
2. Spans from executor threads have the server span as parent, and the log lines carry its trace ID.
3. The application log has no `Failed to export`.

## Sources

- [OpenTelemetry Java agent](https://opentelemetry.io/docs/zero-code/java/agent/)
- [Agent and SDK configuration](https://opentelemetry.io/docs/languages/java/configuration/)
- [OpenTelemetry Spring Boot starter](https://opentelemetry.io/docs/zero-code/java/spring-boot-starter/)
- [Collector configuration](https://opentelemetry.io/docs/collector/configuration/)
- [Collector batching migration](https://opentelemetry.io/blog/2026/collector-batching-migration/)
- [HTTP semantic conventions](https://opentelemetry.io/docs/specs/semconv/http/http-spans/)
