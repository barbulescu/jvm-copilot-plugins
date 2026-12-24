# Examples

The check runs PIT 1.31.1 on each block with JUnit 6.1 on JDK 25 and compares the mutants with what this page says.

## A class and a weak test

`Basket` adds prices, sums them and reports to an audit callback.

```java
// pitest: class
package com.acme.shop;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

public class Basket {
    private final List<Long> prices = new ArrayList<>();
    private final Consumer<String> audit;

    public Basket(Consumer<String> audit) {
        this.audit = audit;
    }

    public void add(long price) {
        if (price <= 0) {
            throw new IllegalArgumentException("price must be positive");
        }
        prices.add(price);
        audit.accept("added " + price);
    }

    public long total() {
        long sum = 0;
        for (int i = 0; i < prices.size(); i++) {
            sum += prices.get(i);
        }
        return sum;
    }

    public List<Long> above(long limit) {
        List<Long> result = new ArrayList<>();
        for (long price : prices) {
            if (price > limit) {
                result.add(price);
            }
        }
        return result;
    }

    public Long cheapest() {
        return prices.stream().min(Long::compare).orElse(null);
    }

    public boolean isEmpty() {
        return prices.isEmpty();
    }

    public Receipt receipt() {
        return new Receipt(prices.size(), total());
    }

    public long refund() {
        return -total();
    }

    public record Receipt(int items, long total) {
    }
}
```

The test runs every line but the one that throws, so the line coverage is high, but it checks almost nothing:

```java
// pitest: weak test
package com.acme.shop;

import static org.junit.jupiter.api.Assertions.assertNotNull;

import org.junit.jupiter.api.Test;

class BasketTest {
    @Test
    void addsPrices() {
        Basket basket = new Basket(event -> { });
        basket.add(300);
        basket.add(100);
        assertNotNull(basket.above(150));
        basket.total();
        basket.cheapest();
        basket.isEmpty();
        basket.receipt();
        basket.refund();
    }
}
```

PIT generates 16 mutants and kills 2. The survivors:

| Method | Mutator | The change |
|---|---|---|
| `add` | `ConditionalsBoundaryMutator` | `price <= 0` becomes `price < 0` |
| `add` | `VoidMethodCallMutator` | The call to `audit.accept` is removed |
| `total` | `NegateConditionalsMutator` | The loop condition is negated |
| `total` | `MathMutator` | `sum += ...` subtracts |
| `total` | `PrimitiveReturnsMutator` | `total` returns 0 |
| `above` | `ConditionalsBoundaryMutator` | `price > limit` becomes `price >= limit` |
| `above` | `NegateConditionalsMutator` | `price > limit` becomes `price <= limit` |
| `above` | `EmptyObjectReturnValsMutator` | `above` returns an empty list |
| `cheapest` | `EmptyObjectReturnValsMutator` | `cheapest` returns 0 |
| `isEmpty` | `BooleanTrueReturnValsMutator` | `isEmpty` returns `true` |
| `isEmpty` | `BooleanFalseReturnValsMutator` | `isEmpty` returns `false` |
| `receipt` | `NullReturnValsMutator` | `receipt` returns `null` |
| `refund` | `InvertNegsMutator` | `-total()` becomes `total()` |
| `refund` | `PrimitiveReturnsMutator` | `refund` returns 0 |

## The tests that kill them

One test for each rule, with the values at the boundaries, an assertion on each result, and a list that records the
audit events:

```java
// pitest: strong test
package com.acme.shop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class BasketTest {
    private final List<String> events = new ArrayList<>();
    private final Basket basket = new Basket(events::add);

    @Test
    void totalAddsAllPrices() {
        basket.add(300);
        basket.add(100);
        assertEquals(400, basket.total());
    }

    @Test
    void refundIsTheNegativeTotal() {
        basket.add(300);
        assertEquals(-300, basket.refund());
    }

    @Test
    void aboveKeepsOnlyPricesOverTheLimit() {
        basket.add(100);
        basket.add(150);
        basket.add(300);
        assertEquals(List.of(300L), basket.above(150));
    }

    @Test
    void cheapestIsTheLowestPriceOrNull() {
        assertNull(basket.cheapest());
        basket.add(300);
        basket.add(100);
        assertEquals(100L, basket.cheapest());
    }

    @Test
    void isEmptyUntilTheFirstPrice() {
        assertTrue(basket.isEmpty());
        basket.add(1);
        assertFalse(basket.isEmpty());
    }

    @Test
    void rejectsZeroAndNegativePrices() {
        assertThrows(IllegalArgumentException.class, () -> basket.add(0));
        assertThrows(IllegalArgumentException.class, () -> basket.add(-1));
    }

    @Test
    void receiptCountsItemsAndTotal() {
        basket.add(300);
        basket.add(100);
        assertEquals(new Basket.Receipt(2, 400), basket.receipt());
    }

    @Test
    void recordsEachPrice() {
        basket.add(300);
        assertEquals(List.of("added 300"), events);
    }
}
```

PIT kills all 16 mutants.

## An equivalent mutant

```java
// pitest: equivalent
package com.acme.shop;

public final class Percent {
    private Percent() {
    }

    public static int clamp(int value) {
        if (value > 100) {
            return 100;
        }
        return value;
    }
}
```

```java
// pitest: equivalent test
package com.acme.shop;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class PercentTest {
    @Test
    void keepsValuesUpToHundred() {
        assertEquals(99, Percent.clamp(99));
        assertEquals(100, Percent.clamp(100));
    }

    @Test
    void capsValuesAboveHundred() {
        assertEquals(100, Percent.clamp(101));
    }
}
```

The `ConditionalsBoundaryMutator` mutant, `value >= 100`, survives: for 100 both versions return 100. No test can kill
it; leave it and say why.

## Kotlin

```kotlin
// pitest: kotlin
package com.acme.shop

data class Parcel(val weightKg: Int, val express: Boolean)

class Shipping(private val notify: (String) -> Unit) {
    fun cost(parcel: Parcel): Int {
        val base = if (parcel.weightKg > 20) 15 else 5
        val total = if (parcel.express) base * 2 else base
        notify("shipping $total")
        return total
    }
}
```

```kotlin
// pitest: kotlin test
package com.acme.shop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ShippingTest {
    private val sent = mutableListOf<String>()
    private val shipping = Shipping { sent += it }

    @Test
    fun `up to 20 kg costs 5`() {
        assertEquals(5, shipping.cost(Parcel(20, express = false)))
    }

    @Test
    fun `over 20 kg costs 15`() {
        assertEquals(15, shipping.cost(Parcel(21, express = false)))
    }

    @Test
    fun `express doubles the cost`() {
        assertEquals(10, shipping.cost(Parcel(1, express = true)))
    }

    @Test
    fun `sends the cost`() {
        shipping.cost(Parcel(1, express = false))
        assertEquals(listOf("shipping 5"), sent)
    }
}
```

PIT generates 8 mutants and the tests kill all of them. None is on the line with `notify`: the test `sends the cost`
is there because the rule matters, not because PIT asked for it.
