# Custom event patterns

Each example compiled and ran on JDK 25; the ones marked Java 8 also compiled and ran on JDK 8u492. The tests ran with
JUnit 5.14, the Kotlin examples with Kotlin 2.5, the Spring examples with Spring Boot 3.5.16 and 4.2.1.

## A duration event (Java 8)

```java
// jfr: order placement
package com.acme.orders;

import jdk.jfr.Category;
import jdk.jfr.DataAmount;
import jdk.jfr.Description;
import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;
import jdk.jfr.Threshold;
import jdk.jfr.Timestamp;

@Name("com.acme.OrderPlacement")
@Label("Order Placement")
@Description("An order from the request to the commit")
@Category({"Acme", "Orders"})
@Threshold("10 ms")
@StackTrace(false)
public class OrderPlacement extends Event {

    @Label("Order Id")
    public String orderId;

    @Label("Items")
    public int items;

    @Label("Payload")
    @DataAmount
    public long payloadBytes;

    @Label("Requested At")
    @Timestamp(Timestamp.MILLISECONDS_SINCE_EPOCH)
    public long requestedAt;

    @Label("Customer Type")
    public String customerType;
}
```

```java
// jfr: orders
package com.acme.orders;

import java.time.Instant;

public class Orders {

    public String place(String customerType, int items, byte[] payload, Instant requestedAt) throws InterruptedException {
        OrderPlacement event = new OrderPlacement();
        event.begin();
        String orderId = "o-" + items;
        Thread.sleep(items); // the work
        event.end();
        if (event.shouldCommit()) {
            event.orderId = orderId;
            event.items = items;
            event.payloadBytes = payload.length;
            event.requestedAt = requestedAt.toEpochMilli();
            event.customerType = customerType;
            event.commit();
        }
        return orderId;
    }
}
```

An enum such as the customer type goes in as its `name()`, an `Instant` as epoch milliseconds, a size in bytes with
`@DataAmount`. With `@Threshold("10 ms")` an order of 2 ms is not recorded; a recording can change the threshold with
`com.acme.OrderPlacement#threshold=0ms`.

## The same event in Kotlin

```kotlin
// jfr: kotlin order placement
package com.acme.orders

import jdk.jfr.Category
import jdk.jfr.Event
import jdk.jfr.Label
import jdk.jfr.Name
import jdk.jfr.StackTrace
import jdk.jfr.Threshold
import jdk.jfr.Timespan
import kotlin.time.Duration
import kotlin.time.measureTimedValue

@Name("com.acme.PaymentCall")
@Label("Payment Call")
@Category("Acme", "Payments")
@Threshold("10 ms")
@StackTrace(false)
class PaymentCall : Event() {
    @Label("Order Id")
    var orderId: String? = null

    @Label("Attempts")
    var attempts: Int = 0

    @Label("Provider Time")
    @Timespan(Timespan.NANOSECONDS)
    var providerTime: Long = 0
}

/** Records [block] as a [PaymentCall]; [describe] sets the fields and runs only when a recording wants the event. */
inline fun <T> PaymentCall.record(describe: PaymentCall.(T) -> Unit, block: PaymentCall.() -> T): T {
    begin()
    val result = block()
    end()
    if (shouldCommit()) {
        describe(result)
        commit()
    }
    return result
}

fun Duration.forJfr(): Long = inWholeNanoseconds

fun pay(orderId: String): String = PaymentCall().record({ attempts = 1; this.orderId = orderId }) {
    val (answer, took) = measureTimedValue { Thread.sleep(15); "paid $orderId" }
    providerTime = took.forJfr()
    answer
}
```

`var` properties with a default value and no `?` on numbers: a `Long?` is a `java.lang.Long` and is left out. A
`kotlin.time.Duration` property becomes a `long` with Kotlin's internal value, so the event takes
`inWholeNanoseconds` with `@Timespan(Timespan.NANOSECONDS)`.

## A periodic event (Java 8)

```java
// jfr: queue depth
package com.acme.orders;

import java.util.Queue;
import jdk.jfr.Event;
import jdk.jfr.FlightRecorder;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.Period;
import jdk.jfr.StackTrace;

@Name("com.acme.QueueDepth")
@Label("Queue Depth")
@Period("1 s")
@StackTrace(false)
public class QueueDepth extends Event {

    @Label("Depth")
    public int depth;

    /** Adds the hook; close it when the queue goes away, in a test or a Spring @PreDestroy. */
    public static AutoCloseable watch(Queue<?> queue) {
        Runnable hook = () -> {
            QueueDepth event = new QueueDepth();
            event.depth = queue.size();
            event.commit();
        };
        FlightRecorder.addPeriodicEvent(QueueDepth.class, hook);
        return () -> FlightRecorder.removePeriodicEvent(hook);
    }
}
```

