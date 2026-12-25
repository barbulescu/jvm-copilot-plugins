---
name: grafana-lgtm-query
description: Write and review PromQL, LogQL and TraceQL for JVM applications in Grafana's LGTM stack - Prometheus, Loki and Tempo fed over OTLP by Spring Boot 3.5 and 4.2 with Micrometer or by the OpenTelemetry Java agent - for dashboards, alert rules and tests. Knows which metric names, labels, span attributes and log fields each instrumentation sends, and the traps that return no data or a wrong number without an error, each tested against grafana/otel-lgtm 0.44.0 - Spring Boot's timers in milliseconds, queries written for the other instrumentation, NaN percentiles without histogram buckets, exponential histograms without _count, resource attributes that are no labels, increase() that misses the first error of a series, trace IDs in Loki's stream selector, error logs that the agent sends as SEVERE, and TraceQL with attribute names that Micrometer does not use. Use when writing or fixing a query, a panel or an alert rule that shows no data or a wrong value. To run the stack, use grafana-lgtm-setup.
---

# Query Grafana LGTM for JVM applications

**A query with a wrong name returns no data, not an error.** First find which instrumentation sends the data, then
take its names. Read `references/pitfalls.md` first, and `references/queries.md` for the names and the queries.

## Find the instrumentation

| Sign | Instrumentation | Request metric |
|---|---|---|
| `target_info{telemetry_sdk_name="io.micrometer"}` | Spring Boot with Micrometer | `http_server_requests_seconds_*`, or `_milliseconds_*` |
| `target_info{telemetry_distro_name="opentelemetry-java-instrumentation"}` | The OpenTelemetry agent | `http_server_request_duration_seconds_*` |
| Span names in lower case: `http get /orders/{id}` | Spring Boot's tracing | |
| Span names in upper case: `GET /orders/{id}` | The agent | |

Prometheus lists every name: `GET /api/v1/label/__name__/values`. Tempo lists the span attributes:
`GET /api/v2/search/tags?scope=span`. Loki lists its labels: `GET /loki/api/v1/labels`.

## Rules

- **Filter by `job`,** the service name, in every metric query; by `resource.service.name` in TraceQL; by
  `service_name` in LogQL.
- **`rate` or `increase` before `sum`,** and `le` kept in the `sum by` of `histogram_quantile`.
- **`$__rate_interval`** in Grafana panels, a fixed range in alert rules.
- **Resource attributes come from `target_info`,** through `on (job, instance) group_left (...)`, unless Prometheus
  promotes them.
- **Trace IDs and levels in LogQL go after the selector:** `{service_name="shop"} | trace_id="..."`.
- **Alert rules on counters** count the first event only when Prometheus ingests a zero at the start of a series.
- **Low cardinality:** no user, order or trace IDs in metric labels; they belong in spans and logs.

## 1. Find the state

| What | Where |
|---|---|
| The instrumentation | The table above, or the dependencies and the `-javaagent` of the start command |
| Units | `management.otlp.metrics.export.base-time-unit` |
| Histograms | `management.metrics.distribution.percentiles-histogram.*`, `management.otlp.metrics.export.histogram-flavor` |
| Resource attributes | `management.opentelemetry.resource-attributes.*`, `OTEL_RESOURCE_ATTRIBUTES` |
| Promoted attributes | `otlp.promote_resource_attributes` in the configuration of Prometheus |
| Existing queries | Dashboard JSON, alert rule files, recording rules |

## 2. Write

| Need | How |
|---|---|
| Request rate | `rate(..._count[...])`, or `histogram_count(rate(...))` for native histograms |
| Error ratio | Errors over all requests, both as `rate` |
| Latency percentile | `histogram_quantile(0.99, sum by (le) (rate(..._bucket[...])))` |
| A resource attribute | Join from `target_info` |
| Log lines of a trace | `{service_name="..."} \| trace_id="..."` |
| Error logs | `{service_name="..."} \| severity_number >= 17` |
| Failed spans | `{resource.service.name="..." && status=error}` |
| Slow spans | `{... && kind=server && duration > 200ms}` |

## 3. Review

| Look for | Why |
|---|---|
| `http_server_requests_seconds` while the project has no `base-time-unit=seconds` | The names end in `_milliseconds` |
| `http_route` or `http_server_request_duration` for a Spring Boot application without the agent | Those are the agent's |
| `histogram_quantile` without `le` in `sum by` | A wrong or empty result |
| Labels from resource attributes that are not promoted | No data |
| `{trace_id="..."}` in LogQL | No log lines |
| `severity_text="ERROR"` in LogQL | Misses the errors of `java.util.logging`: `severity_number >= 17` |
| Alert rules on `increase` over a series that appears with its first error | The first error does not fire |

## Verify

Run each query of a dashboard or alert rule against Prometheus, Loki or Tempo of `grafana/otel-lgtm` in a test, after
traffic that it should see, with `$__rate_interval` replaced by a range; a query that returns nothing is wrong until
shown otherwise.

## Sources

- [Prometheus: OpenTelemetry](https://prometheus.io/docs/guides/opentelemetry/)
- [Prometheus: query functions](https://prometheus.io/docs/prometheus/latest/querying/functions/)
- [Loki: structured metadata](https://grafana.com/docs/loki/latest/get-started/labels/structured-metadata/)
- [Tempo: TraceQL](https://grafana.com/docs/tempo/latest/traceql/)
- [Spring Boot: OTLP metrics](https://docs.spring.io/spring-boot/reference/actuator/metrics.html)
- [OpenTelemetry: HTTP metrics](https://opentelemetry.io/docs/specs/semconv/http/http-metrics/)
