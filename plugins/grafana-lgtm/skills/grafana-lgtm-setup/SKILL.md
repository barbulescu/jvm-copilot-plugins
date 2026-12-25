---
name: grafana-lgtm-setup
description: Run Grafana's LGTM stack, the grafana/otel-lgtm image with Grafana, Prometheus, Tempo, Loki and an OpenTelemetry Collector, for Spring Boot 3.5 and 4.2 applications, locally and in integration tests with Testcontainers and @ServiceConnection. Sends metrics, traces and logs there, loads dashboards and alert rules as code, and checks them in a test through the APIs of Prometheus, Tempo, Loki and Grafana. Knows the traps that leave a panel empty without an error, each tested against otel-lgtm 0.44.0 - metrics sent once a minute, a test that exports no metrics and no traces while logs arrive, no logs without the OpenTelemetry Logback appender, two instances that share one series, the image's dashboards that only show the agent's metrics, an exported dashboard whose data source does not exist, and an alert rule that fires on missing data. Use to set up LGTM for development or tests, or when its panels stay empty. For PromQL, LogQL and TraceQL, use grafana-lgtm-query.
---

# Run Grafana LGTM for Spring Boot

**An empty panel gives no error.** A wrong metric name, a step of one minute or a missing appender all look the same
in Grafana: "No data". Read `references/pitfalls.md` first, and `references/patterns.md` for the code.

## What the image is

`grafana/otel-lgtm` runs everything in one container, for development and tests only: Grafana lets everyone in as
`Admin`, and the data lives in `/data` of the container, lost with it unless a volume is mounted there.

| Port | What | Testcontainers |
|---|---|---|
| 3000 | Grafana | `getGrafanaHttpUrl()` |
| 4317, 4318 | OpenTelemetry Collector: OTLP over gRPC and HTTP | `getOtlpGrpcUrl()`, `getOtlpHttpUrl()` |
| 9090 | Prometheus, with its OTLP receiver | `getPrometheusHttpUrl()` |
| 3200 | Tempo | `getTempoUrl()` |
| 3100 | Loki | `getLokiUrl()` |

Version 0.44.0 has Grafana 13.4.0, Prometheus 3.17.0, Tempo 3.1.2, Loki 3.7.11, Pyroscope 2.5.1 and Collector 0.167.0.
Its data sources have the `uid` values `prometheus`, `tempo`, `loki` and `pyroscope`. Pin the tag.

## Choose how

| Situation | Choice |
|---|---|
| Integration tests of a Spring Boot application | `LgtmStackContainer` as a `@Bean` with `@ServiceConnection` in a `@TestConfiguration` |
| Local development of a Spring Boot application | The same configuration from a `TestShopApplication` in `src/test/java`, with `SpringApplication.from(...).with(...)` |
| An application with the OpenTelemetry agent, or not Spring Boot | `docker run -p 3000:3000 -p 4317:4317 -p 4318:4318 grafana/otel-lgtm:0.44.0` and `OTEL_EXPORTER_OTLP_ENDPOINT=http://localhost:4318` |
| Production | Not this image: its README says it is for development, demo and testing |

## Rules

- **Pin the image tag** and the Testcontainers module of the project's Spring Boot: `testcontainers-grafana` with
  Testcontainers 2 (Spring Boot 4), `grafana` with 1.x (Spring Boot 3.5).
- **Send logs through the OpenTelemetry Logback appender,** with the version whose `opentelemetry-api` matches Spring
  Boot's.
- **One profile for local runs and tests,** with sampling 1.0 and a metrics step of one second; never in production.
- **Name the metrics like Prometheus does:** `base-time-unit=seconds` and `percentiles-histogram` for
  `http.server.requests`.
- **One `service.instance.id` per instance.**
- **Dashboards and alert rules as files** in `src/test/resources/grafana`, copied into the container's provisioning
  folders, with the fixed data source `uid` values.
- **Tests poll:** telemetry arrives after the step, the batch of the exporter and the ingestion, in a few seconds.

## 1. Find the state

| What | Where |
|---|---|
| Spring Boot's line | The parent or the BOM: 3.5 or 4.x |
| Tracing and metrics over OTLP | `spring-boot-starter-opentelemetry` (4.x); `micrometer-tracing-bridge-otel`, `opentelemetry-exporter-otlp`, `micrometer-registry-otlp` (3.x) |
| The agent instead | `-javaagent:` in the start command; then use the agent's names in queries |
| Logs over OTLP | `OpenTelemetryAppender` in `logback-spring.xml` |
| Containers | `spring-boot-testcontainers`, `LgtmStackContainer`, a `compose.yaml` with `grafana/otel-lgtm` |
| Properties | `management.otlp.*`, `management.tracing.*`, `management.opentelemetry.*` |

## 2. Set it up

| Need | How |
|---|---|
| Dependencies | `<!-- lgtm: maven 4.2 -->` or `<!-- lgtm: maven 3.5 -->` in patterns.md |
| Logs | The appender in `logback-spring.xml` and `InstallOpenTelemetryAppender` |
| The container | `LgtmConfiguration` with `@ServiceConnection`, dashboards and alert rules copied in |
| Local runs | `TestShopApplication`, started with `spring-boot:test-run` or `bootTestRun` |
| Data in tests | `@ActiveProfiles("lgtm")`, and `@AutoConfigureMetrics` with `@AutoConfigureTracing` (4.x) or `@AutoConfigureObservability` (3.5) |
| Find Grafana | The log line `Access to the Grafana dashboard: http://localhost:...` |
| Check data in a test | Prometheus `/api/v1/query`, Tempo `/api/search`, Loki `/loki/api/v1/query_range`, polled until they answer |
| Check an alert rule | Grafana `/api/prometheus/grafana/api/v1/rules`: the `state` of the rule |

## 3. Review

| Look for | Why |
|---|---|
| `grafana/otel-lgtm:latest` | A new Grafana, Prometheus or Loki without a change in the project |
| A test that sleeps a fixed time | Flaky: poll the API instead |
| No `@AutoConfigureMetrics`, `@AutoConfigureTracing` or `@AutoConfigureObservability` | Only the logs arrive in tests |
| `sampling.probability` or `step=1s` in `application.properties` of `src/main` | They reach production |
| `${DS_PROMETHEUS}` in a dashboard file | The panels have no data source |
| Alert rules without `noDataState` | They fire before the first event |
| The image's port numbers in tests | Testcontainers maps random ports: use the getters |

## Verify

1. `TelemetryTest` of patterns.md finds the request in Prometheus, its trace in Tempo and its log line in Loki by
   trace ID.
2. `GET <grafana>/api/dashboards/uid/<uid>` returns each dashboard, and its queries return data in Grafana.
3. Each alert rule is `inactive` without events and `firing` after one.

## Sources

- [docker-otel-lgtm](https://github.com/grafana/docker-otel-lgtm)
- [Testcontainers Grafana module](https://java.testcontainers.org/modules/grafana/)
- [Spring Boot: Testcontainers service connections](https://docs.spring.io/spring-boot/reference/testing/testcontainers.html)
- [Spring Boot: OpenTelemetry](https://docs.spring.io/spring-boot/reference/actuator/observability.html)
- [OpenTelemetry Logback appender](https://github.com/open-telemetry/opentelemetry-java-instrumentation/tree/main/instrumentation/logback/logback-appender-1.0/library)
- [Grafana provisioning](https://grafana.com/docs/grafana/latest/administration/provisioning/)
- [Grafana alert rules as files](https://grafana.com/docs/grafana/latest/alerting/set-up/provision-alerting-resources/file-provisioning/)