## The request id on the JDK's events (JDK 25)

```java
// jfr: request context
package com.acme.orders;

import jdk.jfr.Contextual;
import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;

@Name("com.acme.Request")
@Label("Request")
@StackTrace(false)
public class RequestEvent extends Event {

    @Label("Trace Id")
    @Contextual
    public String traceId;

    public static void around(String traceId, Runnable work) {
        RequestEvent event = new RequestEvent();
        event.traceId = traceId;
        event.begin();
        try {
            work.run();
        } finally {
            event.commit();
        }
    }
}
```

`jfr print` then shows `Context: Request.traceId = "4bf92f35"` on each event of the same thread inside the request,
such as a `jdk.JavaMonitorEnter` or a `jdk.SocketRead`.

## Spring startup steps

```java
// jfr: spring startup
package com.acme;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.core.metrics.jfr.FlightRecorderApplicationStartup;

@SpringBootApplication
public class Application {

    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(Application.class);
        application.setApplicationStartup(new FlightRecorderApplicationStartup());
        application.run(args);
    }
}
```

```kotlin
// jfr: kotlin spring startup
package com.acme

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication
import org.springframework.core.metrics.jfr.FlightRecorderApplicationStartup

@SpringBootApplication
class Application

fun main(args: Array<String>) {
    runApplication<Application>(*args) {
        applicationStartup = FlightRecorderApplicationStartup()
    }
}
```

```bash
# jfr: spring startup recording
java -XX:StartFlightRecording=duration=60s,filename=startup.jfr -jar app.jar
jfr print --events FlightRecorderStartupEvent startup.jfr
```

## Test: every field is recorded (Java 8)

Fails for a field that JFR leaves out, such as an `Instant`, and for a field named `duration`.

```java
// jfr: fields test
package com.acme.orders;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Set;
import java.util.TreeSet;
import jdk.jfr.Event;
import jdk.jfr.EventType;
import jdk.jfr.ValueDescriptor;
import org.junit.jupiter.api.Test;

class EventFieldsTest {

    @Test
    void orderPlacementRecordsEveryField() {
        assertEveryFieldRecorded(OrderPlacement.class);
    }

    static void assertEveryFieldRecorded(Class<? extends Event> type) {
        Set<String> declared = new TreeSet<>();
        for (Field field : type.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers()) && !Modifier.isTransient(field.getModifiers())) {
                declared.add(field.getName());
            }
        }
        Set<String> recorded = new TreeSet<>();
        for (ValueDescriptor field : EventType.getEventType(type).getFields()) {
            recorded.add(field.getName());
        }
        recorded.retainAll(declared);
        assertEquals(declared, recorded, "Fields that JFR does not record in " + type.getName());
    }
}
```

## Test: the event is recorded (JDK 20 and later)

`stop()` delivers the events that are still in the buffers; `close()` alone loses them.

```java
// jfr: stream test
package com.acme.orders;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingStream;
import org.junit.jupiter.api.Test;

class OrderPlacementStreamTest {

    @Test
    void placingAnOrderRecordsAnEvent() throws Exception {
        List<RecordedEvent> events = new CopyOnWriteArrayList<>();
        try (RecordingStream stream = new RecordingStream()) {
            stream.enable("com.acme.OrderPlacement").withoutThreshold();
            stream.onEvent("com.acme.OrderPlacement", events::add);
            stream.startAsync();
            new Orders().place("RETAIL", 3, new byte[2048], Instant.parse("2026-01-02T10:00:00Z"));
            stream.stop();
        }
        assertEquals(1, events.size());
        RecordedEvent event = events.get(0);
        assertEquals("o-3", event.getString("orderId"));
        assertEquals(2048, event.getLong("payloadBytes"));
        assertEquals("RETAIL", event.getString("customerType"));
    }
}
```

## Test: the event is recorded (Java 8)

```java
// jfr: recording test
package com.acme.orders;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.stream.Collectors;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Test;

class OrderPlacementRecordingTest {

    @Test
    void placingAnOrderRecordsAnEvent() throws Exception {
        Path file = Files.createTempFile("orders", ".jfr");
        try (Recording recording = new Recording()) {
            recording.enable("com.acme.OrderPlacement").withoutThreshold();
            recording.start();
            new Orders().place("RETAIL", 3, new byte[2048], Instant.parse("2026-01-02T10:00:00Z"));
            recording.stop();
            recording.dump(file);
        }
        List<RecordedEvent> events = RecordingFile.readAllEvents(file).stream()
                .filter(e -> e.getEventType().getName().equals("com.acme.OrderPlacement"))
                .collect(Collectors.toList());
        Files.delete(file);
        assertEquals(1, events.size());
        assertEquals("o-3", events.get(0).getString("orderId"));
    }
}
```
