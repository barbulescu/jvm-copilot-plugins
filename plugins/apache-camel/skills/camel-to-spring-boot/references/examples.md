# Routes and their replacements

Three routes, each followed by its replacement in plain Spring Boot. Each has a test with the same assertions: the test
written for the route keeps checking the replacement. Each example is complete, with its test.

`// apache-camel: before` marks a route, tested with Camel 4.18 on Spring Boot 3.5 and Camel 4.24 on Spring Boot 4.2.
`// apache-camel: after` marks a replacement for Spring Boot 3.5 and 4.2, `// apache-camel: after 4` one for Spring
Boot 4. For Spring Boot 3.5, use Spring Retry: replace `org.springframework.resilience.annotation` with
`org.springframework.retry.annotation`, `@EnableResilientMethods` with `@EnableRetry`, and
`@Retryable(maxRetries = 2, delay = 100)` with `@Retryable(maxAttempts = 3, backoff = @Backoff(delay = 100))`.

The routes need `camel-spring-boot-starter` with `camel-timer-starter`, `camel-direct-starter`, `camel-bean-starter`,
`camel-http-starter`, `camel-jms-starter` and `camel-file-starter`. The replacements need no Camel: `spring-web` on
Spring Boot 3.5 or `spring-boot-starter-restclient` on Spring Boot 4 for `RestClient`, and on Spring Boot 3.5
`spring-retry` with `spring-boot-starter-aop`. Both need `spring-boot-starter-jdbc` with H2,
`spring-boot-starter-artemis` with `artemis-jakarta-server` for the embedded broker, and these tables in
`src/test/resources/schema.sql`:

```sql
create table rate (currency varchar(3) primary key, rate decimal(12, 4) not null);
create table orders (id varchar(20) primary key, amount decimal(12, 2) not null);
create table stock (sku varchar(20) primary key, quantity int not null);
```

The tests use two helpers. `FakeUpstream` is an HTTP server that fails as often as it is told to:

```java
// apache-camel: helper
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

class FakeUpstream {
    private final HttpServer server;
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicInteger failures = new AtomicInteger();

    FakeUpstream(String body) {
        try {
            server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        server.createContext("/", exchange -> {
            calls.incrementAndGet();
            boolean fail = failures.getAndUpdate(left -> Math.max(0, left - 1)) > 0;
            byte[] bytes = (fail ? "try later" : body).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(fail ? 503 : 200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
    }

    String url() {
        return "http://localhost:" + server.getAddress().getPort();
    }

    void failNext(int times) {
        failures.set(times);
    }

    int calls() {
        return calls.get();
    }
}
```

`TestSupport` waits for a listener or a poller, and drops a file into a folder the way a writer should: under a hidden
name first, then renamed.

```java
// apache-camel: helper
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.function.BooleanSupplier;

final class TestSupport {
    private TestSupport() {
    }

    static void waitUntil(BooleanSupplier condition) throws InterruptedException {
        long end = System.currentTimeMillis() + 10_000;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > end) {
                throw new AssertionError("Not done within 10 seconds");
            }
            Thread.sleep(50);
        }
    }

    static void drop(Path folder, String name, String content) throws IOException {
        Files.createDirectories(folder);
        Path part = Files.writeString(folder.resolve("." + name + ".part"), content);
        Files.move(part, folder.resolve(name), StandardCopyOption.ATOMIC_MOVE);
    }
}
```

## A timer that calls an HTTP service, with retries

The timer route only calls `direct:refresh-rates`, so the test calls that route without waiting. The error handler
repeats the HTTP call twice.

```java
// apache-camel: before
import java.math.BigDecimal;
import org.apache.camel.ProducerTemplate;
import org.apache.camel.builder.RouteBuilder;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;

@Component
class RatesRoute extends RouteBuilder {
    @Override
    public void configure() {
        errorHandler(defaultErrorHandler().maximumRedeliveries(2).redeliveryDelay(100));

        from("timer:rates?delay={{rates.delay}}&period={{rates.period}}").routeId("rates-timer")
            .to("direct:refresh-rates");

        from("direct:refresh-rates").routeId("refresh-rates")
            .removeHeaders("*")
            .to("{{rates.url}}")
            .bean("rateStore", "save");
    }
}

@Component
class RateStore {
    private final JdbcClient jdbc;

    RateStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public void save(String rates) {
        jdbc.sql("delete from rate").update();
        rates.lines().map(line -> line.split("=")).forEach(pair ->
            jdbc.sql("insert into rate (currency, rate) values (?, ?)").params(pair[0], new BigDecimal(pair[1])).update());
    }
}

@SpringBootTest(properties = {"rates.delay=3600000", "rates.period=3600000"})
class RatesRouteTest {
    static final FakeUpstream upstream = new FakeUpstream("EUR=1.00\nUSD=1.08");

    @DynamicPropertySource
    static void rates(DynamicPropertyRegistry registry) {
        registry.add("rates.url", () -> upstream.url() + "/rates");
    }

    @Autowired
    ProducerTemplate producer;

    @Autowired
    JdbcClient jdbc;

    @Test
    void retriesTwiceThenStoresTheRates() {
        upstream.failNext(2);
        producer.sendBody("direct:refresh-rates", null);
        assertThat(upstream.calls()).isEqualTo(3);
        assertThat(jdbc.sql("select currency from rate order by currency").query(String.class).list()).containsExactly("EUR", "USD");
    }
}
```

