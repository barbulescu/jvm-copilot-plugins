# Expression bodies

A function whose body is one expression is written with `=`, as the Kotlin coding conventions ask:

```kotlin
// kotlin: 1.4
data class Line(val price: Long)
class Order(val lines: List<Line>)

fun isAdult(age: Int) = age >= 18

fun Order.total(): Long = lines.sumOf { it.price }

fun status(code: Int): String = when (code) {
    in 200..299 -> "OK"
    404 -> "Not found"
    else -> "Error"
}
```

- **Use it** when the expression reads at a glance: a calculation, a mapping, a `when` over a value, a call that delegates.
- **Keep a block body** when the code would have to bend into one expression (`= run { ... }`, `= with(x) { ... }`, or
  `let` and `also` chained to avoid braces), when the steps deserve names in local `val`s, or when the function is called
  for its effect.
- **Declare the return type** when the function is part of an API, returns a Java call, or returns a mutable collection:
  the inferred type becomes the signature.
- **Tests:** give every `@Test` a block body. With `=`, a test whose last expression has a value never runs; see the
  junit-code skill.

## Traps

Each of these compiles. Each row was tested with Kotlin 2.2.21 (Kotlin 2.2) and 2.5.0 (Kotlin 2.5) on Java 25.

| Trap | What happens | What to do | Tested on |
|---|---|---|---|
| `fun handler() = { process() }` | `handler()` returns the lambda and never calls `process()`. The compiler warns about neither the function nor the call | A block body: `fun handler() { process() }` | Kotlin 2.2, Kotlin 2.5 |
| `fun ids() = mutableListOf(1L)` | The return type is `MutableList<Long>`, so every caller can change the list: `ids().add(2L)` compiles | Declare it: `fun ids(): List<Long> = listOf(1L)`. The same call then fails with `unresolved reference 'add'` | Kotlin 2.2, Kotlin 2.5 |
| `fun home() = System.getenv("HOME")`, or another Java call without null annotations | The return type is the platform type `String!`: `home().length` compiles and throws `NullPointerException` when the value is missing | Declare it: `fun home(): String? = System.getenv("HOME")`. Callers then need `?.` or `!!` | Kotlin 2.2, Kotlin 2.5 |
| `fun save(order: Order) = orders.add(order)`, a function called for its effect | It returns `Boolean`, the result of `add`, and that type is now part of its signature | A block body: `fun save(order: Order) { orders.add(order) }` | Kotlin 2.2, Kotlin 2.5 |

In a library, explicit API mode (`kotlin { explicitApi() }` in Gradle, the compiler option `-Xexplicit-api=strict`)
stops the build at each public function without a declared return type: `return type must be specified in explicit API
mode.`
