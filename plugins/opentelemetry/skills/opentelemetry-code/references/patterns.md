# OpenTelemetry patterns

Each example ran on Java 25 against Collector 0.167.0, with agent and starter 2.34.0 and SDK 1.69.1, the Spring Boot
ones with 3.5.16 and 4.2.1. The application has `OrderController` with `GET /orders/{id}`, which logs a line and asks
`Pricing` on an executor thread.

## The agent

```sh
# otel: agent
export OTEL_SERVICE_NAME=shop
export OTEL_EXPORTER_OTLP_ENDPOINT=http://otel-collector:4318
export OTEL_RESOURCE_ATTRIBUTES=deployment.environment.name=production
export OTEL_TRACES_SAMPLER=parentbased_traceidratio
export OTEL_TRACES_SAMPLER_ARG=0.25
java -javaagent:/opt/otel/opentelemetry-javaagent.jar -jar shop.jar
```

The agent comes from Maven Central as `io.opentelemetry.javaagent:opentelemetry-javaagent`. One request gives:

| Signal | What arrives |
|---|---|
| Spans | `GET /orders/{id}`, kind `Server`, with `http.request.method`, `http.route`, `url.path`, `http.response.status_code`; `price lookup` from the executor thread, with the server span as parent |
| Logs | Every log line, also those of the start; the lines of a request carry its trace ID and span ID |
| Metrics | `http.server.request.duration`, `jvm.memory.used`, `jvm.gc.duration`, `jvm.thread.count` and more |
| Resource | `service.name`, `service.version` from the jar, `deployment.environment.name` |

About one request in four has spans with the sampler above.

## A span for a method

```java
// otel: with span
package com.acme.shop;

import io.opentelemetry.instrumentation.annotations.SpanAttribute;
import io.opentelemetry.instrumentation.annotations.WithSpan;
import org.springframework.stereotype.Service;

@Service
class Pricing {
    @WithSpan("price lookup")
    String price(@SpanAttribute("order.id") long id) {
        return "4.60";
    }
}
```

The annotations come from `io.opentelemetry.instrumentation:opentelemetry-instrumentation-annotations`, managed by the
`opentelemetry-instrumentation-bom`.

## Trace IDs in log lines

```properties
# otel: log correlation
logging.pattern.correlation=[%X{trace_id:-} %X{span_id:-}] 
```

Spring Boot's default pattern then shows `[e3a2afd6e34bd8a4c8d05b1d5466f7b1 9e29a5ce06277a85]` in each line of a request.

## The Spring Boot starter

```xml
<!-- otel: starter -->
<dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>io.opentelemetry.instrumentation</groupId>
      <artifactId>opentelemetry-instrumentation-bom</artifactId>
      <version>2.34.0</version>
      <type>pom</type>
      <scope>import</scope>
    </dependency>
  </dependencies>
</dependencyManagement>
<dependencies>
  <dependency>
    <groupId>io.opentelemetry.instrumentation</groupId>
    <artifactId>opentelemetry-spring-boot-starter</artifactId>
  </dependency>
  <dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-aspectj</artifactId>
  </dependency>
</dependencies>
```

On Spring Boot 3.5 the AspectJ starter is `spring-boot-starter-aop`.

```properties
# otel: starter properties
otel.exporter.otlp.endpoint=http://otel-collector:4318
otel.resource.attributes.deployment.environment.name=production
```

The starter does not see the executors of the application. Wrap them:

```java
// otel: executor
package com.acme.shop;

import io.opentelemetry.context.Context;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
class ExecutorConfiguration {
    @Bean(destroyMethod = "shutdown")
    ExecutorService pricingExecutor() {
        return Context.taskWrapping(Executors.newFixedThreadPool(4));
    }
}
```

## The SDK in a job

```java
// otel: sdk job
package com.acme.batch;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.autoconfigure.AutoConfiguredOpenTelemetrySdk;

public class OrderImport {
    public static void main(String[] args) {
        OpenTelemetry openTelemetry = AutoConfiguredOpenTelemetrySdk.initialize().getOpenTelemetrySdk();
        Tracer tracer = openTelemetry.getTracer("com.acme.batch");
        Span span = tracer.spanBuilder("import orders").startSpan();
        try (Scope scope = span.makeCurrent()) {
            span.setAttribute("orders.count", 42);
        } finally {
            span.end();
        }
    }
}
```

```sh
# otel: sdk environment
export OTEL_SERVICE_NAME=order-import
export OTEL_EXPORTER_OTLP_ENDPOINT=http://otel-collector:4318
export OTEL_EXPORTER_OTLP_PROTOCOL=http/protobuf
export OTEL_METRICS_EXPORTER=none
export OTEL_LOGS_EXPORTER=none
```

It needs `opentelemetry-sdk-extension-autoconfigure` and `opentelemetry-exporter-otlp` from the `opentelemetry-bom`.
The autoconfigured SDK registers a shutdown hook that flushes the span when the job ends.

## The Collector

```yaml
# otel: collector
receivers:
  otlp:
    protocols:
      grpc:
        endpoint: 0.0.0.0:4317
      http:
        endpoint: 0.0.0.0:4318
processors:
  memory_limiter:
    check_interval: 1s
    limit_percentage: 80
    spike_limit_percentage: 25
exporters:
  otlp_http/backend:
    endpoint: ${env:BACKEND_ENDPOINT}
    sending_queue:
      batch:
        flush_timeout: 200ms
service:
  pipelines:
    traces:
      receivers: [otlp]
      processors: [memory_limiter]
      exporters: [otlp_http/backend]
    metrics:
      receivers: [otlp]
      processors: [memory_limiter]
      exporters: [otlp_http/backend]
    logs:
      receivers: [otlp]
      processors: [memory_limiter]
      exporters: [otlp_http/backend]
```

The exporter batches instead of the `batch` processor, which Collector 0.167.0 reports as deprecated, and the OTLP
exporters have their new names `otlp_grpc` and `otlp_http`. Add the `debug`
exporter with `verbosity: detailed` to a pipeline to see what arrives.
