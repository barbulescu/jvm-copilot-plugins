# Design rules for Kotlin

Each rule has a check you can apply to real code, and a limit that says when to leave the code alone.

## Single responsibility

**Check:** finish the sentence "this class changes when ...". If the answers come from different people or different
parts of the system (a pricing rule, a mail template, a table column), split the class.

Other signs: the name needs "And", "Manager", "Helper" or "Util"; tests need mocks that most tests ignore; a file has
grown into a collection of unrelated top-level functions.

```kotlin
// kotlin: 1.5
import java.math.BigDecimal

@JvmInline
value class OrderId(val value: String) {
    init {
        require(value.isNotBlank()) { "Order id must not be blank" }
    }
}

class Line(val price: BigDecimal, val quantity: Int)

class Order(val id: OrderId, lines: List<Line>) {
    // A copy, because the caller may still hold a MutableList.
    val lines: List<Line> = lines.toList()

    // Changes when the calculation changes. It uses only the order's own data, so it belongs here.
    fun total(): BigDecimal = lines.sumOf { it.price * it.quantity.toBigDecimal() }
}

interface Orders {
    fun save(order: Order)
}

fun interface Confirmations {
    fun send(order: Order)
}

// Changes when the steps of placing an order change. It knows neither SQL nor mail.
class PlaceOrder(private val orders: Orders, private val confirmations: Confirmations) {
    fun place(order: Order) {
        orders.save(order)
        confirmations.send(order)
    }
}
```

**Limit:** one responsibility is not one function. Do not split a cohesive class because it is long, and do not extract a
function only to lower a complexity score. If you must read both halves to understand either, put them back together.

## High cohesion

- **Keep behavior with its data.** A service that only reads properties of another class and calculates with them is
  doing that class's work. Move the calculation there.
- **Use an extension function** for something that only one caller needs, and keep it `private` next to that caller. If
  every user of your own class needs it, make it a member. Extensions suit types you do not own.
- **Name files after a concept.** `OrderTotals.kt`, not `Utils.kt` or `StringExtensions.kt`.
- **Package by feature** (`order`, `billing`), not by kind (`services`, `dtos`).
- **Replace groups of parameters that travel together** with a type, and plain identifiers with value classes. Then nobody
  can pass a customer id where an order id belongs.

**Limit:** value classes look like their content to Java code and to some frameworks. Check JSON, JPA and Java callers
before you use them in an API or an entity. An existing project has a layout already: follow it, and suggest a change
separately.

## Low coupling

- **Pass what is needed.** A function that uses only the customer's email takes the email, not the `Customer`.
- **Inject dependencies through the constructor.** Do not put I/O or mutable state into an `object` or a companion object:
  every user is then tied to it, and tests cannot replace it.
- **Hide by default.** Kotlin declarations are public unless you say otherwise. Use `private` first, `internal` for the rest
  of the module, and public only for the API. Kotlin has no package-private, so a Gradle or Maven module is the boundary
  that the compiler protects.
- **Point dependencies at the domain.** Domain code does not import Spring, JPA or HTTP types.
- **Do not expose mutable types.** Return `List`, not `MutableList`; `StateFlow`, not `MutableStateFlow`. From 2.4, an
  explicit backing field does this with one property, as below; before 2.4, use a private `_items` property. The
  property returns the mutable object itself, so code that casts it can still change it. Where that must not happen,
  such as in a library, keep `toList()` or `asStateFlow()`, see the `StateFlow` row in [coroutines.md](coroutines.md).
- **Use context parameters only for what a whole block shares,** such as a unit of work, and with a type of your own. No
  call shows them, and every function on the way must declare them. See [context-parameters.md](context-parameters.md).
- **One home for each piece of knowledge.** A rule such as `previousOrders >= 3`, what a status value means, a format:
  one method or type owns it, and every other place calls it. Two copies are coupled without an import: no tool sees
  it, and the next change updates one of them.
- **Strong coupling inside a feature, a contract between features.** The classes of one feature may share their model.
  Another feature gets a small type with only what it needs, so that the model can change. The `clean-design` plugin
  has the moves for code that already leaks.
- **No cycles between packages.** The `architecture-tests` plugin can enforce this.

```kotlin
// kotlin: 2.4
class Cart {
    // A List outside the class, a MutableList inside it.
    val items: List<String>
        field = mutableListOf()

    fun add(item: String) {
        items.add(item)
    }
}
```

More than about five constructor parameters usually means too many responsibilities. Default values only hide that.

**Limit:** indirection is also a cost. Add an interface when there is a second implementation, or at a boundary such as a
database or a remote system. For one operation, a function type or `fun interface` is enough. Delegation with `by` is better than
a base class that exists only to share code.

## Model the domain so that wrong states do not compile

```kotlin
// kotlin: 1.5
sealed interface Payment {
    data class Card(val token: String) : Payment
    data class Invoice(val daysToPay: Int) : Payment
}

fun describe(payment: Payment): String = when (payment) {
    is Payment.Card -> "card"
    is Payment.Invoice -> if (payment.daysToPay > 30) "invoice, long term" else "invoice"
}
```

A new subtype turns every incomplete `when` into a compile error. Adding `else` throws this check away. Before 1.7 the
compiler checks only `when` used as an expression, as above.

Use this when the set of types is fixed and new operations are likely. Use an interface function when new types are
likely.

- **Data classes are for values.** Not for JPA entities, not for services, and not for classes that must protect a rule
  during `copy()`.
- **No flags that depend on each other.** `isLoading`, `error` and `data` in one class allow states that make no sense. Use
  a sealed type.

## Errors and null

- `null` means "not there". Do not use it for "something failed".
- Expected failures that the caller must handle: a sealed result type. Bugs and broken infrastructure: an exception.
- `require` for arguments, `check` for state, `error` for code that must not be reached.
- **`!!` needs a reason.** Prefer `?: error("what was expected")`, or change the type so that the question disappears.
- `lateinit` only where a framework sets the value after construction.
- Give values from Java an explicit type at the boundary. If you own the Java code, annotate it with the `jspecify` plugin.

## Scope functions

One level deep, and only when it reads better than a local variable. `let` for a nullable value, `apply` to configure a new
object, `also` for a side effect such as logging. Nested scope functions hide what `it` and `this` mean.

## Coroutines

- **Every coroutine has an owner.** Start it in a scope that ends with the request, job or component. No `GlobalScope`.
- **Use `coroutineScope` for parallel work** inside a suspend function. If one part fails, the others are cancelled.
- **Let `CancellationException` pass.** If you must catch `Exception`, rethrow it first. `runCatching` around a suspend call
  breaks cancellation, see [run-catching.md](run-catching.md).
- **A suspend function does not block its caller.** Put blocking calls such as JDBC into `withContext(Dispatchers.IO)`.
- **Inject the dispatcher** when tests need to control it.
- `runBlocking` belongs in `main` and at the border to blocking code, never inside a suspend function.

The traps behind these rules, each tested, are in [coroutines.md](coroutines.md).

**Limit:** do not introduce coroutines into a blocking code base for a single call. On Java 21 and newer, virtual threads may be
the smaller change.

## Refactor safely

1. Have tests for the current behavior first. Write them if they are missing.
2. Make one kind of change at a time, with a passing build in between.
3. Keep refactoring apart from behavior changes and from version upgrades.
4. Ask before you change a public API, a serialized format or a database mapping.
5. **In a library, adding a parameter with a default value breaks compiled callers.** Add an overload instead, or use
   `@IntroducedAt` from 2.5.
