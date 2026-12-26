# Context parameters

`context(name: Type)` before a function or a property declares a value that the caller does not write: the compiler takes
it from the scope of the caller, by type. Stable from Kotlin 2.4. Each row below was tested with Kotlin 2.4.21 (Kotlin
2.4) and 2.5.0 (Kotlin 2.5).

## When to use them

For a value that every call in a block shares and that the functions in between would only pass on, such as a unit of
work or the builder of a DSL. Not for the dependencies of a class: inject those through the constructor, see
[design.md](design.md). A context parameter is part of the signature. Every caller needs a value of that type in scope,
or the same context parameter, so it spreads up the call chain, and no call shows it. For a single call, a normal
parameter is clearer.

```kotlin
// kotlin: 2.4
class UnitOfWork {
    val events = mutableListOf<String>()
}

context(work: UnitOfWork)
fun reserve(sku: String) {
    work.events += "reserved $sku"
}

context(work: UnitOfWork)
fun charge(amount: Int) {
    work.events += "charged $amount"
}

fun placeOrder(sku: String, amount: Int): List<String> {
    val work = UnitOfWork()
    context(work) {
        reserve(sku)
        charge(amount)
    }
    return work.events
}
```

## Rules

- **Use a type of your own,** such as `UnitOfWork`. Do not use `CoroutineScope`, `String` or an interface that many
  classes implement: a closer value of the same type wins without a warning (see the traps).
- **Call the members through the name:** `work.events`. The members of the context are not in scope. Use `_` for a value
  that is only passed on, and `contextOf<UnitOfWork>()` to read it.
- **Set the value once,** with `context(value) { }` where the unit of work starts.
- **Do not use them on functions that Java code or frameworks call:** on the JVM, the context parameters are the first
  parameters.
- Two values of the same type in one scope do not compile: `multiple potential context arguments`. Naming the argument,
  such as `reserve(work = other)`, still needs `-Xexplicit-context-arguments` in 2.5.
- Constructors cannot have context parameters. A property with a context parameter has only a getter: no backing field,
  no initializer and no delegate.

## Traps

| Trap | What happens | What to do | Tested on |
|---|---|---|---|
| A value of the same type in a closer scope: an inner `context(...)`, a `with` block or the receiver of a lambda | It is taken without a warning. In `context(appScope) { appScope.launch { start() } }`, a `context(scope: CoroutineScope)` function gets the scope of the `launch` block, not `appScope` | A type of your own for each context parameter | Kotlin 2.4, Kotlin 2.5 |
| A function between the caller and the use that does not declare the context parameter | The value does not pass through it: context parameters are not thread-local and not dynamic. If a value of that type is in scope there, it is taken instead, such as `this` in a class that implements the type | Declare the context parameter on each function on the way. A member that declares it gets the value of the caller, not `this` | Kotlin 2.4, Kotlin 2.5 |
| A function with context parameters, called from Java or by reflection | They are the first JVM parameters: `context(log: Log) fun save(item: String)` is `save(Log, String)`. Reflection, and with it frameworks such as Spring, sees one parameter more | A normal parameter, or a wrapper without context parameters for those callers | Kotlin 2.4, Kotlin 2.5 |

## From context receivers

Context receivers, `context(Log)` without a name, came before context parameters.

| Kotlin | Context receivers with `-Xcontext-receivers` | Context parameters |
|---|---|---|
| 2.2 | Compile, with a warning that they are superseded | Need `-Xcontext-parameters` |
| 2.3 | The flag is an error | Need `-Xcontext-parameters` |
| 2.4 | The flag is an error | Stable. `-Xcontext-parameters` gives a warning that it is redundant, which stops a build with `allWarningsAsErrors` |
| 2.5 | The flag is ignored with a warning, and `context(Log)` is an error: `context parameters must be named` | Stable |

To migrate, name each one and call its members through the name: `context(log: Log)` and `log.info(...)`. A call such as
`info(...)` that used the receiver is an error: `unresolved reference`. IntelliJ IDEA can do this, see the
[Kotlin documentation](https://kotlinlang.org/docs/context-parameters.html). Remove `-Xcontext-parameters` when you reach
2.4.
