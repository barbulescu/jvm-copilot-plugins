---
name: opentelemetry-upgrade
description: Upgrade OpenTelemetry in JVM applications - the Java agent from 1.x to 2.x and the Collector configuration to current releases - with what changes without an error, each tested against a real Collector on Java 21 and 25 with Spring Boot 3.5 and 4.2 - agent 1.x that does not start its instrumentation on Java 25, the default protocol that moves from grpc on 4317 to http/protobuf on 4318, controller spans that disappear, the HTTP and JVM attributes and metrics renamed to the stable semantic conventions, so that dashboards and alerts find nothing, logs that the agent starts to export, and the batch processor and otlphttp exporter that the Collector reports as deprecated. Use when upgrading the agent, the Java version of an application with the agent, or the Collector, or when dashboards go empty after such an upgrade. For new instrumentation, use opentelemetry-code.
---

# Upgrade OpenTelemetry

**The agent upgrade renames what dashboards query.** Before the upgrade, list the dashboards, alerts and recording
rules that use span attributes or metric names of the agent, and change them together with the agent.

## Agent 1.x to 2.x

| Change | Agent 1.33.6 | Agent 2.34.0 | What to do |
|---|---|---|---|
| Java 25 | Starts the application, but the agent fails with `InaccessibleObjectException` and sends no spans | Works | Upgrade the agent before Java |
| Default protocol | `grpc` on 4317 | `http/protobuf` on 4318 | Change the endpoint, or set `OTEL_EXPORTER_OTLP_PROTOCOL=grpc` |
| Controller spans | `OrderController.order` below the server span | None | `OTEL_INSTRUMENTATION_COMMON_EXPERIMENTAL_CONTROLLER_TELEMETRY_ENABLED=true` if they are needed |
| HTTP method | `http.method` | `http.request.method` | Change queries |
| Status code | `http.status_code` | `http.response.status_code` | Change queries |
| Path | `http.target` | `url.path` | Change queries |
| Client address | `net.sock.peer.addr` | `network.peer.address`, `client.address` | Change queries |
| HTTP metric | `http.server.duration` in milliseconds | `http.server.request.duration` in seconds | Change dashboards and alerts, also the unit |
| JVM metrics | `process.runtime.jvm.memory.usage` with `pool` and `type` | `jvm.memory.used` with `jvm.memory.pool.name` and `jvm.memory.type` | Change dashboards |
| Logs | Not exported | Every log line over OTLP | `OTEL_LOGS_EXPORTER=none` if logs are shipped otherwise |
| Resource | `service.name` | Also `service.version` from the jar | Nothing |

Steps:

1. Upgrade the agent on Java 17 or 21 first, with the endpoint and the protocol of the table.
2. Compare one request in a Collector with the `debug` exporter before and after, see opentelemetry-code.
3. Change the queries, then upgrade Java.

## Collector

| Change | Old | Current | What to do |
|---|---|---|---|
| `batch` processor | Recommended | `The batch processor is deprecated. Use exporter-level batching or the queue_batch processor.` | `sending_queue` with `batch` in the exporter |
| OTLP exporter names | `otlp`, `otlphttp` | `otlp_grpc`, `otlp_http`: `"otlphttp" alias is deprecated; use "otlp_http" instead` | Rename the exporters |
| Receiver without `endpoint` | `0.0.0.0` up to 0.103.0 | `localhost` from 0.104.0, `127.0.0.1` in 0.167.0 | `endpoint: 0.0.0.0:4317` and `0.0.0.0:4318` in containers |

The configuration of opentelemetry-code has all three.

## Verify

1. The Collector shows `http.request.method` and `http.server.request.duration` from the upgraded application.
2. The dashboards and alerts show data for the time after the upgrade.
3. The Collector logs no `deprecated`.

## Sources

- [Agent 2.0.0 release notes](https://github.com/open-telemetry/opentelemetry-java-instrumentation/releases/tag/v2.0.0)
- [HTTP semantic conventions migration](https://opentelemetry.io/docs/specs/semconv/non-normative/http-migration/)
- [Collector batching migration](https://opentelemetry.io/blog/2026/collector-batching-migration/)
