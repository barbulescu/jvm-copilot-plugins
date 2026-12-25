# Pitfalls of Grafana LGTM

Each row was tested on Java 25 with `grafana/otel-lgtm:0.44.0` (Grafana 13.4.0, Prometheus 3.17.0, Tempo 3.1.2, Loki
3.7.11, Collector 0.167.0), on Spring Boot 3.5.16 (Boot 3.5) and 4.2.1 (Boot 4.2), and with the OpenTelemetry Java
agent 2.34.0 (Agent).

| Trap | What happens | What to do | Tested on |
|---|---|---|---|
| The default export step of Spring Boot's metrics | `management.otlp.metrics.export.step` is one minute: Prometheus gets the metrics once a minute, and a test that waits a few seconds finds nothing | `management.otlp.metrics.export.step=1s` in the profile for local runs and tests | Boot 3.5, Boot 4.2 |
| A `@SpringBootTest` against the container | Spring Boot turns the export of metrics and traces off in tests: Prometheus and Tempo stay empty, while the logs reach Loki and make the connection look fine | `@AutoConfigureMetrics` and `@AutoConfigureTracing` on Spring Boot 4, which turns it off with `spring-boot-starter-opentelemetry-test`; `@AutoConfigureObservability` on Spring Boot 3.5 | Boot 3.5, Boot 4.2 |
| No OpenTelemetry Logback appender | Loki stays empty, without an error, while traces and metrics arrive: Spring Boot connects the OTLP log exporter, but nothing writes to it | `opentelemetry-logback-appender-1.0` in the Logback configuration, installed with Spring Boot's `OpenTelemetry` | Boot 3.5, Boot 4.2 |
| Two instances of a Spring Boot application | Both write the same series, without an `instance` label: Prometheus shows one series with the count of one of them | `management.opentelemetry.resource-attributes.service.instance.id=${random.uuid}`, which gives the `instance` label; the agent sets it by itself | Boot 3.5, Boot 4.2, Agent |
| The dashboards that come with the image | "RED Metrics" queries the names of the OpenTelemetry semantic conventions, `http_server_request_duration_seconds`: it shows the agent's requests and stays empty for Spring Boot's | Own dashboards with the names of Micrometer, see patterns.md, or the agent | Boot 3.5, Boot 4.2, Agent |
| A dashboard exported "for sharing externally" | Its panels name the data source `${DS_PROMETHEUS}`: Grafana loads it without an error, and each query fails with `Data source not found` | `"datasource": {"type": "prometheus", "uid": "prometheus"}`, the `uid` of the image's data source | Grafana 13.4 |
| An alert rule without `noDataState` | While the series does not exist, for example before the first 504, the rule is `NoData`, and Grafana fires a `DatasourceNoData` alert | `noDataState: OK` for counters that appear with their first event | Grafana 13.4 |
