# Observability patterns

Each example is a complete test. The comment on its first line says from which Spring Boot version it works; the
examples use the names of Spring Boot 4, and `observability-upgrade` lists the names of 3.5. They need
`spring-boot-starter-opentelemetry` and `spring-boot-starter-aspectj` on Spring Boot 4, `spring-boot-starter-actuator`,
`micrometer-tracing-bridge-otel`, `opentelemetry-exporter-otlp` and `spring-boot-starter-aop` on Spring Boot 3, and for
the tests `spring-boot-starter-opentelemetry-test` on Spring Boot 4, `spring-boot-starter-test` on Spring Boot 3, and
`micrometer-observation-test` and `opentelemetry-sdk-testing` on both.

## An observation with its key values

The service observes the checkout. The payment method is a low cardinality key value: it becomes a tag of the timer.
The user ID is a high cardinality one: it goes to the span only. The unit test needs no Spring context, because
`TestObservationRegistry` records the observations.

```java
// observability: 3.5
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.tck.TestObservationRegistry;
import org.junit.jupiter.api.Test;

import static io.micrometer.observation.tck.TestObservationRegistryAssert.assertThat;

class CheckoutServiceTest {

    static class CheckoutService {
        private final ObservationRegistry registry;

        CheckoutService(ObservationRegistry registry) {
            this.registry = registry;
        }

        String checkout(String userId, String payment) {
            return Observation.createNotStarted("checkout", registry)
                    .lowCardinalityKeyValue("payment", payment)
                    .highCardinalityKeyValue("user.id", userId)
                    .observe(() -> "order-1");
        }
    }

    @Test
    void observesTheCheckout() {
        TestObservationRegistry registry = TestObservationRegistry.create();

        new CheckoutService(registry).checkout("u-42", "card");

        assertThat(registry)
                .hasObservationWithNameEqualTo("checkout")
                .that()
                .hasLowCardinalityKeyValue("payment", "card")
                .hasHighCardinalityKeyValue("user.id", "u-42")
                .hasBeenStarted()
                .hasBeenStopped();
    }
}
```

## `@Observed` with its timer and span

A method of a Spring bean with `@Observed` gives a timer in the `MeterRegistry` and a span. The test turns the
annotations on, traces each request, and collects the spans with an in-memory exporter: Spring Boot passes each
`SpanExporter` bean to the tracer.

```java
// observability: 3.5
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.annotation.Observed;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = {
        "management.observations.annotations.enabled=true",
        "management.tracing.sampling.probability=1.0"
})
class InvoiceServiceTest {

    public static class InvoiceService {
        @Observed(name = "invoice.create", contextualName = "create-invoice", lowCardinalityKeyValues = {"type", "standard"})
        public String create(String customer) {
            return "invoice for " + customer;
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Config {
        @Bean
        InvoiceService invoiceService() {
            return new InvoiceService();
        }

        @Bean
        InMemorySpanExporter spanExporter() {
            return InMemorySpanExporter.create();
        }
    }

    @Autowired
    InvoiceService invoices;

    @Autowired
    MeterRegistry meters;

    @Autowired
    SdkTracerProvider tracerProvider;

    @Autowired
    InMemorySpanExporter spans;

    @Test
    void recordsATimerAndASpan() {
        invoices.create("acme");

        assertThat(meters.get("invoice.create").tag("type", "standard").timer().count()).isEqualTo(1);
        tracerProvider.forceFlush().join(10, TimeUnit.SECONDS);
        assertThat(spans.getFinishedSpanItems()).extracting(SpanData::getName).contains("create-invoice");
    }
}
```

## Spans sent to a collector

Spring Boot turns the export off in tests. `@AutoConfigureTracing` turns it on, and the test checks that the spans
reach the OTLP endpoint, here a small HTTP server in the test.

```java
// observability: 3.5
import com.sun.net.httpserver.HttpServer;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = "management.tracing.sampling.probability=1.0")
@AutoConfigureTracing
class TraceExportTest {

    static final List<String> received = new CopyOnWriteArrayList<>();
    static HttpServer collector;

    @DynamicPropertySource
    static void collector(DynamicPropertyRegistry registry) throws IOException {
        collector = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        collector.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            received.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath());
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        collector.start();
        registry.add("management.opentelemetry.tracing.export.otlp.endpoint",
                () -> "http://localhost:" + collector.getAddress().getPort() + "/v1/traces");
    }

    @AfterAll
    static void stop() {
        collector.stop(0);
    }

    @Autowired
    ObservationRegistry observations;

    @Autowired
    SdkTracerProvider tracerProvider;

    @Test
    void sendsSpansToTheCollector() {
        Observation.createNotStarted("export", observations).observe(() -> { });

        tracerProvider.forceFlush().join(10, TimeUnit.SECONDS);
        assertThat(received).contains("POST /v1/traces");
    }
}
```

## Meters in Kotlin

The service counts orders by channel, a tag with few values, and observes each order with its ID as a high
cardinality key value. The test reads the meters from the `MeterRegistry` of Spring Boot.

```kotlin
// observability: 3.5
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.observation.Observation
import io.micrometer.observation.ObservationRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean

class OrderService(private val meters: MeterRegistry, private val observations: ObservationRegistry) {
    fun place(channel: String, orderId: String): String =
        Observation.createNotStarted("order.place", observations)
            .lowCardinalityKeyValue("channel", channel)
            .highCardinalityKeyValue("order.id", orderId)
            .observe<String> {
                Counter.builder("orders.placed").tag("channel", channel).register(meters).increment()
                orderId
            }!!
}

@SpringBootTest
class OrderMetricsTest {

    @TestConfiguration(proxyBeanMethods = false)
    class Config {
        @Bean
        fun orderService(meters: MeterRegistry, observations: ObservationRegistry) = OrderService(meters, observations)
    }

    @Autowired
    lateinit var orders: OrderService

    @Autowired
    lateinit var meters: MeterRegistry

    @Test
    fun `counts orders by channel`() {
        orders.place("web", "o-1")
        orders.place("web", "o-2")
        orders.place("shop", "o-3")

        assertThat(meters.get("orders.placed").tag("channel", "web").counter().count()).isEqualTo(2.0)
        assertThat(meters.get("order.place").timers()).hasSize(2)
    }
}
```
