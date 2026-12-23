# Spring test patterns

The examples use the imports of Spring Boot 4. The test of this skill runs each block that starts with
`// spring-test: 3.4` on Spring Boot 4.2 as it is, and on Spring Boot 3.5 with the imports of 3.5, from the table in
`spring-test-upgrade`. Blocks with `// spring-test: 4.0` run on Spring Boot 4.2 only. Each block has the application code
it tests, so that it runs as it is.

## A controller with MockMvcTester

`@WebMvcTest` starts only the web layer of the controllers you name: their filters, converters, validation and security.
`MockMvcTester` (Spring Boot 3.4+) checks the response with AssertJ.

```java
// spring-test: 3.4
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;

@WebMvcTest(OrderController.class)
class OrderControllerTest {

    @Autowired
    MockMvcTester mvc;

    @MockitoBean
    OrderService orders;

    @Test
    void returnsTheOrder() {
        given(orders.find(42)).willReturn(Optional.of(new Order(42, "SHIPPED")));

        assertThat(mvc.get().uri("/orders/{id}", 42))
                .hasStatusOk()
                .bodyJson().extractingPath("$.status").isEqualTo("SHIPPED");
    }

    @Test
    void answers404ForAnUnknownOrder() {
        given(orders.find(7)).willReturn(Optional.empty());

        assertThat(mvc.get().uri("/orders/{id}", 7)).hasStatus(HttpStatus.NOT_FOUND);
    }
}

record Order(long id, String status) {
}

interface OrderService {
    Optional<Order> find(long id);
}

@RestController
class OrderController {
    private final OrderService orders;

    OrderController(OrderService orders) {
        this.orders = orders;
    }

    @GetMapping("/orders/{id}")
    Order find(@PathVariable long id) {
        return orders.find(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }
}
```

Before Spring Boot 3.4, inject `MockMvc` and use `andExpect(status().isOk())` and `jsonPath("$.status")`.

## The same in Kotlin

```kotlin
// spring-test: 3.4
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.BDDMockito.given
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest
import org.springframework.http.HttpStatus
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.assertj.MockMvcTester
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException

@WebMvcTest(InvoiceController::class)
class InvoiceControllerTest(@Autowired val mvc: MockMvcTester) {

    @MockitoBean
    lateinit var invoices: InvoiceService

    @Test
    fun `returns the invoice`() {
        given(invoices.find(1)).willReturn(Invoice(1, 99))

        assertThat(mvc.get().uri("/invoices/{id}", 1))
            .hasStatusOk()
            .bodyJson().extractingPath("$.total").isEqualTo(99)
    }

    @Test
    fun `answers 404 for an unknown invoice`() {
        assertThat(mvc.get().uri("/invoices/{id}", 2)).hasStatus(HttpStatus.NOT_FOUND)
    }
}

data class Invoice(val id: Long, val total: Int)

interface InvoiceService {
    fun find(id: Long): Invoice?
}

@RestController
class InvoiceController(private val invoices: InvoiceService) {

    @GetMapping("/invoices/{id}")
    fun find(@PathVariable id: Long): Invoice = invoices.find(id) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
}
```

A mock answers `null` for a call that the test did not stub, so the second test needs no `given`.

## One setup for many test classes

A composed annotation keeps the setup of the test classes the same, so they share one context. `@MockitoBean(types = ...)`
on the annotation declares the mocks (Spring Boot 3.4.2+). A test gets a mock by injecting its type.

```java
// spring-test: 3.4
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;

@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@SpringBootTest
@AutoConfigureMockMvc
@MockitoBean(types = {PaymentGateway.class, ReceiptPrinter.class})
@interface ShopTest {
}

@ShopTest
class CheckoutTest {

    @Autowired
    MockMvcTester mvc;

    @Autowired
    PaymentGateway payments;

    @Test
    void chargesTheCart() {
        assertThat(mvc.post().uri("/checkout/{cart}", 5)).hasStatusOk();

        verify(payments).charge(5);
    }
}

@ShopTest
class ReceiptTest {

    @Autowired
    MockMvcTester mvc;

    @Autowired
    ReceiptPrinter printer;

    @Test
    void printsTheReceipt() {
        assertThat(mvc.post().uri("/checkout/{cart}", 6)).hasStatusOk();

        verify(printer).print(6);
    }
}

interface PaymentGateway {
    void charge(long cart);
}

interface ReceiptPrinter {
    void print(long cart);
}

@RestController
class CheckoutController {
    private final PaymentGateway payments;
    private final ReceiptPrinter printer;

    CheckoutController(PaymentGateway payments, ReceiptPrinter printer) {
        this.payments = payments;
        this.printer = printer;
    }

    @PostMapping("/checkout/{cart}")
    void checkout(@PathVariable long cart) {
        payments.charge(cart);
        printer.print(cart);
    }
}
```

`@MockitoBean` resets each mock after each test, so `verify` counts only the calls of the test.

## Error responses on a real server

MockMvc does not forward an error to `/error`, so it does not see the JSON error that the application sends. Test error
bodies against a real server, with `RestTestClient` (Spring Boot 4.0+):

```java
// spring-test: 4.0
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
class ReportErrorTest {

    @Autowired
    RestTestClient client;

    @Test
    void answersWithAJsonError() {
        client.get().uri("/reports/{id}", 7)
                .exchange()
                .expectStatus().isNotFound()
                .expectBody().jsonPath("$.status").isEqualTo(404);
    }
}

@RestController
class ReportController {

    @GetMapping("/reports/{id}")
    String find(@PathVariable long id) {
        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No report " + id);
    }
}
```

Without `@AutoConfigureRestTestClient` there is no `RestTestClient` bean. Before Spring Boot 4.0, inject `TestRestTemplate`;
it needs no annotation there.

## Count the contexts

Add this to `src/test/resources/application.properties`, run the suite, and read the last line that starts with
`Spring test ApplicationContext cache statistics`. `missCount` is the number of contexts that Spring started.

```properties
logging.level.org.springframework.test.context.cache=debug
```
