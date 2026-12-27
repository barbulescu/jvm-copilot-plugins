# Patterns for caches with Spring and Caffeine

Each block was built and run on Java 25 with Spring Boot 3.5.16 and 4.2.1, Caffeine 3.2.4 and 3.3.1, except the Kotlin
block, which ran on Spring Boot 4.2.1. The blocks leave out the `package` line.

## Dependencies and properties

```xml
<dependency>
  <groupId>org.springframework.boot</groupId>
  <artifactId>spring-boot-starter-cache</artifactId>
</dependency>
<dependency>
  <groupId>com.github.ben-manes.caffeine</groupId>
  <artifactId>caffeine</artifactId>
</dependency>
<!-- Tests on Spring Boot 4: spring-boot-starter-cache-test, it has @AutoConfigureCache -->
```

```properties
# For every cache that has no settings of its own
spring.cache.caffeine.spec=maximumSize=10000,expireAfterWrite=10m,recordStats
```

`@EnableCaching` on one configuration class, such as the application class.

## A size and a time to live for each cache

A cache registered here keeps its own settings; `spring.cache.caffeine.spec` applies only to the caches that Spring
creates by name at the first call. On Spring Boot 3.5 the customizer is
`org.springframework.boot.autoconfigure.cache.CacheManagerCustomizer`.

```java
// cache: caffeine
import com.github.benmanes.caffeine.cache.Caffeine;
import java.time.Duration;
import org.springframework.boot.cache.autoconfigure.CacheManagerCustomizer;
import org.springframework.cache.caffeine.CaffeineCacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class CaffeineCaches {

    @Bean
    CacheManagerCustomizer<CaffeineCacheManager> customCaches() {
        return manager -> {
            manager.registerCustomCache("prices", Caffeine.newBuilder()
                    .expireAfterWrite(Duration.ofSeconds(30))
                    .maximumSize(10_000)
                    .recordStats()
                    .build());
            manager.registerCustomCache("products", Caffeine.newBuilder()
                    .expireAfterWrite(Duration.ofMinutes(10))
                    .maximumSize(1_000)
                    .recordStats()
                    .build());
        };
    }
}
```

## The service

```java
// cache: catalog
import java.math.BigDecimal;
import org.springframework.cache.annotation.CacheConfig;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.CachePut;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;

@Service
@CacheConfig(cacheNames = "products")
public class ProductCatalog {
    private final ProductClient client;

    ProductCatalog(ProductClient client) {
        this.client = client;
    }

    /** A product that is not found is not cached: it may be created soon. */
    @Cacheable(key = "#id", unless = "#result == null")
    public Product find(long id) {
        return client.find(id);
    }

    /** The same type as find, under the same key. */
    @CachePut(key = "#result.id()")
    public Product save(Product product) {
        return client.save(product);
    }

    @CacheEvict(key = "#id")
    public void delete(long id) {
        client.delete(id);
    }

    /** One call for each product, even when many requests ask for it at once. */
    @Cacheable(cacheNames = "prices", key = "#id", sync = true)
    public BigDecimal price(long id) {
        return client.price(id);
    }
}
```

`Product` is a record, `ProductClient` the interface of the other service. A method that returns `Optional<Product>`
works with the same `unless`: `#result` is the content, so an empty `Optional` is not cached.

## The test

```java
// cache: catalog test
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cache.CacheManager;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@SpringBootTest
class ProductCatalogTest {
    @MockitoBean
    ProductClient client;

    @Autowired
    ProductCatalog catalog;

    @Autowired
    CacheManager cacheManager;

    /** The caches live as long as the test context, which other test classes share. */
    @BeforeEach
    void clearCaches() {
        cacheManager.getCacheNames().forEach(name -> cacheManager.getCache(name).clear());
    }

    @Test
    void callsTheServiceOnceForEachProduct() {
        when(client.find(1)).thenReturn(new Product(1, "tea"));
        catalog.find(1);
        catalog.find(1);
        verify(client, times(1)).find(1);
    }

    @Test
    void doesNotCacheAMissingProduct() {
        catalog.find(2);
        catalog.find(2);
        verify(client, times(2)).find(2);
    }

    @Test
    void saveReplacesTheCachedProduct() {
        when(client.find(3)).thenReturn(new Product(3, "tea"));
        when(client.save(any())).thenAnswer(call -> call.getArgument(0));
        catalog.find(3);
        catalog.save(new Product(3, "green tea"));
        assertThat(catalog.find(3).name()).isEqualTo("green tea");
        verify(client, times(1)).find(3);
    }

    @Test
    void deleteEvicts() {
        when(client.find(4)).thenReturn(new Product(4, "tea"));
        catalog.find(4);
        catalog.delete(4);
        catalog.find(4);
        verify(client, times(2)).find(4);
    }
}
```

