# Pitfalls of queries in Grafana LGTM

Each row was tested on Java 25 with `grafana/otel-lgtm:0.44.0` (Prometheus 3.17.0, Tempo 3.1.2, Loki 3.7.11), on
Spring Boot 3.5.16 (Boot 3.5) and 4.2.1 (Boot 4.2), and with the OpenTelemetry Java agent 2.34.0 (Agent).

| Trap | What happens | What to do | Tested on |
|---|---|---|---|
| `http_server_requests_seconds_count` for Spring Boot's metrics over OTLP | No data: Micrometer's OTLP registry measures in milliseconds and sends `http_server_requests_milliseconds_count`, `_sum` and `_bucket` | `management.otlp.metrics.export.base-time-unit=seconds`, or the `_milliseconds` names | Boot 3.5, Boot 4.2 |
| A query written for the other instrumentation | No data: the agent sends `http_server_request_duration_seconds` with `http_route`, Spring Boot `http_server_requests_seconds` with `uri` | The names and labels of the instrumentation in use, see queries.md | Boot 3.5, Boot 4.2, Agent |
| `histogram_quantile` over Spring Boot's request timer without `percentiles-histogram` | `NaN`: the timer has one bucket, `le="+Inf"` | `management.metrics.distribution.percentiles-histogram.http.server.requests=true` | Boot 3.5, Boot 4.2 |
| `_count`, `_sum` or `_bucket` with exponential histograms | No data: `base2_exponential_bucket_histogram` sends one native histogram, `http_server_requests_seconds` | `histogram_count(rate(...))`, `histogram_sum(rate(...))` and `histogram_quantile` over the native histogram | Boot 3.5, Boot 4.2 |
| A resource attribute as a label, such as `{team="checkout"}` | No data: Prometheus turns only `service.name`, `service.instance.id` and a list of promoted attributes such as `deployment.environment.name` into labels; the others are only in `target_info` | Join: `* on (job, instance) group_left (team) target_info` | Boot 3.5, Boot 4.2 |
| `increase()` or `rate()` over the first event of a new series | `0`: the series starts with the first error already counted, so an alert on `increase(...[5m]) > 0` misses the first 500 and fires at the second | Prometheus with `--enable-feature=created-timestamp-zero-ingestion`, in `grafana/otel-lgtm` through `PROMETHEUS_EXTRA_ARGS` | Boot 3.5, Boot 4.2 |
| `trace_id` in Loki's stream selector: `{trace_id="..."}` | No log lines: `trace_id`, `span_id` and `severity_text` are structured metadata, not labels | `{service_name="shop"} \| trace_id="..."` | Boot 3.5, Boot 4.2, Agent |
| `severity_text="ERROR"` to find the error logs | With the agent, Tomcat's error for a failed request arrives as `SEVERE` from `java.util.logging`, and the filter misses it | `severity_number >= 17`, which covers `ERROR`, `SEVERE` and `FATAL` | Agent |
| TraceQL with the semantic conventions for Spring Boot's spans: `span.http.route` | No traces: Micrometer names the attributes `uri`, `method` and `status` | `span.uri`, `span.status`; `span.http.route` for the agent | Boot 3.5, Boot 4.2, Agent |
