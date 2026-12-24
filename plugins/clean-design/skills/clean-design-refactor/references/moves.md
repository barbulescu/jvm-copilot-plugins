# Moves on a sample

The check compiles the sample before the moves, after the first move, and after all moves, runs `ShopTest` and the
metrics test of the `clean-design-assess` skill on each, and compares the cycles with this page. It runs the Spring
Modulith test on Spring Boot 3.5 with Spring Modulith 1.4.14 and on 4.2 with 2.2.0.

## The sample before

`order.OrderService` places an order: it asks `customer.CustomerService` whether the customer is loyal, computes the
price, saves the order, calls `billing.InvoiceService` and sends a mail through the static `util.Mailer`.
`CustomerService` asks `OrderService` how many orders the customer has, and `InvoiceService` reads `order.Order`. Two
cycles: `order` and `customer`, `order` and `billing`.

```java
// moves: before order service
package com.acme.shop.order;

import com.acme.shop.billing.InvoiceService;
import com.acme.shop.customer.Customer;
import com.acme.shop.customer.CustomerService;
import com.acme.shop.util.Mailer;
import java.math.BigDecimal;

public class OrderService {
    private final OrderRepository orders;
    private final CustomerService customers;
    private final InvoiceService invoices;

    public OrderService(OrderRepository orders, CustomerService customers, InvoiceService invoices) {
        this.orders = orders;
        this.customers = customers;
        this.invoices = invoices;
    }

    public Order place(long id, long customerId, BigDecimal amount) {
        Customer customer = customers.find(customerId);
        BigDecimal total = customer.loyal() ? amount.multiply(new BigDecimal("0.90")) : amount;
        Order order = orders.save(new Order(id, customerId, total));
        invoices.invoice(order);
        Mailer.send(customer.email(), "Order " + id + " placed: " + total);
        return order;
    }

    public int countOrdersOf(long customerId) {
        return orders.findByCustomer(customerId).size();
    }
}
```

```java
// moves: before customer service
package com.acme.shop.customer;

import com.acme.shop.order.OrderService;
import java.util.HashMap;
import java.util.Map;

public class CustomerService {
    private final Map<Long, String> emails = new HashMap<>();
    private OrderService orders;

    public void setOrders(OrderService orders) {
        this.orders = orders;
    }

    public void register(long id, String email) {
        emails.put(id, email);
    }

    public Customer find(long id) {
        return new Customer(id, emails.get(id), orders.countOrdersOf(id) >= 3);
    }
}
```

The setter exists only to close the cycle at runtime: a sign that the design is wrong, not the wiring.

## The safety net

`Shop` is the entry point that the moves do not change: its methods stay, only its wiring inside `create()` changes.

```java
// moves: characterization test
package com.acme.shop;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.acme.shop.util.Mailer;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ShopTest {
    private final Shop shop = Shop.create();

    @BeforeEach
    void clearMails() {
        Mailer.SENT.clear();
    }

    @Test
    void newCustomerPaysTheFullPrice() {
        shop.register(1, "ada@example.com");

        assertEquals(new BigDecimal("100"), shop.place(10, 1, new BigDecimal("100")).amount());
        assertEquals(List.of("Invoice for order 10: 100"), shop.invoices());
        assertEquals(List.of("ada@example.com: Order 10 placed: 100"), Mailer.SENT);
    }

    @Test
    void customerWithThreeOrdersGetsTenPercentOff() {
        shop.register(1, "ada@example.com");
        for (int id = 1; id <= 3; id++) {
            shop.place(id, 1, new BigDecimal("100"));
        }

        assertEquals(new BigDecimal("90.00"), shop.place(4, 1, new BigDecimal("100")).amount());
    }
}
```

## Move 1: invert the dependency

`customer` says what it needs in its own package; `order` provides it. The constructor takes it, so the setter goes.

```java
// moves: order history
package com.acme.shop.customer;

public interface OrderHistory {
    int countOrdersOf(long customerId);
}
```

```java
// moves: customer service
package com.acme.shop.customer;

import java.util.HashMap;
import java.util.Map;

public class CustomerService {
    private final Map<Long, String> emails = new HashMap<>();
    private final OrderHistory history;

    public CustomerService(OrderHistory history) {
        this.history = history;
    }

    public void register(long id, String email) {
        emails.put(id, email);
    }

    public Customer find(long id) {
        return new Customer(id, emails.get(id), history.countOrdersOf(id) >= 3);
    }
}
```

