# Steps on an example

The check builds a legacy application with the blockers below and runs each step on Spring Boot 3.5 and 4.2, and the
steps for Spring Boot 2.7 on 2.7, on JDK 21. The code is for Spring Boot 4; for 3.5, only the imports of the test
slices change, see the `spring-test-upgrade` skill, and the container class is
`org.testcontainers.containers.PostgreSQLContainer<?>` of Testcontainers 1.

## The application

- Postgres with Flyway migrations, one with a `jsonb` column, at `jdbc:postgresql://db.invalid:5432/shop`
- `RatesClient`, which loads exchange rates from `http://rates.invalid:8080` in `@PostConstruct`
- A `@KafkaListener` on `kafka.invalid:9092` and a `@JmsListener` on `tcp://mq.invalid:61616`
- A `@Scheduled` job and a `CommandLineRunner`
- `@EnableScheduling` and `@EnableJpaRepositories` on the main class

The test that Spring Initializr generates fails:

```java
// legacy: context test
package com.acme.legacy;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest
class LegacyApplicationTests {
    @Test
    void contextLoads() {
    }
}
```

Each step below fixes the blocker of the step before and shows the next root cause.

## Step 1: the database

The last `Caused by:` is `java.net.UnknownHostException: db.invalid`. Add `spring-boot-testcontainers` and the Postgres
module of Testcontainers, `org.testcontainers:testcontainers-postgresql` with Spring Boot 4 and
`org.testcontainers:postgresql` with 3.x, and a configuration with the container:

```java
// legacy: testcontainers
package com.acme.legacy;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.postgresql.PostgreSQLContainer;

@TestConfiguration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "test.database.container", matchIfMissing = true)
public class TestcontainersConfiguration {
    @Bean
    @ServiceConnection
    PostgreSQLContainer postgres() {
        return new PostgreSQLContainer("postgres:17-alpine");
    }
}
```

`@ServiceConnection` points the data source and Flyway to the container. `-Dtest.database.container=false` switches the
container off for a CI that runs the database as a service.

## Step 2: the remote call in `@PostConstruct`

With `@Import(TestcontainersConfiguration.class)`, the last `Caused by:` is `java.net.UnknownHostException:
rates.invalid`, after `Invocation of init method failed` for `ratesClient`. `@MockitoBean(types = RatesClient.class)` on
the test class replaces the bean: Spring never creates the real one, so its `@PostConstruct` never runs.

## Step 3: Kafka

The last `Caused by:` is `No resolvable bootstrap urls given in bootstrap.servers`: the listener container fails to start
because `kafka.invalid` does not resolve. A broker that resolves but does not answer only logs warnings. Add the test
profile:

```properties
# legacy: test properties
spring.kafka.listener.auto-startup=false
spring.jms.listener.auto-startup=false
app.scheduling.enabled=false
app.startup-tasks.enabled=false
```

The context starts with `spring.kafka.listener.auto-startup=false` alone, but the log shows a `JMSException` with
`AMQ219007: Cannot connect to server(s)` from the JMS listener, the runner prints `reference data loader ran`, and the job runs
while the tests run. The other three properties switch them off, the last two after the changes of step 5.

On Spring Boot 4, Spring Framework 7 pauses a cached test context while a test class with another context runs, such as a
test slice, and starts it again for the next test that uses it. That start also starts the JMS listener containers,
whatever `spring.jms.listener.auto-startup` says, and `AMQ219007` comes back. The Kafka listeners stay stopped. Switch
the pausing off in `src/test/resources/spring.properties`, not in `application-test.properties`. The property came in
Spring Boot 4.0.2; 4.0.0 and 4.0.1 pause the contexts without a way to stop it:

```properties
# legacy: spring properties
spring.test.context.cache.pause=never
```

## Step 4: one annotation for all tests

```java
// legacy: annotation
package com.acme.legacy;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
@MockitoBean(types = RatesClient.class)
public @interface LegacyApplicationTest {
}
```

A test through the controller, the service and the database:

```java
// legacy: test
package com.acme.legacy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

@LegacyApplicationTest
class OrderFlowTest {
    @Autowired
    MockMvcTester mvc;

    @Autowired
    OrderService orders;

    @Autowired
    RatesClient rates;

    @Test
    void returnsTheTotalInEuro() {
        given(rates.toEuro(new BigDecimal("10.00"), "USD")).willReturn(new BigDecimal("9.20"));
        long id = orders.place("Ada", new BigDecimal("10.00"), "USD");

        assertThat(mvc.get().uri("/orders/{id}/total", id)).hasStatusOk().hasBodyTextEqualTo("9.20");
    }
}
```

The same in Kotlin:

```kotlin
// legacy: kotlin annotation
package com.acme.legacy

import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.bean.override.mockito.MockitoBean

@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(TestcontainersConfiguration::class)
@MockitoBean(types = [RatesClient::class])
annotation class LegacyApplicationTest
```

```kotlin
// legacy: kotlin test
package com.acme.legacy

import java.math.BigDecimal
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.BDDMockito.given
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.web.servlet.assertj.MockMvcTester

@LegacyApplicationTest
class OrderFlowTest(
    @Autowired private val mvc: MockMvcTester,
    @Autowired private val orders: OrderService,
    @Autowired private val rates: RatesClient,
) {
    @Test
    fun `returns the total in euro`() {
        given(rates.toEuro(BigDecimal("10.00"), "USD")).willReturn(BigDecimal("9.20"))
        val id = orders.place("Ada", BigDecimal("10.00"), "USD")

        assertThat(mvc.get().uri("/orders/{id}/total", id)).hasStatusOk().hasBodyTextEqualTo("9.20")
    }
}
```

