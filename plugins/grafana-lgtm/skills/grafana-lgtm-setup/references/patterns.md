# Patterns for Grafana LGTM

Each example ran on Java 25 with `grafana/otel-lgtm:0.44.0`, on Spring Boot 3.5.16 with Testcontainers 1.21.4 and on
Spring Boot 4.2.1 with Testcontainers 2.0.5. The package is `com.acme.shop`, and the application is called `shop`.

## Dependencies

Spring Boot 4.2, next to `spring-boot-starter-webmvc`:

```xml
<!-- lgtm: maven 4.2 -->
<dependency>
  <groupId>org.springframework.boot</groupId>
  <artifactId>spring-boot-starter-actuator</artifactId>
</dependency>
<dependency>
  <groupId>org.springframework.boot</groupId>
  <artifactId>spring-boot-starter-opentelemetry</artifactId>
</dependency>
<dependency>
  <groupId>io.opentelemetry.instrumentation</groupId>
  <artifactId>opentelemetry-logback-appender-1.0</artifactId>
  <version>2.34.0-alpha</version>
</dependency>
<dependency>
  <groupId>org.springframework.boot</groupId>
  <artifactId>spring-boot-starter-opentelemetry-test</artifactId>
  <scope>test</scope>
</dependency>
<dependency>
  <groupId>org.springframework.boot</groupId>
  <artifactId>spring-boot-testcontainers</artifactId>
  <scope>test</scope>
</dependency>
<dependency>
  <groupId>org.testcontainers</groupId>
  <artifactId>testcontainers-grafana</artifactId>
  <scope>test</scope>
</dependency>
```

Spring Boot 3.5, next to `spring-boot-starter-web`:

```xml
<!-- lgtm: maven 3.5 -->
<dependency>
  <groupId>org.springframework.boot</groupId>
  <artifactId>spring-boot-starter-actuator</artifactId>
</dependency>
<dependency>
  <groupId>io.micrometer</groupId>
  <artifactId>micrometer-tracing-bridge-otel</artifactId>
</dependency>
<dependency>
  <groupId>io.opentelemetry</groupId>
  <artifactId>opentelemetry-exporter-otlp</artifactId>
</dependency>
<dependency>
  <groupId>io.micrometer</groupId>
  <artifactId>micrometer-registry-otlp</artifactId>
</dependency>
<dependency>
  <groupId>io.opentelemetry.instrumentation</groupId>
  <artifactId>opentelemetry-logback-appender-1.0</artifactId>
  <version>2.15.0-alpha</version>
</dependency>
<dependency>
  <groupId>org.springframework.boot</groupId>
  <artifactId>spring-boot-starter-test</artifactId>
  <scope>test</scope>
</dependency>
<dependency>
  <groupId>org.springframework.boot</groupId>
  <artifactId>spring-boot-testcontainers</artifactId>
  <scope>test</scope>
</dependency>
<dependency>
  <groupId>org.testcontainers</groupId>
  <artifactId>grafana</artifactId>
  <scope>test</scope>
</dependency>
```

The appender's version is the release whose `opentelemetry-api` is the one that Spring Boot manages: 2.34.0-alpha
uses 1.68.0 like Spring Boot 4.2.1, 2.15.0-alpha uses 1.49.0 like Spring Boot 3.5.16. With Testcontainers 2, the
module is `testcontainers-grafana`; with 1.x, `grafana`.

## Logs to Loki

Spring Boot sends logs over OTLP only through the OpenTelemetry Logback appender. Add it to the root logger:

```xml
<!-- lgtm: logback -->
<configuration>
  <include resource="org/springframework/boot/logging/logback/base.xml"/>
  <appender name="OTEL" class="io.opentelemetry.instrumentation.logback.appender.v1_0.OpenTelemetryAppender"/>
  <root level="INFO">
    <appender-ref ref="OTEL"/>
  </root>
</configuration>
```

and give it Spring Boot's `OpenTelemetry` once the context has it:

```java
// lgtm: appender
package com.acme.shop;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.instrumentation.logback.appender.v1_0.OpenTelemetryAppender;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.stereotype.Component;

@Component
class InstallOpenTelemetryAppender implements InitializingBean {
    private final OpenTelemetry openTelemetry;

    InstallOpenTelemetryAppender(OpenTelemetry openTelemetry) {
        this.openTelemetry = openTelemetry;
    }

    @Override
    public void afterPropertiesSet() {
        OpenTelemetryAppender.install(openTelemetry);
    }
}
```

