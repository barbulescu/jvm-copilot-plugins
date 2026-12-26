# Kotlin features by version

"Since" is the first language version where the feature works **without** a compiler flag or `@OptIn`. Each entry was
checked by compiling it with every language version from 1.4 to 2.5 (`tests/kotlin/VerifyFeatures.main.kts`). 1.4 means 1.4
or earlier.

## Language

| Feature | Since | Before that |
|---|---|---|
| Trailing commas, `fun interface` | 1.4 | |
| Sealed interfaces | 1.5 | Sealed class |
| `@JvmInline value class` | 1.5 | Data class with one field |
| `@JvmRecord`, needs JVM target 16 | 1.5 | Data class |
| Creating annotation instances | 1.6 | |
| Missing `when` branch is an error, also in statements | 1.7 | Use `when` as an expression, so that the compiler checks it |
| Definitely non-null types `T & Any` | 1.7 | Bound `T : Any` |
| `_` for inferred type arguments | 1.7 | Write all type arguments |
| Generic value classes | 1.8 | |
| `..<` | 1.9 | `until` |
| `data object` | 1.9 | `object` with its own `toString` |
| `entries` on enums | 1.9 | `values()`, which copies an array on every call |
| Smart casts after two type checks joined with "or", and through a local `val` | 2.0 | Repeat the check or cast |
| Guards in `when`: `is A if x > 0 ->` | 2.2 | `if` inside the branch |
| `break` and `continue` inside `let`, `forEach` and other inline lambdas | 2.2 | `for` loop |
| `$$"..."`, where a single `$` is plain text | 2.2 | `${'$'}` |
| Type aliases inside a class | 2.3 | Top-level type alias |
| `return` in an expression body with a declared return type | 2.3 | Block body |
| `when` takes earlier checks into account | 2.3 | `else` with `error(...)` |
| Context parameters | 2.4 | Normal parameter; often still the clearer choice, see `context-parameters.md` |
| `@all:` annotation target | 2.4 | `@param:`, `@field:` and others one by one |
| Explicit backing fields | 2.4 | Second property `_name` |
| Reified type in `catch` | 2.4 | Catch a common type and check it |
| Destructuring by name: `(val id, val name) = user` | 2.5 | Read the properties |
| `@IntroducedAt` for new optional parameters in libraries | 2.5 | Overloads by hand |

## Standard library

| API | Since | Before that |
|---|---|---|
| `sumOf`, `maxOrNull`, `maxOf`, `maxByOrNull`, `randomOrNull`, `runningFold`, `ArrayDeque` | 1.4 | `sumBy`, `max`, `maxBy` |
| `firstNotNullOf`, `firstNotNullOfOrNull` | 1.5 | `mapNotNull { }.first()` |
| `lowercase`, `uppercase`, `replaceFirstChar` | 1.5 | `toLowerCase(Locale.ROOT)` |
| `Char.code`, `digitToInt` | 1.5 | `toInt()`, which returns the code and not the digit |
| `toBooleanStrict` | 1.5 | `toBoolean()`, which treats every other text as `false` |
| `mod`, `floorDiv` | 1.5 | `Math.floorMod` |
| `kotlin.io.path`: `Path("a") / "b"`, `readText` | 1.5 | `java.nio.file.Files` |
| `buildList`, `buildSet`, `buildMap` | 1.6 | `mutableListOf` in an `also` or a local variable |
| `5.seconds`, `Duration` | 1.6 | `java.time.Duration` |
| `readln`, `readlnOrNull` | 1.6 | `readLine()` |
| `typeOf<T>()`, `Regex.splitToSequence` | 1.6 | |
| `max()`, `min()` that throw on an empty collection | 1.7 | `maxOrNull()`. See the trap below |
| `Regex.matchAt`, `DeepRecursiveFunction` | 1.7 | |
| `Optional.getOrNull()`, `getOrElse` | 1.8 | `orElse(null)` |
| `measureTime`, `TimeSource` | 1.9 | `measureTimeMillis` |
| `Path.createParentDirectories` | 1.9 | `Files.createDirectories(path.parent)` |
| `enumEntries<T>()` | 2.0 | `enumValues<T>()` |
| `Path.walk` | 2.1 | `Files.walk` |
| `Base64`, `toHexString`, `hexToByteArray` | 2.2 | `java.util.Base64`, manual hex code |
| `kotlin.time.Clock`, `kotlin.time.Instant` | 2.3 | `java.time` |
| `kotlin.uuid.Uuid`: `parse`, `random` | 2.4 | `java.util.UUID` |
| `isSorted` | 2.4 | `zipWithNext` |
| `Uuid.generateV4`, `Uuid.generateV7` | 2.5 | Library for version 7 |

On the JVM, stay with `java.time` and `java.util.UUID` when frameworks or databases expect them.

## Still experimental in 2.5

| Feature | Flag or opt-in |
|---|---|
| Collection literals `[1, 2]` | `-Xcollection-literals` |
| Enum entries and sealed subclasses without their prefix | `-Xcontext-sensitive-resolution` |
| Companion blocks and companion extensions | `-Xcompanion-blocks-and-extensions` |
| Value classes with more than one property | `-Xfull-value-classes` |
| Explicit context arguments, such as `save(log = audit)` | `-Xexplicit-context-arguments` |
| Own contracts | `kotlin.contracts.ExperimentalContracts` |
| `kotlin.concurrent.atomics` | `kotlin.concurrent.atomics.ExperimentalAtomicApi` |
| `allDistinct`, `allEqual` | `kotlin.ExperimentalStdlibApi` |
| `getOrElseIfMissing`, `getOrPutIfMissing` on maps | `kotlin.ExperimentalStdlibApi` |
| `Path.copyToRecursively`, `deleteRecursively` | `kotlin.io.path.ExperimentalPathApi` |

## Traps

Each of these compiles and then does the wrong thing.

- **`removeFirst()` and `removeLast()` on a list, built with JDK 21 or newer.** The call goes to the new Java method. On
  Java 17 it fails with `NoSuchMethodError`, with any Kotlin version. Use `jvmToolchain(17)`, or add
  `-Xjdk-release=17`. A JVM target of 17 is not enough.
- **`max()` and `min()`.** Up to 1.4 they returned `null` for an empty collection. From 1.7 they throw. Old code such as
  `list.max() ?: 0` compiles again on 1.7, with a warning only.
- **`runCatching` catches everything**, also `OutOfMemoryError`, `InterruptedException` and the `CancellationException`
  of coroutines. A cancelled coroutine then continues to run. Use `try` with the exception you expect. See
  [run-catching.md](run-catching.md).
- **`copy()` goes around a private constructor.** A data class with validation in a factory can still be changed to an
  invalid state. Validate in `init`, or use a normal class. From 2.0.20, `@ConsistentCopyVisibility` makes `copy()`
  private as well.
- **Data classes with an array** compare the array by identity. Use `List`.
- **`List` is read-only, not immutable.** The owner of the `MutableList` behind it can still change it. Copy with `toList()`
  when you store it.
- **Values from Java without null annotations** have a platform type. `val a = javaCall()` accepts `null` silently and fails
  later. Declare the type: `val a: String?`.
- **Reading an `open` property in a constructor or `init`** returns `null` if a subclass overrides it, even for a non-null
  type.
- **Lambdas are not serializable from 2.0 on.** See `../../kotlin-upgrade/references/to-2.0.md`.
