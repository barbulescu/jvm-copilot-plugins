# Resilience patterns

Each example ran on Java 25, with Spring Boot 4.2.1 (Spring Framework 7.1.1) and, for Resilience4j and Spring Retry,
also Spring Boot 3.5.16. `StockApi` stands for the client of the inventory service, such as an HTTP interface, and
`StockUnavailableException` for what it throws on a 503.

## Spring Framework 7

Switch the annotations on once:

```java
// resilience: config
package com.acme.shop;

import org.springframework.context.annotation.Configuration;
import org.springframework.resilience.annotation.EnableResilientMethods;

@Configuration
@EnableResilientMethods
public class ResilienceConfiguration {
}
```

Retry twice, after 100 ms and 200 ms, each with up to 20 ms of jitter:

```java
// resilience: retry
package com.acme.shop;

import org.springframework.resilience.annotation.Retryable;
import org.springframework.stereotype.Service;

@Service
public class Stock {
    private final StockApi api;

    public Stock(StockApi api) {
        this.api = api;
    }

    @Retryable(includes = StockUnavailableException.class, maxRetries = 2, delay = 100, multiplier = 2, jitter = 20)
    public int available(String sku) {
        return api.stock(sku);
    }
}
```

The same in Kotlin; the `kotlin-spring` compiler plugin opens the class, so that Spring can proxy it:

```kotlin
// resilience: kotlin retry
package com.acme.shop

import org.springframework.resilience.annotation.Retryable
import org.springframework.stereotype.Service

@Service
class Stock(private val api: StockApi) {
    @Retryable(includes = [StockUnavailableException::class], maxRetries = 2, delay = 100, multiplier = 2.0, jitter = 20)
    fun available(sku: String): Int = api.stock(sku)
}
```

The test counts the calls:

```java
// resilience: retry test
package com.acme.shop;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@SpringBootTest
class StockTest {
    @MockitoBean
    StockApi api;

    @Autowired
    Stock stock;

    @Test
    void retriesTwiceThenAnswers() {
        when(api.stock("A1")).thenThrow(new StockUnavailableException()).thenThrow(new StockUnavailableException()).thenReturn(7);

        assertThat(stock.available("A1")).isEqualTo(7);
        verify(api, times(3)).stock("A1");
    }

    @Test
    void doesNotRetryOtherErrors() {
        when(api.stock("A1")).thenThrow(new IllegalArgumentException("unknown sku"));

        assertThatThrownBy(() -> stock.available("A1")).isInstanceOf(IllegalArgumentException.class);
        verify(api, times(1)).stock("A1");
    }
}
```

In code instead of an annotation; `invoke` throws the last exception as it is, `execute` wraps it in the checked
`RetryException`:

```java
// resilience: retry template
var template = new RetryTemplate(RetryPolicy.builder()
        .includes(StockUnavailableException.class)
        .maxRetries(2)
        .delay(Duration.ofMillis(100))
        .multiplier(2)
        .build());
int available = template.invoke(() -> api.stock(sku));
```

## Resilience4j

Spring Boot 4:

```xml
<!-- resilience: resilience4j boot 4 -->
<dependency>
  <groupId>io.github.resilience4j</groupId>
  <artifactId>resilience4j-spring-boot4</artifactId>
  <version>2.4.0</version>
</dependency>
<dependency>
  <groupId>org.springframework.boot</groupId>
  <artifactId>spring-boot-starter-aspectj</artifactId>
</dependency>
```

Spring Boot 3:

```xml
<!-- resilience: resilience4j boot 3 -->
<dependency>
  <groupId>io.github.resilience4j</groupId>
  <artifactId>resilience4j-spring-boot3</artifactId>
  <version>2.4.0</version>
</dependency>
<dependency>
  <groupId>org.springframework.boot</groupId>
  <artifactId>spring-boot-starter-aop</artifactId>
</dependency>
```

The breaker decides after 5 calls in a window of 10, and stays open for 10 seconds; the retry makes 3 calls and
does not retry a call that the open breaker refused:

```properties
# resilience: resilience4j properties
resilience4j.circuitbreaker.instances.inventory.sliding-window-size=10
resilience4j.circuitbreaker.instances.inventory.minimum-number-of-calls=5
resilience4j.circuitbreaker.instances.inventory.failure-rate-threshold=50
resilience4j.circuitbreaker.instances.inventory.wait-duration-in-open-state=10s
resilience4j.retry.instances.inventory.max-attempts=3
resilience4j.retry.instances.inventory.wait-duration=100ms
resilience4j.retry.instances.inventory.ignore-exceptions=io.github.resilience4j.circuitbreaker.CallNotPermittedException
```

The fallback goes on `@Retry`, the outer of the two:

```java
// resilience: resilience4j service
package com.acme.shop;

import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import org.springframework.stereotype.Service;

@Service
public class Stock {
    private final StockApi api;

    public Stock(StockApi api) {
        this.api = api;
    }

    @Retry(name = "inventory", fallbackMethod = "unknown")
    @CircuitBreaker(name = "inventory")
    public int available(String sku) {
        return api.stock(sku);
    }

    private int unknown(String sku, Throwable cause) {
        return -1;
    }
}
```

When the inventory service is down, the first call makes 3 attempts, the second 2 until the breaker opens, and the
third none:

```java
// resilience: resilience4j test
package com.acme.shop;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@SpringBootTest
class StockTest {
    @MockitoBean
    StockApi api;

    @Autowired
    Stock stock;

    @Autowired
    CircuitBreakerRegistry breakers;

    @Test
    void opensTheBreaker() {
        when(api.stock("A1")).thenThrow(new StockUnavailableException());

        assertThat(stock.available("A1")).isEqualTo(-1);
        assertThat(stock.available("A1")).isEqualTo(-1);
        assertThat(stock.available("A1")).isEqualTo(-1);

        verify(api, times(5)).stock("A1");
        assertThat(breakers.circuitBreaker("inventory").getState()).isEqualTo(CircuitBreaker.State.OPEN);
    }
}
```

## Spring Retry on Spring Boot 3.5

```xml
<!-- resilience: spring retry boot 3 -->
<dependency>
  <groupId>org.springframework.retry</groupId>
  <artifactId>spring-retry</artifactId>
</dependency>
<dependency>
  <groupId>org.springframework.boot</groupId>
  <artifactId>spring-boot-starter-aop</artifactId>
</dependency>
```

```java
// resilience: spring retry
package com.acme.shop;

import org.springframework.context.annotation.Configuration;
import org.springframework.retry.annotation.Backoff;
import org.springframework.retry.annotation.EnableRetry;
import org.springframework.retry.annotation.Retryable;
import org.springframework.stereotype.Service;

@Configuration
@EnableRetry
class RetryConfiguration {
}

@Service
public class Stock {
    private final StockApi api;

    public Stock(StockApi api) {
        this.api = api;
    }

    @Retryable(retryFor = StockUnavailableException.class, maxAttempts = 3, backoff = @Backoff(delay = 100, multiplier = 2))
    public int available(String sku) {
        return api.stock(sku);
    }
}
```

`maxAttempts = 3` makes 3 calls, as `maxRetries = 2` does in Spring Framework 7; the test of the Spring Framework
example passes unchanged.