Log lines written before the installation, during the start, stay out of Loki.

## Properties

In `src/main/resources/application.properties`, for every environment:

```properties
# lgtm: application properties
spring.application.name=shop
management.otlp.metrics.export.base-time-unit=seconds
management.metrics.distribution.percentiles-histogram.http.server.requests=true
management.opentelemetry.resource-attributes.service.instance.id=${random.uuid}
```

- `base-time-unit=seconds` gives `http_server_requests_seconds_*`, the names that PromQL examples and dashboards use;
  Micrometer's OTLP registry measures in milliseconds by default.
- `percentiles-histogram` sends the buckets that `histogram_quantile` needs.
- `service.instance.id` keeps the series of two instances apart. A new value at each start is what the OpenTelemetry
  agent does too; in Kubernetes, the pod name is a stable choice.

In `src/test/resources/application-lgtm.properties`, only for local runs and tests:

```properties
# lgtm: profile properties
management.tracing.sampling.probability=1.0
management.otlp.metrics.export.step=1s
```

## The container

```java
// lgtm: container
package com.acme.shop;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.grafana.LgtmStackContainer;
import org.testcontainers.utility.MountableFile;

@TestConfiguration(proxyBeanMethods = false)
class LgtmConfiguration {
    @Bean
    @ServiceConnection
    LgtmStackContainer lgtm() {
        return new LgtmStackContainer("grafana/otel-lgtm:0.44.0")
                .withEnv("PROMETHEUS_EXTRA_ARGS", "--enable-feature=created-timestamp-zero-ingestion")
                .withCopyFileToContainer(MountableFile.forClasspathResource("grafana/dashboards.yaml"), "/otel-lgtm/grafana/conf/provisioning/dashboards/shop.yaml")
                .withCopyFileToContainer(MountableFile.forClasspathResource("grafana/dashboards"), "/otel-lgtm/dashboards/shop")
                .withCopyFileToContainer(MountableFile.forClasspathResource("grafana/alerts.yaml"), "/otel-lgtm/grafana/conf/provisioning/alerting/shop.yaml");
    }
}
```

`@ServiceConnection` sets the OTLP endpoints of metrics, traces and logs to the container's ports. Testcontainers
logs the address of Grafana when the container is up: `Access to the Grafana dashboard: http://localhost:...`.
`PROMETHEUS_EXTRA_ARGS` passes the flag that lets `increase()` count the first error of a new series, see
grafana-lgtm-query.

## Local development

```java
// lgtm: dev application
package com.acme.shop;

import org.springframework.boot.SpringApplication;

public class TestShopApplication {
    public static void main(String[] args) {
        SpringApplication.from(ShopApplication::main).with(LgtmConfiguration.class).withAdditionalProfiles("lgtm").run(args);
    }
}
```

Start it from `src/test/java` in the IDE, or with `./mvnw spring-boot:test-run` or `./gradlew bootTestRun`. The
container stops with the application, and its data with it.

## A test that reads the telemetry back