To run a test without any cache: `@AutoConfigureCache` on the test class, or `spring.cache.type=none`. Both give a
`NoOpCacheManager`.

## Evict and put after the commit

`@CacheEvict` evicts when the method returns. When the method runs inside a transaction that its caller started,
another request can read the old row before the commit and cache it again, until the time to live ends. With this cache
manager, puts and evictions inside a transaction wait for the commit. Spring Boot then creates no cache manager, so the
`spring.cache.*` properties and the customizers no longer apply; the metrics still work.

```java
// cache: transaction-aware
import com.github.benmanes.caffeine.cache.Caffeine;
import java.time.Duration;
import org.springframework.cache.CacheManager;
import org.springframework.cache.caffeine.CaffeineCacheManager;
import org.springframework.cache.transaction.TransactionAwareCacheManagerProxy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class TransactionAwareCaches {

    @Bean
    CacheManager cacheManager() {
        CaffeineCacheManager caffeine = new CaffeineCacheManager();
        caffeine.setCaffeine(Caffeine.newBuilder()
                .expireAfterWrite(Duration.ofMinutes(10))
                .maximumSize(10_000)
                .recordStats());
        caffeine.registerCustomCache("prices", Caffeine.newBuilder()
                .expireAfterWrite(Duration.ofSeconds(30))
                .maximumSize(10_000)
                .recordStats()
                .build());
        return new TransactionAwareCacheManagerProxy(caffeine);
    }
}
```

## CompletableFuture, Mono and Flux

Caffeine needs its async mode for these results; without it the call fails with
`No Caffeine AsyncCache available: set CaffeineCacheManager.setAsyncCacheMode(true)`. Methods that return a value
work in both modes.

```properties
# Spring Boot 4.2. Spring Boot 3.5 ignores this property.
spring.cache.caffeine.cache-mode=async
```

```java
// cache: async on Spring Boot 3.5
import org.springframework.boot.autoconfigure.cache.CacheManagerCustomizer;
import org.springframework.cache.caffeine.CaffeineCacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class AsyncCaffeine {
    @Bean
    CacheManagerCustomizer<CaffeineCacheManager> asyncMode() {
        return manager -> manager.setAsyncCacheMode(true);
    }
}
```

## Kotlin

The class needs the `kotlin-spring` compiler plugin, which opens classes with `@Service` and the other Spring
annotations; without it the context does not start. A `suspend` function is cached in both modes of Caffeine: the
key leaves out the `Continuation`, and the cache holds the result itself.

```kotlin
// cache: kotlin
import java.math.BigDecimal
import org.springframework.cache.annotation.Cacheable
import org.springframework.stereotype.Service

interface RateClient {
    suspend fun rate(currency: String): BigDecimal
}

@Service
class ExchangeRates(private val client: RateClient) {
    @Cacheable("rates")
    suspend fun rate(currency: String): BigDecimal = client.rate(currency)
}
```

## Metrics for a cache created later

Spring Boot binds metrics only to the caches that exist at the start: the ones in `spring.cache.cache-names` and the
registered ones. For a cache that Spring creates by name at the first call, bind it yourself with
`CacheMetricsRegistrar.bindCacheToRegistry(cache)`. It is in `org.springframework.boot.cache.metrics` on Spring Boot 4,
and in `org.springframework.boot.actuate.metrics.cache` on Spring Boot 3.5. Without `recordStats`, Micrometer registers
only `cache.size`.
