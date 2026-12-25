# Queries for Spring Boot and the OpenTelemetry agent

Each query ran on Java 25 against `grafana/otel-lgtm:0.44.0`, for an application called `shop`: on Spring Boot 3.5.16
and 4.2.1 with the properties of grafana-lgtm-setup, and on Spring Boot 4.2.1 with the OpenTelemetry Java agent
2.34.0. `$__rate_interval` is Grafana's; outside Grafana, write a range such as `[5m]`.

## What each instrumentation sends

| | Spring Boot (Micrometer over OTLP) | OpenTelemetry agent |
|---|---|---|
| Requests | `http_server_requests_seconds_count`, `_sum`, `_bucket`; on Spring Boot 4.x also `http_server_requests_max_seconds` | `http_server_request_duration_seconds_count`, `_sum`, `_bucket` |
| Their labels | `uri`, `method`, `status`, `outcome`, `exception`, `error` | `http_route`, `http_request_method`, `http_response_status_code`, `url_scheme` |
| Service | `job` and `service_name`: `spring.application.name` | The same |
| Instance | `instance` only with `service.instance.id` | `instance`: a new ID at each start |
| Other resource attributes | In `target_info`, a few promoted to labels | The same |
| Server span name | `http get /orders/{id}` | `GET /orders/{id}` |
| Span attributes | `uri`, `method`, `status`, `outcome`, `exception`, `http.url` | `http.route`, `http.request.method`, `http.response.status_code`, `url.path` |
| Loki labels | `service_name`, and `service_instance_id` with `service.instance.id` | `service_name`, `service_instance_id` |
| Loki structured metadata | `trace_id`, `span_id`, `severity_text`, `severity_number`, `scope_name` | The same |
| Tomcat's error for a failed request | `severity_text="ERROR"`, through Logback | `severity_text="SEVERE"`, from `java.util.logging` |

Without `management.otlp.metrics.export.base-time-unit=seconds`, Spring Boot's names end in `_milliseconds`. With
`management.otlp.metrics.export.histogram-flavor=base2_exponential_bucket_histogram`, the request timer is one native
histogram, `http_server_requests_seconds`, without `_count`, `_sum` and `_bucket`.

## PromQL for Spring Boot

Requests per second, by route and status:

```promql
# promql: request rate
sum by (uri, status) (rate(http_server_requests_seconds_count{job="shop"}[$__rate_interval]))
```

The share of requests that end in a server error:

```promql
# promql: error ratio
sum(rate(http_server_requests_seconds_count{job="shop", outcome="SERVER_ERROR"}[$__rate_interval]))
  / sum(rate(http_server_requests_seconds_count{job="shop"}[$__rate_interval]))
```

The 99th percentile, from the buckets that `percentiles-histogram` sends:

```promql
# promql: p99
histogram_quantile(0.99, sum by (le, uri) (rate(http_server_requests_seconds_bucket{job="shop"}[$__rate_interval])))
```

With exponential histograms, the same from the native histogram, and the request rate from it:

```promql
# promql: p99 native
histogram_quantile(0.99, sum by (uri) (rate(http_server_requests_seconds{job="shop"}[$__rate_interval])))
```

```promql
# promql: native request rate
sum(histogram_count(rate(http_server_requests_seconds{job="shop"}[$__rate_interval])))
```

A resource attribute that is not a label, here `team` from
`management.opentelemetry.resource-attributes.team=checkout`, joined from `target_info`:

```promql
# promql: resource attribute
sum by (team) (rate(http_server_requests_seconds_count[$__rate_interval]) * on (job, instance) group_left (team) target_info{team="checkout"})
```

## PromQL for the agent

```promql
# promql: agent request rate
sum by (http_route, http_response_status_code) (rate(http_server_request_duration_seconds_count{job="shop"}[$__rate_interval]))
```

```promql
# promql: agent p99
histogram_quantile(0.99, sum by (le, http_route) (rate(http_server_request_duration_seconds_bucket{job="shop"}[$__rate_interval])))
```

## LogQL

The log lines of one trace: `trace_id` is structured metadata, so it goes after the stream selector, not in it.

```logql
# logql: by trace
{service_name="shop"} | trace_id="0af7651916cd43dd8448eb211c80319c"
```

The errors, and their number per logger. `severity_number` 17 and above are errors and worse, whatever the logging
library calls them: `ERROR` from Logback, `SEVERE` from `java.util.logging`.

```logql
# logql: errors
{service_name="shop"} | severity_number >= 17
```

```logql
# logql: errors per logger
sum by (scope_name) (count_over_time({service_name="shop"} | severity_number >= 17 [5m]))
```

## TraceQL

Failed requests, for every instrumentation:

```traceql
# traceql: errors
{resource.service.name="shop" && status=error}
```

Failed requests of one route, with Spring Boot's attributes:

```traceql
# traceql: spring route
{resource.service.name="shop" && span.uri="/orders/{id}" && span.status="500"}
```

The same with the agent's:

```traceql
# traceql: agent route
{resource.service.name="shop" && span.http.route="/orders/{id}" && span.http.response.status_code=500}
```

Server spans slower than 200 ms:

```traceql
# traceql: slow
{resource.service.name="shop" && kind=server && duration > 200ms}
```
