# Design rules for tests

Each rule has a check you can apply to real code, and a limit that says when to leave the code alone.

## One reason to fail

**Check:** read only the name of the failed test. Do you know what is broken? If the name needs "and", or is `testOrder2`,
split or rename it.

```java
// junit: 5.8
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class CartTest {
    private final Cart cart = new Cart();

    @Test
    void addsTheSameProductToOneLine() {
        cart.add("pen", 1);
        cart.add("pen", 2);

        // Two values, one behavior. assertAll reports both.
        assertAll(
                () -> assertEquals(1, cart.lines().size()),
                () -> assertEquals(3, cart.lines().get(0).quantity()));
    }

    @Test
    void rejectsQuantityZero() {
        var problem = assertThrows(IllegalArgumentException.class, () -> cart.add("pen", 0));

        assertEquals("quantity must be positive: 0", problem.getMessage());
    }
}

record Line(String product, int quantity) {}

class Cart {
    private final List<Line> lines = new ArrayList<>();

    void add(String product, int quantity) {
        if (quantity <= 0) {
            throw new IllegalArgumentException("quantity must be positive: " + quantity);
        }
        int before = lines.stream().filter(line -> line.product().equals(product)).mapToInt(Line::quantity).sum();
        lines.removeIf(line -> line.product().equals(product));
        lines.add(new Line(product, before + quantity));
    }

    List<Line> lines() {
        return List.copyOf(lines);
    }
}
```

- Three parts, separated by an empty line: prepare, act, check. One action.
- No `if`, no loop and no `try` in a test. Different cases are different tests, or parameters.

**Limit:** several assertions about the same result are fine. One assertion for each test is not a goal.

## High cohesion

- **One test class for one unit of behavior,** not always for one production class. `PlaceOrderTest` is better than
  `OrderServiceTest` with 60 methods. If tests use different fields, they belong in different classes.
- **Keep what matters visible in the test.** The reader should not open a base class or a JSON file to understand why 42 is
  expected. Hide only what does not matter.
- **Create test data with small methods that have defaults:** `anOrder().withQuantity(3)`. Not with one large shared object that
  all tests depend on.

**Limit:** some repetition is fine. A test that can be read alone is better than one without duplicated lines.

## Low coupling to the implementation

**Check:** could you rewrite the inside of the class without touching the test? If not, the test checks how, and not what.

- Test through the public interface. No reflection on private methods, and no `public` only for tests. A private method that
  needs its own test is often a class of its own.
- **Mock only at the edges:** other systems, mail, time. Use the real objects of the domain. Do not mock records, collections or
  types that you do not own.
- A simple implementation for tests, such as `InMemoryOrders`, is often better than mocks with many `when(...)`.
- Use `verify` only when the call is the result, such as a mail that was sent. Not for calls that only read.
- More than about three mocks mean that the class under test has too many responsibilities. Split the class, not the test.

**Limit:** do not introduce an interface only for a mock.

## Independent and repeatable

- A test creates its own state, and works alone and in any order. `@TestMethodOrder` is only for long scenarios.
- No `static` fields that change. `@TestInstance(PER_CLASS)` also shares the fields between tests.
- Give the code a `Clock`, a `Random` with a fixed seed, and a `Path`. Do not depend on now, the default locale or the time zone.
- No `Thread.sleep`, no fixed port, no real network.
- **An unstable test is a bug,** in the test or in the code. Find the reason. Do not repeat it until it passes.

## Failure messages

- Expected value first, then the actual one: `assertEquals(expected, actual)`.
- Use the assertion that shows the values: `assertEquals(3, list.size())`, not `assertTrue(list.size() == 3)`.
- After `assertThrows`, check something that identifies the error, such as the type or the field. The complete text only if it is
  part of the contract.

## Refactor safely

1. Do not change a test and the code it protects in the same step.
2. After you change a test, see it fail once.
3. Before you delete a test, name the other test that covers the same behavior. Ask the user if there is none.