```java
// lgtm: test
package com.acme.shop;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.grafana.LgtmStackContainer;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(LgtmConfiguration.class)
@ActiveProfiles("lgtm")
@AutoConfigureMetrics
@AutoConfigureTracing
class TelemetryTest {
    private final HttpClient http = HttpClient.newHttpClient();

    @LocalServerPort
    int port;

    @Autowired
    LgtmStackContainer lgtm;

    @Test
    void requestReachesPrometheusTempoAndLoki() throws Exception {
        get("http://localhost:" + port + "/orders/1");

        String requests = eventually(() -> get(lgtm.getPrometheusHttpUrl() + "/api/v1/query?query="
                + encode("sum(http_server_requests_seconds_count{job=\"shop\", uri=\"/orders/{id}\"})")),
                body -> !JsonPath.<List<?>>read(body, "$.data.result").isEmpty());
        assertThat(JsonPath.<String>read(requests, "$.data.result[0].value[1]")).isEqualTo("1");

        String traces = eventually(() -> get(lgtm.getTempoUrl() + "/api/search?q="
                + encode("{resource.service.name=\"shop\" && name=\"http get /orders/{id}\"}")),
                body -> !JsonPath.<List<?>>read(body, "$.traces").isEmpty());
        String traceId = JsonPath.read(traces, "$.traces[0].traceID");

        long now = System.currentTimeMillis() * 1_000_000;
        String logs = eventually(() -> get(lgtm.getLokiUrl() + "/loki/api/v1/query_range?query="
                + encode("{service_name=\"shop\"} | trace_id=\"" + traceId + "\"")
                + "&start=" + (now - 600_000_000_000L) + "&end=" + (now + 60_000_000_000L)),
                body -> !JsonPath.<List<?>>read(body, "$.data.result").isEmpty());
        assertThat(JsonPath.<List<String>>read(logs, "$.data.result[*].values[*][1]")).contains("looking up order 1");
    }

    private String get(String url) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofString()).body();
    }

    private static String encode(String query) {
        return URLEncoder.encode(query, StandardCharsets.UTF_8);
    }

    private static String eventually(Callable<String> call, Predicate<String> done) throws Exception {
        long end = System.currentTimeMillis() + 30_000;
        String last = call.call();
        while (!done.test(last) && System.currentTimeMillis() < end) {
            Thread.sleep(500);
            last = call.call();
        }
        assertThat(done.test(last)).as(last).isTrue();
        return last;
    }
}
```

On Spring Boot 3.5, replace `@AutoConfigureMetrics` and `@AutoConfigureTracing` with
`@AutoConfigureObservability` of `org.springframework.boot.test.autoconfigure.actuate.observability`.

## Dashboards as code

The provider tells Grafana where the dashboard files are, in `src/test/resources/grafana/dashboards.yaml`:

```yaml
# lgtm: dashboards provider
apiVersion: 1
providers:
  - name: shop
    folder: Shop
    type: file
    options:
      path: /otel-lgtm/dashboards/shop
```

A dashboard in `src/test/resources/grafana/dashboards/shop-red.json`, with the fixed `uid` of the image's data source:

```json
{
  "uid": "shop-red",
  "title": "Shop RED",
  "schemaVersion": 41,
  "panels": [
    {
      "type": "timeseries",
      "title": "Requests per second",
      "gridPos": {"h": 8, "w": 12, "x": 0, "y": 0},
      "datasource": {"type": "prometheus", "uid": "prometheus"},
      "targets": [
        {
          "refId": "A",
          "datasource": {"type": "prometheus", "uid": "prometheus"},
          "expr": "sum by (uri, status) (rate(http_server_requests_seconds_count{job=\"shop\"}[$__rate_interval]))"
        }
      ]
    }
  ]
}
```

The data sources of `grafana/otel-lgtm` have the `uid` values `prometheus`, `tempo`, `loki` and `pyroscope`. Copy a
dashboard from Grafana with "Export" and "Export for sharing externally" off, so that it names them instead of
`${DS_PROMETHEUS}`.

## Alert rules as code

In `src/test/resources/grafana/alerts.yaml`:

```yaml
# lgtm: alert rules
apiVersion: 1
groups:
  - orgId: 1
    name: shop
    folder: Shop
    interval: 10s
    rules:
      - uid: shop-5xx
        title: Shop answers with 5xx
        condition: C
        data:
          - refId: A
            relativeTimeRange: {from: 300, to: 0}
            datasourceUid: prometheus
            model:
              refId: A
              instant: true
              expr: sum(increase(http_server_requests_seconds_count{job="shop", status=~"5.."}[5m]))
          - refId: C
            datasourceUid: __expr__
            model:
              refId: C
              type: threshold
              expression: A
              conditions:
                - evaluator: {type: gt, params: [0]}
        for: 0s
        noDataState: OK
        execErrState: Error
        labels: {severity: page}
        annotations: {summary: Shop answers with 5xx}
```

A test reads the state of each rule from `GET <grafana>/api/prometheus/grafana/api/v1/rules`: `inactive` before the
first error, `firing` after it, within two intervals. `GET <grafana>/api/v1/provisioning/alert-rules` lists the rules
that Grafana loaded, with `"provenance":"file"`.