The replacement: `@Scheduled` starts it, `RestClient` calls, and `@Retryable` repeats the call. The call is in a bean of
its own, `RatesClient`: `@Retryable` repeats the whole method, and a call from the same bean is not retried.

```java
// apache-camel: after 4
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.resilience.annotation.EnableResilientMethods;
import org.springframework.resilience.annotation.Retryable;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;

@Configuration
@EnableScheduling
@EnableResilientMethods
class RatesConfiguration {
}

@Component
class RatesClient {
    private final RestClient client;
    private final String url;

    RatesClient(RestClient.Builder builder, @Value("${rates.url}") String url) {
        this.client = builder.build();
        this.url = url;
    }

    @Retryable(maxRetries = 2, delay = 100)
    public String fetch() {
        return client.get().uri(url).retrieve().body(String.class);
    }
}

@Component
class RatesJob {
    private final RatesClient client;
    private final RateStore store;

    RatesJob(RatesClient client, RateStore store) {
        this.client = client;
        this.store = store;
    }

    @Scheduled(initialDelayString = "${rates.delay}", fixedRateString = "${rates.period}")
    void refresh() {
        store.save(client.fetch());
    }
}

@Component
class RateStore {
    private final JdbcClient jdbc;

    RateStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public void save(String rates) {
        jdbc.sql("delete from rate").update();
        rates.lines().map(line -> line.split("=")).forEach(pair ->
            jdbc.sql("insert into rate (currency, rate) values (?, ?)").params(pair[0], new BigDecimal(pair[1])).update());
    }
}

@SpringBootTest(properties = {"rates.delay=3600000", "rates.period=3600000"})
class RatesJobTest {
    static final FakeUpstream upstream = new FakeUpstream("EUR=1.00\nUSD=1.08");

    @DynamicPropertySource
    static void rates(DynamicPropertyRegistry registry) {
        registry.add("rates.url", () -> upstream.url() + "/rates");
    }

    @Autowired
    RatesJob job;

    @Autowired
    JdbcClient jdbc;

    @Test
    void retriesTwiceThenStoresTheRates() {
        upstream.failNext(2);
        job.refresh();
        assertThat(upstream.calls()).isEqualTo(3);
        assertThat(jdbc.sql("select currency from rate order by currency").query(String.class).list()).containsExactly("EUR", "USD");
    }
}
```

## A JMS queue with duplicates

The route drops a second message with the same `orderId`. Its repository is in memory: it forgets after 1000 other
keys and at each restart.

```java
// apache-camel: before
import java.math.BigDecimal;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.support.processor.idempotent.MemoryIdempotentRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jms.core.JmsTemplate;
import org.springframework.stereotype.Component;

import static org.assertj.core.api.Assertions.assertThat;

@Component
class OrderRoute extends RouteBuilder {
    @Override
    public void configure() {
        from("jms:queue:orders").routeId("orders")
            .idempotentConsumer(header("orderId"), MemoryIdempotentRepository.memoryIdempotentRepository())
            .bean("orderStore", "save(${header.orderId}, ${body})");
    }
}

@Component
class OrderStore {
    private final JdbcClient jdbc;

    OrderStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void save(String orderId, BigDecimal amount) {
        jdbc.sql("insert into orders (id, amount) values (?, ?)").params(orderId, amount).update();
    }
}

@SpringBootTest
class OrderRouteTest {
    @Autowired
    JmsTemplate jms;

    @Autowired
    JdbcClient jdbc;

    void send(String orderId, String amount) {
        jms.convertAndSend("orders", amount, message -> {
            message.setStringProperty("orderId", orderId);
            return message;
        });
    }

    @Test
    void storesEachOrderOnce() throws InterruptedException {
        send("o-1", "10.00");
        send("o-1", "10.00");
        send("o-2", "5.00");
        TestSupport.waitUntil(() -> jdbc.sql("select count(*) from orders where id = 'o-2'").query(Integer.class).single() == 1);
        assertThat(jdbc.sql("select id from orders order by id").query(String.class).list()).containsExactly("o-1", "o-2");
    }
}
```

The replacement lets the primary key find the duplicates, also after a restart. A message that fails is now delivered
again, then moved to the dead letter queue, where Camel lost it.

