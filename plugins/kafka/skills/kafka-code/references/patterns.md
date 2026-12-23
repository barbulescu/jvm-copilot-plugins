# Kafka patterns

Each example is a complete test against an embedded broker. The comment on its first line says from which Spring Boot
version it works; the examples use the classes of Spring for Apache Kafka 4, and `kafka-upgrade` lists the classes of
3.3. They need `spring-boot-starter-kafka` and `spring-boot-starter-jackson` on Spring Boot 4, `spring-kafka` and
`spring-boot-starter-json` on Spring Boot 3, and for the tests `spring-boot-starter-kafka-test` on Spring Boot 4,
`spring-kafka-test` and `spring-boot-starter-test` on Spring Boot 3.

## JSON records with a dead-letter topic

The producer sends with a key and waits for the broker. The consumer reads JSON through `ErrorHandlingDeserializer`,
trusts only the package of its records, and a `DefaultErrorHandler` bean sends a record that still fails after two
retries to `orders-dlt`. Spring Boot gives the error handler bean to the listener containers.

```java
// kafka: 3.5
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.stereotype.Component;
import org.springframework.util.backoff.FixedBackOff;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@SpringBootTest(properties = {
        "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
        "spring.kafka.consumer.auto-offset-reset=earliest",
        "spring.kafka.producer.value-serializer=org.springframework.kafka.support.serializer.JacksonJsonSerializer",
        "spring.kafka.consumer.value-deserializer=org.springframework.kafka.support.serializer.ErrorHandlingDeserializer",
        "spring.kafka.consumer.properties.spring.deserializer.value.delegate.class=org.springframework.kafka.support.serializer.JacksonJsonDeserializer",
        "spring.kafka.consumer.properties.spring.json.trusted.packages=com.example.orders"
})
@EmbeddedKafka(partitions = 1, topics = {"orders", "orders-dlt"})
class OrderEventsTest {
    @Autowired
    OrderPublisher publisher;

    @Autowired
    OrderHandler handler;

    @Autowired
    DeadLetters deadLetters;

    @Test
    void anOrderIsHandled() {
        publisher.publish(new OrderPlaced("o-1", 30));

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(handler.handled()).contains(new OrderPlaced("o-1", 30)));
    }

    @Test
    void anOrderThatKeepsFailingGoesToTheDeadLetterTopic() {
        publisher.publish(new OrderPlaced("o-2", -5));

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(deadLetters.received()).contains(new OrderPlaced("o-2", -5)));
        assertThat(handler.handled()).doesNotContain(new OrderPlaced("o-2", -5));
    }
}

record OrderPlaced(String id, int amount) {
}

@Component
class OrderPublisher {
    private final KafkaTemplate<String, OrderPlaced> template;

    OrderPublisher(KafkaTemplate<String, OrderPlaced> template) {
        this.template = template;
    }

    void publish(OrderPlaced order) {
        try {
            template.send("orders", order.id(), order).get(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while publishing order " + order.id(), e);
        } catch (ExecutionException | TimeoutException e) {
            throw new IllegalStateException("Order " + order.id() + " was not published", e);
        }
    }
}

@Component
class OrderHandler {
    private final List<OrderPlaced> handled = new CopyOnWriteArrayList<>();

    @KafkaListener(topics = "orders", groupId = "billing")
    void on(OrderPlaced order) {
        if (order.amount() < 0) {
            throw new IllegalArgumentException("Order " + order.id() + " has a negative amount");
        }
        handled.add(order);
    }

    List<OrderPlaced> handled() {
        return handled;
    }
}

@Component
class DeadLetters {
    private final List<OrderPlaced> received = new CopyOnWriteArrayList<>();

    @KafkaListener(topics = "orders-dlt", groupId = "dead-letters")
    void on(OrderPlaced order) {
        received.add(order);
    }

    List<OrderPlaced> received() {
        return received;
    }
}

@Configuration(proxyBeanMethods = false)
class KafkaErrorHandling {
    @Bean
    DefaultErrorHandler errorHandler(KafkaTemplate<Object, Object> template) {
        return new DefaultErrorHandler(new DeadLetterPublishingRecoverer(template), new FixedBackOff(200, 2));
    }
}
```

The records are in the package `com.example.orders`: name the packages of your records in `spring.json.trusted.packages`.

## Order by key

Records with the same key go to the same partition and keep their order. With `concurrency = "3"` on a topic of 3
partitions, each consumer reads one partition.

```kotlin
// kafka: 3.5
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.kafka.annotation.KafkaListener
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.kafka.test.context.EmbeddedKafka
import org.springframework.stereotype.Component
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

@SpringBootTest(properties = ["spring.kafka.bootstrap-servers=\${spring.embedded.kafka.brokers}", "spring.kafka.consumer.auto-offset-reset=earliest"])
@EmbeddedKafka(partitions = 3, topics = ["cart-events"])
class CartEventsTest {
    @Autowired
    lateinit var template: KafkaTemplate<String, String>

    @Autowired
    lateinit var carts: CartHistory

    @Test
    fun `the events of one cart arrive in order`() {
        listOf("added", "added", "removed", "checked-out").forEach { template.send("cart-events", "cart-1", it).get() }
        listOf("added", "checked-out").forEach { template.send("cart-events", "cart-2", it).get() }

        await().atMost(Duration.ofSeconds(10)).untilAsserted {
            assertThat(carts.events("cart-1")).containsExactly("added", "added", "removed", "checked-out")
            assertThat(carts.events("cart-2")).containsExactly("added", "checked-out")
        }
    }
}

@Component
class CartHistory {
    private val records = CopyOnWriteArrayList<ConsumerRecord<String, String>>()

    @KafkaListener(topics = ["cart-events"], groupId = "cart-history", concurrency = "3")
    fun on(record: ConsumerRecord<String, String>) {
        records += record
    }

    fun events(cart: String): List<String> = records.filter { it.key() == cart }.map { it.value() }
}
```

## Retry topics

`@RetryableTopic` retries through retry topics, so the partition goes on with the next records while a record waits for
its next attempt. After the last attempt the record goes to the `@DltHandler` method.

```java
// kafka: 4.0
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.kafka.annotation.BackOff;
import org.springframework.kafka.annotation.DltHandler;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.annotation.RetryableTopic;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@SpringBootTest(properties = {"spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}", "spring.kafka.consumer.auto-offset-reset=earliest"})
@EmbeddedKafka(partitions = 1, topics = "payments")
class PaymentRetryTest {
    @Autowired
    KafkaTemplate<String, String> template;

    @Autowired
    PaymentHandler payments;

    @Test
    void aPaymentThatKeepsFailingEndsInTheDltHandler() throws Exception {
        template.send("payments", "p-1", "declined").get();

        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(payments.deadLetters()).containsExactly("declined"));
        assertThat(payments.attempts()).isEqualTo(3);
    }
}

@Component
class PaymentHandler {
    private final AtomicInteger attempts = new AtomicInteger();
    private final List<String> deadLetters = new CopyOnWriteArrayList<>();

    @RetryableTopic(attempts = "3", backOff = @BackOff(delay = 100))
    @KafkaListener(topics = "payments", groupId = "payments")
    void on(String payment) {
        attempts.incrementAndGet();
        throw new IllegalStateException("Payment " + payment + " failed");
    }

    @DltHandler
    void dead(String payment) {
        deadLetters.add(payment);
    }

    int attempts() {
        return attempts.get();
    }

    List<String> deadLetters() {
        return deadLetters;
    }
}
```
