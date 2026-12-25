# Spring WebFlux patterns

Each example ran with Spring Boot 4.2.1 and 3.5.16 on Java 25, Kotlin on 3.5 with Java 21, where the test slice and the
Kotlin module have other packages.

`Orders` stands for a reactive service with `Mono<Order> find(long id)`, `Flux<Order> latest(int size)` and
`Mono<Order> place(String sku, int quantity)`, `Order` for a record with `id`, `sku` and `quantity`, and `LegacyPrices`
for a blocking client with `BigDecimal price(String sku)`.

## Dependencies

```xml
<!-- webflux: boot 4 -->
<dependency>
  <groupId>org.springframework.boot</groupId>
  <artifactId>spring-boot-starter-webflux</artifactId>
</dependency>
<dependency>
  <groupId>org.springframework.boot</groupId>
  <artifactId>spring-boot-starter-validation</artifactId>
</dependency>
<dependency>
  <groupId>org.springframework.boot</groupId>
  <artifactId>spring-boot-starter-webflux-test</artifactId>
  <scope>test</scope>
</dependency>
```

On Spring Boot 3.5 the test starter is `spring-boot-starter-test`.

## The controller

```java
// webflux: controller
package com.acme.shop;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import java.math.BigDecimal;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.UriComponentsBuilder;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

@RestController
@RequestMapping("/orders")
class OrderController {
    private final Orders orders;
    private final LegacyPrices prices;

    OrderController(Orders orders, LegacyPrices prices) {
        this.orders = orders;
        this.prices = prices;
    }

    record PlaceOrder(@NotBlank String sku, @Min(1) int quantity) {
    }

    record OrderResponse(long id, String sku, int quantity) {
        static OrderResponse of(Order order) {
            return new OrderResponse(order.id(), order.sku(), order.quantity());
        }
    }

    @GetMapping("/{id}")
    Mono<OrderResponse> get(@PathVariable long id) {
        return orders.find(id).map(OrderResponse::of).switchIfEmpty(Mono.error(() -> new OrderNotFound(id)));
    }

    @GetMapping(produces = MediaType.APPLICATION_NDJSON_VALUE)
    Flux<OrderResponse> latest(@RequestParam(defaultValue = "20") @Max(100) int size) {
        return orders.latest(size).map(OrderResponse::of);
    }

    @PostMapping
    Mono<ResponseEntity<OrderResponse>> place(@Valid @RequestBody PlaceOrder request, UriComponentsBuilder uri) {
        return orders.place(request.sku(), request.quantity())
                .map(order -> ResponseEntity.created(uri.path("/orders/{id}").buildAndExpand(order.id()).toUri()).body(OrderResponse.of(order)));
    }

    @GetMapping("/price/{sku}")
    Mono<BigDecimal> price(@PathVariable String sku) {
        return Mono.fromCallable(() -> prices.price(sku)).subscribeOn(Schedulers.boundedElastic());
    }
}
```

```java
// webflux: not found
package com.acme.shop;

public class OrderNotFound extends RuntimeException {
    public OrderNotFound(long id) {
        super("Order " + id + " does not exist");
    }
}
```

## Errors as problem details

```java
// webflux: errors
package com.acme.shop;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.bind.support.WebExchangeBindException;
import org.springframework.web.reactive.result.method.annotation.ResponseEntityExceptionHandler;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

@RestControllerAdvice
class ApiErrors extends ResponseEntityExceptionHandler {
    record InvalidField(String field, String message) {
    }

    @ExceptionHandler
    ProblemDetail notFound(OrderNotFound e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
    }

    @Override
    protected Mono<ResponseEntity<Object>> handleWebExchangeBindException(WebExchangeBindException ex, HttpHeaders headers,
            HttpStatusCode status, ServerWebExchange exchange) {
        ProblemDetail problem = ex.getBody();
        problem.setProperty("errors", ex.getFieldErrors().stream()
                .map(error -> new InvalidField(error.getField(), error.getDefaultMessage()))
                .toList());
        return handleExceptionInternal(ex, problem, headers, status, exchange);
    }
}
```

