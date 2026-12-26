# OpenTelemetry in Kotlin coroutines

Each row was tested with agent 2.34.0 (Agent) and the Spring Boot starter 2.34.0 (Starter) on `suspend` handlers of Spring
MVC, with Spring Boot 3.5.16 (Kotlin 1.9.25, kotlinx.coroutines 1.8.1) and 4.2.1 (Kotlin 2.4.21, kotlinx.coroutines
1.11.0). Boot 3.5 means Spring Boot 3.5 only.

**The agent carries the context into coroutines; the starter and the SDK do not.** The agent instruments
kotlinx.coroutines: a coroutine takes the context that is current when it starts, also after `withContext`, `async` and a
suspension. Without the agent, the context is a thread local that stays on the thread where the coroutine started.

## Rules

- **With the starter or the SDK, start each `suspend` handler with the context as a coroutine element:**
  `withContext(Context.current().asContextElement()) { ... }`, from `io.opentelemetry:opentelemetry-extension-kotlin`.
- **A span of your own goes into the coroutine context, never into `makeCurrent()`:**
  `withContext(span.asContextElement()) { ... }`. A `Scope` belongs to a thread.
- **Read the IDs from the span, not from the MDC:** `Span.current().spanContext.traceId`.

```kotlin
// coroutines: span
suspend fun price(sku: String): Price {
    val span = tracer.spanBuilder("price lookup").startSpan()
    try {
        return withContext(span.asContextElement()) {
            pricing.lookup(sku)
        }
    } finally {
        span.end()
    }
}
```

## Traps

| Trap | What happens | What to do | Tested on |
|---|---|---|---|
| Spans and log lines after `withContext`, `async` or a suspension, with the starter | Each span starts a new trace, and the log lines have no trace ID. With the agent they have the server span as parent | `withContext(Context.current().asContextElement())` at the start of the handler | Starter, Agent |
| `span.makeCurrent()` around a suspension | After it the span is no longer current: a child span gets the server span as parent with the agent, and starts a new trace with the starter | `withContext(span.asContextElement())` | Starter, Agent |
| `MDC.get("trace_id")` in code | `null`, also in a log line of the same request that shows the ID: the agent and the starter add the IDs to each log event, not to the MDC | `Span.current().spanContext.traceId` | Starter, Agent |
| Baggage in log lines with the agent | `%X{baggage.tenant}` is empty | `otel.instrumentation.logback-mdc.add-baggage=true` | Agent |
| `opentelemetry-extension-kotlin` with the `opentelemetry-instrumentation-bom` 2.34.0 on Spring Boot 3.5 | The BOM brings 1.68.0, which Kotlin 1.9 cannot read: `The binary version of its metadata is 2.4.0, expected version is 1.9.0` | `<kotlin.version>2.4.21</kotlin.version>`; with the agent and without the BOM, the 1.49.0 that Spring Boot 3.5 manages works | Boot 3.5 |
