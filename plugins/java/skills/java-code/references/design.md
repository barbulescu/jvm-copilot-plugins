# Design rules for Java

Each rule has a check you can apply to real code, and a limit that says when to leave the code alone.

## Single responsibility

**Check:** finish the sentence "this class changes when ...". If the answers come from different people or different
parts of the system (a pricing rule, a mail template, a table column), split the class.

Other signs: the name needs "And", "Manager", "Helper" or "Util"; tests need mocks that most test methods ignore; fields
fall into groups that no method uses together.

```java
// release: 17
import java.math.BigDecimal;
import java.util.List;

record Line(BigDecimal price, int quantity) {}

record Order(String id, List<Line> lines) {
    Order {
        lines = List.copyOf(lines);
    }

    // Changes when the calculation changes. It uses only the order's own data, so it belongs here.
    BigDecimal total() {
        return lines.stream()
                .map(line -> line.price().multiply(BigDecimal.valueOf(line.quantity())))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }
}

interface Orders {
    void save(Order order);
}

interface Confirmations {
    void send(Order order);
}

// Changes when the steps of placing an order change. It knows neither SQL nor mail.
final class PlaceOrder {
    private final Orders orders;
    private final Confirmations confirmations;

    PlaceOrder(Orders orders, Confirmations confirmations) {
        this.orders = orders;
        this.confirmations = confirmations;
    }

    void place(Order order) {
        orders.save(order);
        confirmations.send(order);
    }
}
```

**Limit:** one responsibility is not one method. Do not split a cohesive class because it is long, and do not extract a
method only to lower a complexity score. If you must read both halves to understand either, put them back together.

## High cohesion

- **Keep behavior with its data.** A service that only reads getters of another class and calculates with them is doing
  that class's work. Move the calculation there.
- **Package by feature** (`order`, `billing`), not by kind (`services`, `dtos`). Then most classes can stay
  package-private, and the compiler protects the boundary.
- **Replace groups of parameters that travel together** with a type: `Money` instead of `BigDecimal` and `Currency`.
  This also gives the validation one home.

**Limit:** an existing project has a layout already. Follow it, and suggest a change separately.

## Low coupling

- **Pass what is needed.** A method that uses only the customer's email takes the email, not the `Customer`.
- **Inject dependencies through the constructor.** No `new` for collaborators that do I/O, no static access to services.
  Inject `java.time.Clock` instead of calling `now()` in logic.
- **Point dependencies at the domain.** Domain code does not import Spring, JPA or HTTP types.
- **Do not reach through objects.** `order.customer().address().country()` ties the caller to three classes.
- **Do not expose mutable state.** Copy collections when they come in and when they go out.
- **One home for each piece of knowledge.** A rule such as `previousOrders >= 3`, what a status value means, a format:
  one method or type owns it, and every other place calls it. Two copies are coupled without an import: no tool sees
  it, and the next change updates one of them.
- **Strong coupling inside a feature, a contract between features.** The classes of one feature may share their model.
  Another feature gets a small type with only what it needs, so that the model can change. The `clean-design` plugin
  has the moves for code that already leaks.
- **No cycles between packages.** Break a cycle by moving the shared type or inverting one dependency. The
  `architecture-tests` plugin can enforce this.

More than about five constructor parameters usually means too many responsibilities. Splitting the class is the fix;
bundling the parameters into one object only hides them.

**Limit:** indirection is also a cost. Add an interface when there is a second implementation, or at a boundary such as
a database or a remote system. `OrderService` with a single `OrderServiceImpl` is usually noise.

## Model the domain so that wrong states do not compile

From Java 21, a sealed type with records and a `switch` without `default` turns a forgotten case into a compile error:

```java
// release: 21
sealed interface Payment permits Card, Invoice {}

record Card(String token) implements Payment {}

record Invoice(int daysToPay) implements Payment {}

final class PaymentText {
    static String describe(Payment payment) {
        return switch (payment) {
            case Card card -> "card";
            case Invoice(int days) when days > 30 -> "invoice, long term";
            case Invoice invoice -> "invoice";
        };
    }
}
```

Use this when the set of types is fixed and new operations are likely. Use an interface method when new types are
likely. Adding `default` to such a `switch` throws the compile-time check away.

On Java 17, sealed types work but this `switch` does not; use an interface method. On Java 8 and 11, use an interface
method or a visitor.

## Errors and null

- Return `Optional` for a result that may be missing. Do not use it for fields, parameters or collections.
- Return empty collections, never `null`.
- Validate in the constructor, so that an existing object is always valid.
- Catch an exception only where you can handle it or add context, and keep the cause.
- After catching `InterruptedException`, call `Thread.currentThread().interrupt()` or rethrow it.
- For null-safety checks by the compiler, use the `jspecify` plugin.

## Refactor safely

1. Have tests for the current behavior first. Write them if they are missing.
2. Make one kind of change at a time, with a passing build in between.
3. Keep refactoring apart from behavior changes and from version upgrades.
4. Ask before you change a public API, a serialized format or a database mapping.