A body with `"quantity": 0` then answers 400 with `application/problem+json` and
`"errors":[{"field":"quantity","message":"must be greater than or equal to 1"}]`, and `GET /orders/9` for an order that
does not exist answers 404 with `"detail":"Order 9 does not exist"`.

## The test

```java
// webflux: test
package com.acme.shop;

import static org.mockito.BDDMockito.given;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webflux.test.autoconfigure.WebFluxTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@WebFluxTest(OrderController.class)
class OrderControllerTest {
    @Autowired
    WebTestClient client;

    @MockitoBean
    Orders orders;

    @MockitoBean
    LegacyPrices prices;

    @Test
    void placesAnOrder() {
        given(orders.place("A1", 2)).willReturn(Mono.just(new Order(7, "A1", 2)));

        client.post().uri("/orders").contentType(MediaType.APPLICATION_JSON).bodyValue("{\"sku\":\"A1\",\"quantity\":2}")
                .exchange()
                .expectStatus().isCreated()
                .expectHeader().valueEquals("Location", "/orders/7")
                .expectBody().jsonPath("$.id").isEqualTo(7);
    }

    @Test
    void rejectsAnInvalidOrder() {
        client.post().uri("/orders").contentType(MediaType.APPLICATION_JSON).bodyValue("{\"sku\":\"A1\",\"quantity\":0}")
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody().jsonPath("$.errors[0].field").isEqualTo("quantity");
    }

    @Test
    void answersNotFound() {
        given(orders.find(9)).willReturn(Mono.empty());

        client.get().uri("/orders/9").exchange().expectStatus().isNotFound();
    }

    @Test
    void streamsTheLatestOrders() {
        given(orders.latest(20)).willReturn(Flux.just(new Order(1, "A1", 2), new Order(2, "B2", 1)));

        client.get().uri("/orders").accept(MediaType.APPLICATION_NDJSON)
                .exchange()
                .expectStatus().isOk()
                .expectHeader().contentType(MediaType.APPLICATION_NDJSON)
                .expectBodyList(OrderController.OrderResponse.class).hasSize(2);
    }
}
```

On Spring Boot 3.5, `WebFluxTest` is in `org.springframework.boot.test.autoconfigure.web.reactive`. `Location` is
relative here because `WebTestClient` sends no host.

## Context propagation

```properties
# webflux: context propagation
spring.reactor.context-propagation=auto
```

With `io.micrometer:context-propagation` on the classpath, values in the Reactor context reach `ThreadLocal`s that have a
`ThreadLocalAccessor`, such as the MDC of Micrometer Tracing, after each thread switch. The setting turns on a global
Reactor hook, so it stays on for later tests in the same JVM.

## Kotlin

```xml
<!-- webflux: kotlin -->
<dependency>
  <groupId>org.jetbrains.kotlinx</groupId>
  <artifactId>kotlinx-coroutines-reactor</artifactId>
</dependency>
<dependency>
  <groupId>tools.jackson.module</groupId>
  <artifactId>jackson-module-kotlin</artifactId>
</dependency>
<dependency>
  <groupId>org.jetbrains.kotlin</groupId>
  <artifactId>kotlin-reflect</artifactId>
</dependency>
```

```kotlin
// webflux: kotlin controller
package com.acme.shop

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException

@RestController
@RequestMapping("/products")
class ProductController {
    data class Product(val id: Long, val name: String)

    @GetMapping("/{id}")
    suspend fun product(@PathVariable id: Long): Product {
        delay(10)
        if (id == 404L) throw ResponseStatusException(HttpStatus.NOT_FOUND)
        return Product(id, "tea")
    }

    @GetMapping(produces = [MediaType.APPLICATION_NDJSON_VALUE])
    fun products(): Flow<Product> = flow {
        for (id in 1L..3L) {
            delay(5)
            emit(Product(id, "tea"))
        }
    }
}
```

`GET /products/404` answers 404, and `GET /products` streams one JSON object per line.
