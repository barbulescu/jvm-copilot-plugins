# Knowledge in one place

Coupling that no import shows: a rule copied into two features, a number whose meaning several places know, one feature
that reads another feature's model field by field. The check builds this sample before and after the moves, runs
`StoreTest`, the metrics test of the `clean-design-assess` skill and the guard rule on both, and compares the output with
this page.

## The sample before

`order` prices and cancels orders, `billing` refunds cancelled orders, and `util.StoreUtils` formats for both. Three
places know that status `2` means shipped and `3` cancelled, two know that a customer with three earlier orders is gold,
and `billing` reads `order.Order` field by field.

```java
// knowledge: before order
package com.acme.store.order;

import java.math.BigDecimal;

public record Order(long id, int previousOrders, BigDecimal amount, int status) {
}
```

```java
// knowledge: before order service
package com.acme.store.order;

import com.acme.store.util.StoreUtils;
import java.math.BigDecimal;

public class OrderService {
    public BigDecimal price(Order order) {
        return order.previousOrders() >= 3 ? order.amount().multiply(new BigDecimal("0.90")) : order.amount();
    }

    public Order cancel(Order order) {
        if (order.status() == 2) {
            throw new IllegalStateException("Order " + StoreUtils.orderNumber(order.id()) + " is shipped");
        }
        return new Order(order.id(), order.previousOrders(), order.amount(), 3);
    }
}
```

```java
// knowledge: before refunds
package com.acme.store.billing;

import com.acme.store.order.Order;
import com.acme.store.util.StoreUtils;

public class Refunds {
    public String refund(Order order) {
        if (order.status() != 3) {
            return "No refund";
        }
        String customer = order.previousOrders() >= 3 ? "gold customer" : "customer";
        return "Refund " + StoreUtils.money(order.amount()) + " to " + customer;
    }
}
```

```java
// knowledge: before store utils
package com.acme.store.util;

import java.math.BigDecimal;
import java.math.RoundingMode;

public final class StoreUtils {
    private StoreUtils() {
    }

    public static String orderNumber(long id) {
        return "#" + id;
    }

    public static String money(BigDecimal amount) {
        return amount.setScale(2, RoundingMode.HALF_UP) + " EUR";
    }
}
```

The metrics test prints:

```text
class com.acme.store.order.OrderService: 2 parts: [cancel] [price]
class com.acme.store.util.StoreUtils: 2 parts: [money] [orderNumber]
```

`price` uses only the order's data, `cancel` is a workflow; `money` and `orderNumber` each have one user.

## The safety net

The facade `Store` is the entry point: `price(previousOrders, amount)` and `cancel(id, previousOrders, paid, shipped)`.
Only its wiring changes.

```java
// knowledge: characterization test
package com.acme.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

class StoreTest {
    private final Store store = new Store();

    @Test
    void goldCustomersFromTheThirdOrderPayLess() {
        assertEquals(new BigDecimal("100"), store.price(2, new BigDecimal("100")));
        assertEquals(new BigDecimal("90.00"), store.price(3, new BigDecimal("100")));
    }

    @Test
    void cancelRefundsWhatWasPaid() {
        assertEquals("Refund 90.00 EUR to gold customer", store.cancel(7, 3, new BigDecimal("90.00"), false));
        assertEquals("Refund 100.00 EUR to customer", store.cancel(8, 0, new BigDecimal("100"), false));
    }

    @Test
    void shippedOrdersCannotBeCancelled() {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> store.cancel(9, 0, BigDecimal.TEN, true));
        assertEquals("Order #9 is shipped", e.getMessage());
    }
}
```

## One home for a rule

The gold rule and the price use only the order's data, so they become `Order.gold()` and `Order.price()`. Every other
place calls them: `billing` calls `gold()` until the contract replaces it.

## A type instead of a value

`OrderStatus` replaces `1`, `2` and `3`. The compiler rejects a status that does not exist, and a search for
`OrderStatus.SHIPPED` finds every place that cares.

## Publish a contract