```java
// apache-camel: after
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jms.annotation.JmsListener;
import org.springframework.jms.core.JmsTemplate;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Component;

import static org.assertj.core.api.Assertions.assertThat;

@Component
class OrderListener {
    private static final Logger log = LoggerFactory.getLogger(OrderListener.class);

    private final OrderStore store;

    OrderListener(OrderStore store) {
        this.store = store;
    }

    @JmsListener(destination = "orders")
    void receive(@Header("orderId") String orderId, String amount) {
        try {
            store.save(orderId, new BigDecimal(amount));
        } catch (DuplicateKeyException e) {
            log.info("Order {} was stored before", orderId);
        }
    }
}

@Component
class OrderStore {
    private final JdbcClient jdbc;

    OrderStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void save(String orderId, BigDecimal amount) {
        jdbc.sql("insert into orders (id, amount) values (?, ?)").params(orderId, amount).update();
    }
}

@SpringBootTest
class OrderListenerTest {
    @Autowired
    JmsTemplate jms;

    @Autowired
    JdbcClient jdbc;

    void send(String orderId, String amount) {
        jms.convertAndSend("orders", amount, message -> {
            message.setStringProperty("orderId", orderId);
            return message;
        });
    }

    @Test
    void storesEachOrderOnce() throws InterruptedException {
        send("o-1", "10.00");
        send("o-1", "10.00");
        send("o-2", "5.00");
        TestSupport.waitUntil(() -> jdbc.sql("select count(*) from orders where id = 'o-2'").query(Integer.class).single() == 1);
        assertThat(jdbc.sql("select id from orders order by id").query(String.class).list()).containsExactly("o-1", "o-2");
    }
}
```

## A folder of files

The route imports each file in one transaction and moves it to `done`, or to `error` when it fails.

```java
// apache-camel: before
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.apache.camel.builder.RouteBuilder;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;

@Component
class StockFileRoute extends RouteBuilder {
    @Override
    public void configure() {
        from("file:{{stock.inbox}}?move=done&moveFailed=error&delay={{stock.delay}}").routeId("stock-files")
            .bean("stockStore", "save");
    }
}

@Component
class StockStore {
    private final JdbcClient jdbc;

    StockStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public void save(String csv) {
        csv.lines().map(line -> line.split(";")).forEach(cells ->
            jdbc.sql("insert into stock (sku, quantity) values (?, ?)").params(cells[0], Integer.parseInt(cells[1])).update());
    }
}

@SpringBootTest(properties = "stock.delay=100")
class StockFileRouteTest {
    static final Path inbox = Path.of("target", "inbox-" + UUID.randomUUID());

    @DynamicPropertySource
    static void stock(DynamicPropertyRegistry registry) {
        registry.add("stock.inbox", inbox::toString);
    }

    @Autowired
    JdbcClient jdbc;

    @Test
    void importsGoodFilesAndSetsBadFilesAside() throws Exception {
        TestSupport.drop(inbox, "good.csv", "a;1\nb;2\n");
        TestSupport.drop(inbox, "bad.csv", "c;many\n");
        TestSupport.waitUntil(() -> Files.exists(inbox.resolve("done/good.csv")) && Files.exists(inbox.resolve("error/bad.csv")));
        assertThat(jdbc.sql("select sku from stock order by sku").query(String.class).list()).containsExactly("a", "b");
    }
}
```

The replacement lists the folder on a schedule. It skips hidden files, as Camel does, so a file under its temporary
name is left alone.

```java
// apache-camel: after
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;

@Configuration
@EnableScheduling
class StockConfiguration {
}

@Component
class StockFilePoller {
    private static final Logger log = LoggerFactory.getLogger(StockFilePoller.class);

    private final Path inbox;
    private final StockStore store;

    StockFilePoller(@Value("${stock.inbox}") Path inbox, StockStore store) {
        this.inbox = inbox;
        this.store = store;
    }

    @Scheduled(fixedDelayString = "${stock.delay}")
    void poll() throws IOException {
        Files.createDirectories(inbox);
        try (Stream<Path> files = Files.list(inbox)) {
            for (Path file : files.filter(Files::isRegularFile).filter(file -> !file.getFileName().toString().startsWith(".")).toList()) {
                String folder = "done";
                try {
                    store.save(Files.readString(file));
                } catch (RuntimeException e) {
                    log.warn("Cannot import {}", file, e);
                    folder = "error";
                }
                Path target = Files.createDirectories(inbox.resolve(folder));
                Files.move(file, target.resolve(file.getFileName()), StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }
}

@Component
class StockStore {
    private final JdbcClient jdbc;

    StockStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public void save(String csv) {
        csv.lines().map(line -> line.split(";")).forEach(cells ->
            jdbc.sql("insert into stock (sku, quantity) values (?, ?)").params(cells[0], Integer.parseInt(cells[1])).update());
    }
}

@SpringBootTest(properties = "stock.delay=100")
class StockFilePollerTest {
    static final Path inbox = Path.of("target", "inbox-" + UUID.randomUUID());

    @DynamicPropertySource
    static void stock(DynamicPropertyRegistry registry) {
        registry.add("stock.inbox", inbox::toString);
    }

    @Autowired
    JdbcClient jdbc;

    @Test
    void importsGoodFilesAndSetsBadFilesAside() throws Exception {
        TestSupport.drop(inbox, "good.csv", "a;1\nb;2\n");
        TestSupport.drop(inbox, "bad.csv", "c;many\n");
        TestSupport.waitUntil(() -> Files.exists(inbox.resolve("done/good.csv")) && Files.exists(inbox.resolve("error/bad.csv")));
        assertThat(jdbc.sql("select sku from stock order by sku").query(String.class).list()).containsExactly("a", "b");
    }
}
```
