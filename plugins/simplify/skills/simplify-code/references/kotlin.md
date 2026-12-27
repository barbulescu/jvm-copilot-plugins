# Simpler Kotlin

"Since" is the first language and API version that compiles the new code; 1.4 means 1.4 or earlier.
`tests/simplify/VerifyKotlin.main.kts` in the repository of this plugin compiles each new form with that version and the
version before, from 1.4 to 2.5. It also runs each entry of "Behaves differently", with a Turkish default locale.

**"Nothing" means: the same result, the same exceptions, the same order.** All other entries are changes that a test can
see. Keep the old code where it matters.

## Null handling and checks

| Find | Write | Since | Behaves differently |
|---|---|---|---|
| `if (x != null) x.name else null` | `x?.name` | 1.4 | Nothing |
| `if (x != null) x else fallback`, `x?.let { it } ?: fallback` | `x ?: fallback` | 1.4 | Nothing |
| `if (!valid) throw IllegalArgumentException("...")` | `require(valid) { "..." }` | 1.4 | Nothing: the same exception type |
| `if (!ready) throw IllegalStateException("...")`, `throw IllegalStateException("...")` | `check(ready) { "..." }`, `error("...")` | 1.4 | Nothing: the same exception type |
| `x == null \|\| x.isEmpty()` | `x.isNullOrEmpty()` | 1.4 | Nothing |
| `x ?: ""` | `x.orEmpty()` | 1.4 | Nothing |
| `map.getOrDefault(key, fallback)` | `map[key] ?: fallback` | 1.4 | Returns `fallback`, not `null`, when the key is there with the value `null` |
| `optional.orElse(null)` | `optional.getOrNull()` | 1.8 | Nothing |

## Collections

| Find | Write | Since | Behaves differently |
|---|---|---|---|
| `filter { it != null }.map { it!! }` | `filterNotNull()` | 1.4 | Nothing |
| `map { f(it) }.filterNotNull()` | `mapNotNull { f(it) }` | 1.4 | Nothing |
| `filter { p(it) }.first()`, `filter { p(it) }.firstOrNull()` | `first { p(it) }`, `firstOrNull { p(it) }` | 1.4 | `p` runs only until the first match |
| `filter { p(it) }.isNotEmpty()`, `count { p(it) } > 0` | `any { p(it) }` | 1.4 | `p` runs only until the first match |
| `map { ... }.flatten()` | `flatMap { ... }` | 1.4 | Nothing |
| `sortedBy { it.rank }.reversed()` | `sortedByDescending { it.rank }` | 1.4 | Elements with the same key keep their order. Before, they were reversed too |
| `associate { it.id to it }` | `associateBy { it.id }` | 1.4 | Nothing |
| `groupBy { it.type }.mapValues { it.value.size }` | `groupingBy { it.type }.eachCount()` | 1.4 | Nothing |
| `listOf(a, b).filterNotNull()` | `listOfNotNull(a, b)` | 1.4 | Nothing |
| `mapNotNull { f(it) }.first()` | `firstNotNullOf { f(it) }` | 1.5 | `f` runs only until the first result that is not `null` |
| A `mutableListOf()` that is filled and then returned as `List` | `buildList { add(a) }` | 1.6 | The result cannot change: a cast to `MutableList` and `add` throws `UnsupportedOperationException` |
| `Status.values()` | `Status.entries` | 1.9 | Nothing |
| `0 until n` | `0..<n` | 1.9 | Nothing |
| `list.removeAt(0)`, `list.removeAt(list.lastIndex)` | `list.removeFirst()`, `list.removeLast()` | 1.4 | Compiled with JDK 21 or newer, the call goes to the new Java method: `NoSuchMethodError` on Java 17. Keep `removeAt`, or compile with `-Xjdk-release` |

## Text

| Find | Write | Since | Behaves differently |
|---|---|---|---|
| `toLowerCase()`, `toUpperCase()` | `lowercase()`, `uppercase()` | 1.5 | Uses `Locale.ROOT`, not the default locale. With a Turkish locale, `"TITLE".toLowerCase()` was `"tıtle"`; now it is `"title"` |
| `c.toInt()` on a `Char` | `c.code` | 1.5 | Nothing. For the value of a digit, use `digitToInt()` |
| `String.format("%s-%s", a, b)`, `"%s".format(a)` | `"$a-$b"` | 1.4 | Nothing for `%s`. Other conversions use the default locale: `"%.2f".format(1.5)` is `1,50` with a Turkish locale, and a template writes `1.5` |
| `"${'$'}price"` | `$$"$price"` | 2.2 | Nothing |

`toLowerCase()` and `toUpperCase()` are compile errors from API version 2.1, so code on 2.1 or newer has already changed
them. `capitalize()` is still only deprecated in 2.5.

## Control flow and declarations

| Find | Write | Since | Behaves differently |
|---|---|---|---|
| `fun total(): Long { return lines.sumOf { it.price } }`, a block body that only returns | `fun total(): Long = lines.sumOf { it.price }` | 1.4 | Nothing while the return type stays declared. Without it, the inferred type becomes the signature: `MutableList` for `mutableListOf()`, a platform type for a Java call |
| `try { r.read() } finally { r.close() }` | `r.use { it.read() }` | 1.4 | When the body and `close()` both throw, the exception of the body comes out, with the other one as suppressed. Before, the exception of `close()` replaced it |
| `object Done : State()` with its own `toString` | `data object Done : State()` | 1.9 | Without its own `toString`, the old object printed `Done@1b6d3586`. Now it prints `Done` |
| `is Order -> if (order.paid) ship() else remind()` | `is Order if order.paid -> ship()` | 2.2 | When the guard is false, the next branches are checked. Add `is Order -> remind()` after it to keep the behavior |
| `else -> error("unreachable")` after checks that cover all cases | Remove the `else` | 2.3 | Nothing |
| `private val _items = mutableListOf<Item>()` with `val items: List<Item> get() = _items` | `val items: List<Item>` with `field = mutableListOf()` on the next line | 2.4 | Nothing |
| `object : Comparator<User> { override fun compare(...) }` | `compareBy<User>({ it.name }, { it.id })` | 1.4 | `null` keys sort first. Check what the old comparator did with them |

## Tools

- detekt rules that find these patterns, off by default in detekt 1.23 and 2.0: `UnnecessaryLet`, `UseIfInsteadOfWhen`,
  `RedundantExplicitType`, `UseSumOfInsteadOfFlatMapSize`, `UnnecessaryInnerClass`, `OptionalUnit`,
  `UnnecessaryParentheses`, `UnnecessaryBackticks`.
- On by default: `UnnecessaryApply`, `UnnecessaryFilter`, `UseAnyOrNoneInsteadOfFind`, `UseOrEmpty`, `UseIsNullOrEmpty`,
  `UseCheckOrError`, `UseRequire`, `UseRequireNotNull`, `UseCheckNotNull`, `RedundantHigherOrderMapUsage`,
  `UselessCallOnNotNull`, `UnnecessaryNotNullOperator`, `UnnecessarySafeCall`, `ExplicitItLambdaParameter`.
- `-Wextra` from Kotlin 2.1 adds warnings such as `CAN_BE_VAL`, `REDUNDANT_CALL_OF_CONVERSION_METHOD` and
  `USELESS_CALL_ON_NOT_NULL`. See `unused.md`.