`billing` needs three facts about a cancelled order, not the order. `order.api.CancelledOrder` carries them. `billing` no
longer knows the statuses or the gold rule, and its check for status `3` goes: the type says that the order is
cancelled, so `OrderStatus.CANCELLED` goes too.

## Move each part to its only user

`orderNumber` becomes part of the message in `OrderService`, `money` a private method of `Refunds`, and `util` is gone.

## After the moves

```java
// knowledge: order status
package com.acme.store.order;

public enum OrderStatus {
    PLACED,
    SHIPPED
}
```

```java
// knowledge: order
package com.acme.store.order;

import java.math.BigDecimal;

public record Order(long id, int previousOrders, BigDecimal amount, OrderStatus status) {
    private static final BigDecimal GOLD_PRICE = new BigDecimal("0.90");

    public boolean gold() {
        return previousOrders >= 3;
    }

    public BigDecimal price() {
        return gold() ? amount.multiply(GOLD_PRICE) : amount;
    }
}
```

```java
// knowledge: cancelled order
package com.acme.store.order.api;

import java.math.BigDecimal;

public record CancelledOrder(long id, BigDecimal paid, boolean gold) {
}
```

```java
// knowledge: order service
package com.acme.store.order;

import com.acme.store.order.api.CancelledOrder;

public class OrderService {
    public CancelledOrder cancel(Order order) {
        if (order.status() == OrderStatus.SHIPPED) {
            throw new IllegalStateException("Order #" + order.id() + " is shipped");
        }
        return new CancelledOrder(order.id(), order.amount(), order.gold());
    }
}
```

```java
// knowledge: refunds
package com.acme.store.billing;

import com.acme.store.order.api.CancelledOrder;
import java.math.BigDecimal;
import java.math.RoundingMode;

public class Refunds {
    public String refund(CancelledOrder order) {
        return "Refund " + money(order.paid()) + " to " + (order.gold() ? "gold customer" : "customer");
    }

    private static String money(BigDecimal amount) {
        return amount.setScale(2, RoundingMode.HALF_UP) + " EUR";
    }
}
```

`Store` builds the order with an `OrderStatus` and calls `price()` on it. `StoreTest` passes unchanged. The metrics test
prints only `class com.acme.store.Store: 2 parts: [cancel] [price]`, a facade, and `NCCD` falls from 1.20 to 1.00.

## The guard

Features use each other only through their `api` package; see the `archunit-code` skill for the rule with allowed
dependencies.

```java
// knowledge: guard
package com.acme.store;

import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAPackage;
import static com.tngtech.archunit.library.modules.syntax.ModuleRuleDefinition.modules;

import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

class FeaturesTest {
    @Test
    void featuresUseEachOtherOnlyThroughTheirApi() {
        modules().definedByPackages("com.acme.store.(*)..").derivingNameFromPattern("$1")
                .should().onlyDependOnEachOtherThroughClassesThat(resideInAPackage("com.acme.store.*.api.."))
                .because("a feature can then change its model without breaking the others")
                .check(new ClassFileImporter().withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS).importPackages("com.acme.store"));
    }
}
```

Before the moves it fails with 6 violations, one for each leak, such as:

```text
Method <com.acme.store.billing.Refunds.refund(com.acme.store.order.Order)> calls method <com.acme.store.order.Order.status()> in (Refunds.java:8)
Method <com.acme.store.order.OrderService.cancel(com.acme.store.order.Order)> calls method <com.acme.store.util.StoreUtils.orderNumber(long)> in (OrderService.java:13)
```

After the moves it passes. Guard each move with the compiler where it can, and with a rule where it cannot:

| Move | Guard |
|---|---|
| One home for a rule | A unit test of the rule in its home. No tool finds a new copy; the files that change together of the `clean-design-assess` skill show it |
| A type instead of a value | The compiler: a method that takes `OrderStatus` does not accept `3` |
| Publish a contract | The rule above, `verify()` of Spring Modulith, or a separate Maven or Gradle module. In Java, a package-private model; Kotlin has no package-private |
| Move each part to its only user | `private`: the compiler |
