# Spring MVC patterns

Each example ran with Spring Boot 4.2.1 on Java 25. The controller, the errors, the test, CORS and Kotlin also ran with
3.5.16, where the test slice and the Kotlin module have other packages, Kotlin on Java 21.

`Orders` stands for the application service, with `Optional<Order> find(long id)`,
`List<Order> latest(int size)` and `Order place(String sku, int quantity)`, and `Order` for a record with `id`, `sku`
and `quantity`.

## Dependencies

```xml
<!-- web: boot 4 -->
<dependency>
  <groupId>org.springframework.boot</groupId>
  <artifactId>spring-boot-starter-webmvc</artifactId>
</dependency>
<dependency>
  <groupId>org.springframework.boot</groupId>
  <artifactId>spring-boot-starter-validation</artifactId>
</dependency>
<dependency>
  <groupId>org.springframework.boot</groupId>
  <artifactId>spring-boot-starter-webmvc-test</artifactId>
  <scope>test</scope>
</dependency>
```

```xml
<!-- web: boot 3 -->
<dependency>
  <groupId>org.springframework.boot</groupId>
  <artifactId>spring-boot-starter-web</artifactId>
</dependency>
<dependency>
  <groupId>org.springframework.boot</groupId>
  <artifactId>spring-boot-starter-validation</artifactId>
</dependency>
<dependency>
  <groupId>org.springframework.boot</groupId>
  <artifactId>spring-boot-starter-test</artifactId>
  <scope>test</scope>
</dependency>
```

## The controller

```java
// web: controller
package com.acme.shop;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.UriComponentsBuilder;

@RestController
@RequestMapping("/orders")
class OrderController {
    private final Orders orders;

    OrderController(Orders orders) {
        this.orders = orders;
    }

    record PlaceOrder(@NotBlank String sku, @Min(1) int quantity) {
    }

    record OrderResponse(long id, String sku, int quantity) {
        static OrderResponse of(Order order) {
            return new OrderResponse(order.id(), order.sku(), order.quantity());
        }
    }

    @GetMapping("/{id}")
    OrderResponse get(@PathVariable long id) {
        return orders.find(id).map(OrderResponse::of).orElseThrow(() -> new OrderNotFound(id));
    }

    @GetMapping
    List<OrderResponse> latest(@RequestParam(defaultValue = "20") @Max(100) int size) {
        return orders.latest(size).stream().map(OrderResponse::of).toList();
    }

    @PostMapping
    ResponseEntity<OrderResponse> place(@Valid @RequestBody PlaceOrder request, UriComponentsBuilder uri) {
        Order order = orders.place(request.sku(), request.quantity());
        return ResponseEntity.created(uri.path("/orders/{id}").buildAndExpand(order.id()).toUri()).body(OrderResponse.of(order));
    }
}
```

```java
// web: not found
package com.acme.shop;

public class OrderNotFound extends RuntimeException {
    public OrderNotFound(long id) {
        super("Order " + id + " does not exist");
    }
}
```

## Errors as problem details

```java
// web: errors
package com.acme.shop;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

@RestControllerAdvice
class ApiErrors extends ResponseEntityExceptionHandler {
    record InvalidField(String field, String message) {
    }

    @ExceptionHandler
    ProblemDetail notFound(OrderNotFound e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
    }

    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException ex, HttpHeaders headers,
            HttpStatusCode status, WebRequest request) {
        ProblemDetail problem = ex.getBody();
        problem.setProperty("errors", ex.getFieldErrors().stream()
                .map(error -> new InvalidField(error.getField(), error.getDefaultMessage()))
                .toList());
        return handleExceptionInternal(ex, problem, headers, status, request);
    }
}
```

A body with `"quantity": 0` then answers 400 with `application/problem+json`:

```json
{"detail":"Invalid request content.","status":400,"title":"Bad Request","errors":[{"field":"quantity","message":"must be greater than or equal to 1"}]}
```

and `GET /orders/9` for an order that does not exist answers 404:

```json
{"detail":"Order 9 does not exist","status":404,"title":"Not Found"}
```

## The test

```java
// web: test
package com.acme.shop;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;

import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

@WebMvcTest(OrderController.class)
class OrderControllerTest {
    @Autowired
    MockMvcTester mvc;

    @MockitoBean
    Orders orders;

    @Test
    void placesAnOrder() {
        given(orders.place("A1", 2)).willReturn(new Order(7, "A1", 2));

        assertThat(mvc.post().uri("/orders").contentType(MediaType.APPLICATION_JSON).content("{\"sku\":\"A1\",\"quantity\":2}"))
                .hasStatus(HttpStatus.CREATED)
                .hasHeader("Location", "http://localhost/orders/7");
    }

    @Test
    void rejectsAnInvalidOrder() {
        assertThat(mvc.post().uri("/orders").contentType(MediaType.APPLICATION_JSON).content("{\"sku\":\"A1\",\"quantity\":0}"))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson().extractingPath("$.errors[0].field").isEqualTo("quantity");
    }

    @Test
    void answersNotFound() {
        given(orders.find(9)).willReturn(Optional.empty());

        assertThat(mvc.get().uri("/orders/9")).hasStatus(HttpStatus.NOT_FOUND);
    }
}
```

On Spring Boot 3.5, `WebMvcTest` is in `org.springframework.boot.test.autoconfigure.web.servlet`.

## API versions

```properties
# web: api version
spring.mvc.apiversion.use.header=API-Version
spring.mvc.apiversion.default=1.0
```

```java
// web: versioned controller
package com.acme.shop;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/products")
class ProductController {
    record ProductV1(String name) {
    }

    record ProductV2(String name, String category) {
    }

    @GetMapping(path = "/{id}", version = "1.0")
    ProductV1 v1(@PathVariable long id) {
        return new ProductV1("tea");
    }

    @GetMapping(path = "/{id}", version = "1.1+")
    ProductV2 v2(@PathVariable long id) {
        return new ProductV2("tea", "drinks");
    }
}
```

| Request | Answer |
|---|---|
| No `API-Version` header | `{"name":"tea"}` |
| `API-Version: 1.1` | `{"name":"tea","category":"drinks"}` |
| `API-Version: 1.2` | 400, until `spring.mvc.apiversion.supported=1.2` |

## CORS

```java
// web: cors
package com.acme.shop;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
class WebConfiguration implements WebMvcConfigurer {
    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/orders/**").allowedOrigins("https://shop.example.com").allowedMethods("GET", "POST");
    }
}
```

A preflight from `https://shop.example.com` gets `Access-Control-Allow-Origin: https://shop.example.com`; one from
another origin gets 403 `Invalid CORS request`.

## Kotlin

```xml
<!-- web: kotlin boot 4 -->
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
// web: kotlin controller
package com.acme.shop

import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/carts")
class CartController {
    data class AddItem(val sku: String, val quantity: Int = 1)

    @PostMapping("/{id}/items")
    fun add(@PathVariable id: Long, @RequestBody item: AddItem): AddItem = item
}
```

`{"sku":"A1"}` gives `quantity` 1; `{"quantity":2}` answers 400, because `sku` is not nullable.
