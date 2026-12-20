# Kotlin 1.4 to 1.9

Go through 1.5, 1.6, 1.7 and 1.8. The warnings on the way matter here: some changes are silent if you skip a release.

## Does not compile or build

| Change | Version | What to do |
|---|---|---|
| `max`, `min`, `maxBy`, `minBy` and similar on collections are errors | 1.5 | `maxOrNull` and similar. **See below** |
| `Double.toByte()`, `toShort()` | 1.5 | `toInt().toByte()` |
| Several `kotlin-test` variants in one project | 1.5 | Keep one, or only `kotlin("test")` |
| `when` statement on an enum, sealed type or Boolean without all branches | 1.7, warning in 1.6 | Add the missing branches. Do not add an empty `else` without thinking: the warning may show a bug |
| A safe call always returns a nullable type: `name?.length` | 1.7 | Remove the unnecessary `?.` |
| `kotlinOptions.jdkHome`, `useIR` | 1.7 | Java toolchain; delete `useIR` |
| `if` without `else` after `?:` | 1.8 | Write a normal `if` |
| `@Synchronized` on suspend functions | 1.8 | `Mutex` from `kotlinx.coroutines` |
| Calling a private constructor of a sealed class from outside | 1.8 | Make it `protected` or `internal` |
| `useOldBackend` | 1.8 | Delete it |
| Kotlin and Java tasks have different JVM targets, on Gradle 8 | 1.8 | `kotlin { jvmToolchain(17) }` for both |
| Duplicate classes from `kotlin-stdlib-jdk7` or `-jdk8` | 1.8 | They are part of `kotlin-stdlib` now. Remove both dependencies, and align the rest with `kotlin-bom` |
| `Enum.declaringClass` | 1.9 | `declaringJavaClass` |
| `-Xjvm-default=enable` or `compatibility` | 1.9 | `all` or `all-compatibility` |

**`max` and `min`.** In 1.4, `emptyList<Int>().max()` returns `null`. From 1.7 the same call throws `NoSuchElementException`.
Only 1.5 and 1.6 report an error. So `prices.max() ?: 0` compiles on 1.4 and again on 1.7, but fails at runtime for an
empty list. Replace every such call while you are still on 1.4.

## Behaves differently

| Change | Version | What to check |
|---|---|---|
| Lambdas passed as a Java interface are created with `invokedynamic` | 1.5 | Code that inspects the class of such a lambda. `-Xsam-conversions=class` brings the old way back |
| `minus`, `removeAll` and `retainAll` do not convert their argument to a set | 1.6 | Slow with large lists. Pass a set: `a - b.toSet()` |
| `Random(seed).nextLong(...)` returns other values | 1.6 | Tests with a fixed seed |

## Deprecated now, an error later

Fix these on 1.9. They are the preparation for 2.x:

- `toLowerCase()`, `toUpperCase()`, `appendln()`: error in 2.1. Use `lowercase()`, `uppercase()`, `appendLine()`. The new
  functions do not depend on the system language; `"I".toLowerCase()` did, for example in Turkish.
- `createTempFile()`, `Number.toChar()`: error in 2.3. Use `kotlin.io.path.createTempFile()` and `toInt().toChar()`.
- `capitalize()`, `sumBy`, `Char.toInt()`: still only a warning in 2.5. Use `replaceFirstChar`, `sumOf`, `code` or
  `digitToInt()`.
