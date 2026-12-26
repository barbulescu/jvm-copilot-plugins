# Pitfalls of OpenTelemetry

Each row was tested on Java 25 against Collector 0.167.0 (Collector), with agent 2.34.0 (Agent), the Spring Boot starter
2.34.0 (Starter) and SDK 1.69.1 (SDK), and with Spring Boot 3.5.16 (Boot 3.5) or 4.2.1 (Boot 4.2).

| Trap | What happens | What to do | Tested on |
|---|---|---|---|
| The agent sends to port 4317 | The agent speaks `http/protobuf` by default: nothing arrives, and the log says that it failed to export: `The request could not be executed.` | Port 4318, or `OTEL_EXPORTER_OTLP_PROTOCOL=grpc` for 4317 | Agent |
| The SDK sends to port 4318 | The autoconfigured SDK speaks `grpc` by default: nothing arrives, and a job that ends logs nothing at all | `OTEL_EXPORTER_OTLP_PROTOCOL=http/protobuf`, or port 4317 | SDK |
| A Collector receiver without `endpoint` | It listens on `127.0.0.1:4317` inside the container: nothing arrives through the port mapping, and the application logs `Failed to export` | `endpoint: 0.0.0.0:4317` and `0.0.0.0:4318` | Collector |
| An SDK built by hand without `close()` | A job that ends loses the spans that wait in the batch: nothing arrives | `close()` in a shutdown hook or `try`-with-resources; the autoconfigured SDK registers the hook itself | SDK |
| No `OTEL_SERVICE_NAME` | The SDK sends `service.name` `unknown_service:java`; the agent and the starter take `spring.application.name` | `OTEL_SERVICE_NAME` for everything that is not Spring Boot | SDK, Agent, Starter |
| `@WithSpan` with the starter but without AspectJ | No span, and no error | `spring-boot-starter-aspectj`, on Spring Boot 3.5 `spring-boot-starter-aop` | Boot 3.5, Boot 4.2 |
| An executor from `Executors.newFixedThreadPool` with the starter | Spans of its tasks start a new trace without a parent | `Context.taskWrapping(executor)`; the agent wraps executors itself | Boot 3.5, Boot 4.2 |
| `GlobalOpenTelemetry.getTracer(...)` with the starter | A no-op tracer: its spans do not record and never arrive. The starter does not set the global instance; the agent does | Inject the `OpenTelemetry` bean and call `getTracer` on it | Boot 3.5, Boot 4.2 |
| The agent together with `spring-boot-starter-opentelemetry` | Two server spans per request: `GET /orders/{id}` from the agent and `http get /orders/{id}` from Spring Boot | One of them: with the agent, `management.tracing.export.enabled=false` | Boot 4.2 |
| The agent and log shipping from files | The agent also sends every log line over OTLP, from the first line of the start | `OTEL_LOGS_EXPORTER=none` when logs go another way | Agent |