## The slices

A controller test needs no database, no Kafka and no rates service, once the main class has no `@EnableJpaRepositories`:

```java
// legacy: web slice
package com.acme.legacy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

@WebMvcTest(OrderController.class)
class OrderControllerTest {
    @Autowired
    MockMvcTester mvc;

    @MockitoBean
    OrderService orders;

    @Test
    void returnsTheTotalInEuro() {
        given(orders.totalInEuro(1)).willReturn(new BigDecimal("12.50"));

        assertThat(mvc.get().uri("/orders/1/total")).hasStatusOk().hasBodyTextEqualTo("12.50");
    }
}
```

A repository test runs the Flyway migrations on the container:

```java
// legacy: jpa slice
package com.acme.legacy;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;

@DataJpaTest
@Import(TestcontainersConfiguration.class)
class PurchaseOrderRepositoryTest {
    @Autowired
    PurchaseOrderRepository repository;

    @Test
    void savesAnOrder() {
        long id = repository.save(new PurchaseOrder("Ada", new BigDecimal("12.50"), "EUR")).getId();

        assertThat(repository.findById(id)).get().extracting(PurchaseOrder::getCustomer).isEqualTo("Ada");
    }
}
```

## Step 5: the production changes

The main class keeps only `@SpringBootApplication`:

```java
// legacy: application
package com.acme.legacy;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class LegacyApplication {
    public static void main(String[] args) {
        SpringApplication.run(LegacyApplication.class, args);
    }
}
```

`@EnableJpaRepositories` moves to a configuration class, which the slices leave out. Drop it instead when the
repositories are in the package of the main class or below:

```java
// legacy: jpa config
package com.acme.legacy;

import org.springframework.context.annotation.Configuration;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;

@Configuration(proxyBeanMethods = false)
@EnableJpaRepositories
class JpaConfig {
}
```

Scheduling stays on unless `app.scheduling.enabled=false`:

```java
// legacy: scheduling
package com.acme.legacy;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "app.scheduling.enabled", matchIfMissing = true)
class SchedulingConfig {
}
```

The runner stays on unless `app.startup-tasks.enabled=false`:

```java
// legacy: startup task
package com.acme.legacy;

import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "app.startup-tasks.enabled", matchIfMissing = true)
public class ReferenceDataLoader implements CommandLineRunner {
    @Override
    public void run(String... args) {
        System.out.println("reference data loader ran");
    }
}
```

The rates load on first use. The context then starts without a mock of `RatesClient`; a test that converts money needs
the mock, or WireMock at `rates.url`:

```java
// legacy: lazy client
package com.acme.legacy;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

@Component
public class RatesClient {
    private final RestTemplate restTemplate = new RestTemplate();
    private final String url;
    private volatile Map<String, BigDecimal> rates;

    public RatesClient(@Value("${rates.url}") String url) {
        this.url = url;
    }

    public BigDecimal toEuro(BigDecimal amount, String currency) {
        return amount.multiply(rates().getOrDefault(currency, BigDecimal.ONE));
    }

    private Map<String, BigDecimal> rates() {
        Map<String, BigDecimal> loaded = rates;
        if (loaded == null) {
            loaded = load();
            rates = loaded;
        }
        return loaded;
    }

    private Map<String, BigDecimal> load() {
        Map<String, BigDecimal> loaded = new HashMap<>();
        restTemplate.getForObject(url + "/rates", Map.class)
                .forEach((currency, rate) -> loaded.put((String) currency, new BigDecimal(rate.toString())));
        return loaded;
    }
}
```

## Spring Boot 2.7 to 3.3

There is no `@ServiceConnection` before 3.1 and no `@MockitoBean` before 3.4: use a base class with a static container,
`@DynamicPropertySource` and `@MockBean`. Testcontainers 1.21.4 or newer works with Docker Engine 29, see the
`testcontainers-code` skill.

```java
// legacy: boot 2 base
package com.acme.legacy;

import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@MockBean(RatesClient.class)
public abstract class LegacyApplicationTestBase {
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    static {
        POSTGRES.start();
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }
}
```

```java
// legacy: boot 2 test
package com.acme.legacy;

import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;

class OrderFlowTest extends LegacyApplicationTestBase {
    @Autowired
    MockMvc mvc;

    @Autowired
    OrderService orders;

    @Autowired
    RatesClient rates;

    @Test
    void returnsTheTotalInEuro() throws Exception {
        given(rates.toEuro(new BigDecimal("10.00"), "USD")).willReturn(new BigDecimal("9.20"));
        long id = orders.place("Ada", new BigDecimal("10.00"), "USD");

        mvc.perform(get("/orders/{id}/total", id)).andExpect(status().isOk()).andExpect(content().string("9.20"));
    }
}
```

Before 3.1, `spring.kafka.listener.auto-startup` does not exist and Spring Boot ignores it: read `autoStartup` of each
listener from a property, which stays on by default, and set `app.kafka.auto-startup=false` in the test profile:

```java
// legacy: boot 2 kafka listener
package com.acme.legacy;

import java.math.BigDecimal;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

@Component
public class OrderEvents {
    private final OrderService orders;

    public OrderEvents(OrderService orders) {
        this.orders = orders;
    }

    @KafkaListener(topics = "orders", autoStartup = "${app.kafka.auto-startup:true}")
    public void onOrder(String customer) {
        orders.place(customer, BigDecimal.TEN, "EUR");
    }
}
```