```java
// moves: order repository
package com.acme.shop.order;

import com.acme.shop.customer.OrderHistory;
import java.util.ArrayList;
import java.util.List;

public class OrderRepository implements OrderHistory {
    private final List<Order> orders = new ArrayList<>();

    public Order save(Order order) {
        orders.add(order);
        return order;
    }

    public List<Order> findByCustomer(long customerId) {
        return orders.stream().filter(order -> order.customerId() == customerId).toList();
    }

    @Override
    public int countOrdersOf(long customerId) {
        return findByCustomer(customerId).size();
    }
}
```

In `Shop.create()`, `new CustomerService(repository)` replaces `new CustomerService()` and `setOrders`. The cycle rule
now reports only `Slice billing -> Slice order -> Slice billing`.

## Move 2: let billing listen

`order` announces a placed order; `billing` listens. `order` no longer knows that invoices exist.

```java
// moves: order listener
package com.acme.shop.order;

public interface OrderListener {
    void placed(Order order);
}
```

```java
// moves: invoice service
package com.acme.shop.billing;

import com.acme.shop.order.Order;
import com.acme.shop.order.OrderListener;
import java.util.ArrayList;
import java.util.List;

public class InvoiceService implements OrderListener {
    private final List<String> invoices = new ArrayList<>();

    @Override
    public void placed(Order order) {
        invoices.add("Invoice for order " + order.id() + ": " + order.amount());
    }

    public List<String> invoices() {
        return List.copyOf(invoices);
    }
}
```

With Spring, a `List<OrderListener>` constructor parameter receives every bean that implements it, or `billing` uses
`@EventListener` on an `OrderPlaced` event that `order` publishes.

## Move 3: inject the mailer

```java
// moves: notifier
package com.acme.shop.order;

@FunctionalInterface
public interface Notifier {
    void send(String to, String text);
}
```

The wiring passes `Mailer::send`: production behavior stays, and a test can pass a list instead.

## Move 4: pull out the price rule

```java
// moves: pricing
package com.acme.shop.order;

import com.acme.shop.customer.Customer;
import java.math.BigDecimal;

final class Pricing {
    private static final BigDecimal LOYALTY_FACTOR = new BigDecimal("0.90");

    private Pricing() {
    }

    static BigDecimal total(Customer customer, BigDecimal amount) {
        return customer.loyal() ? amount.multiply(LOYALTY_FACTOR) : amount;
    }
}
```

A rule that takes values and returns a value needs no mocks to test, see the `junit-code` skill.

## After the moves

```java
// moves: order service
package com.acme.shop.order;

import com.acme.shop.customer.Customer;
import com.acme.shop.customer.CustomerService;
import java.math.BigDecimal;
import java.util.List;

public class OrderService {
    private final OrderRepository orders;
    private final CustomerService customers;
    private final List<OrderListener> listeners;
    private final Notifier notifier;

    public OrderService(OrderRepository orders, CustomerService customers, List<OrderListener> listeners, Notifier notifier) {
        this.orders = orders;
        this.customers = customers;
        this.listeners = List.copyOf(listeners);
        this.notifier = notifier;
    }

    public Order place(long id, long customerId, BigDecimal amount) {
        Customer customer = customers.find(customerId);
        Order order = orders.save(new Order(id, customerId, Pricing.total(customer, amount)));
        listeners.forEach(listener -> listener.placed(order));
        notifier.send(customer.email(), "Order " + id + " placed: " + order.amount());
        return order;
    }
}
```

```java
// moves: wiring
public static Shop create() {
    OrderRepository repository = new OrderRepository();
    CustomerService customers = new CustomerService(repository);
    InvoiceService invoices = new InvoiceService();
    OrderService orders = new OrderService(repository, customers, List.of(invoices), Mailer::send);
    return new Shop(customers, orders, invoices);
}
```

`countOrdersOf` left `OrderService` with move 1, once nothing called it. `ShopTest` passes unchanged, the cycle rule
passes, and the metrics test prints `CCD 7, ACD 1.75, RACD 0.44, NCCD 0.88`, from `NCCD 1.63` before.

## Spring Modulith

```java
// moves: modules test
package com.acme.shop;

import org.junit.jupiter.api.Test;
import org.springframework.modulith.core.ApplicationModules;

class ModulesTest {
    @Test
    void modulesAreValid() {
        ApplicationModules.of(ShopApplication.class).verify();
    }
}
```

On a Spring Boot version of the sample where `customer` and `order` call each other and `billing` uses
`order.internal.OrderRecord`, it fails with:

```text
- Cycle detected: Slice customer ->
                Slice order ->
                Slice customer
- Module 'billing' depends on non-exposed type com.acme.shop.order.internal.OrderRecord within module 'order'!
```

Move 1 removes the cycle. Moving `OrderRecord` to the base package `order` makes it part of the module's API; keep it
internal instead, and give `billing` what it needs through a type in `order`, when `billing` should not see it.
