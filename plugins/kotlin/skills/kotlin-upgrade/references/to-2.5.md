# Kotlin 2.2 to 2.5

2.4 changes where annotations go. That is the most important point here, because after the upgrade nothing reports it.

## Does not compile or build

| Change | Version | What to do |
|---|---|---|
| `createTempFile()`, `createTempDirectory()` | 2.3 | The functions in `kotlin.io.path` |
| `Number.toChar()` | 2.3 | `toInt().toChar()` |
| `subSequence(start = , end = )` | 2.3 | `startIndex`, `endIndex` |
| Language version 1.8 | 2.3 | Remove the setting |
| Context receivers, `context(Log)` with `-Xcontext-receivers` | 2.3 | Context parameters: `context(log: Log)` and `log.info(...)`, see `../../kotlin-code/references/context-parameters.md` |
| Language version 1.9, and with it the old compiler | 2.4 | Remove the setting |
| Null annotations from `jakarta.annotation` are enforced | 2.4 | Handle the `null` |
| `is` checks that can never be true | 2.4 | Delete them. They often show a bug |
| `when` on a Java sealed class that is not abstract | 2.4 | Add a branch for the class itself |
| Nullable type arguments written out for Java generics, such as `foo<String?>()` | 2.4 | Use the non-null type, or handle the `null` |
| Language versions 2.0 and 2.1 | 2.5 | Remove the setting |
| The compiler needs JDK 17 or newer to run | 2.5 | Run Gradle or Maven with 17. A toolchain is not enough. The JVM target can stay lower |
| Gradle older than 8.14 | 2.5 | Upgrade Gradle first |
| The Kotlin Gradle plugin is loaded more than once | 2.5 | Declare it once in the root project with `apply false`, or in one convention plugin |
| After `a == b`, `a` is no longer non-null if `b` comes from Java | 2.5 | Check for `null` |
| Collections from Java with `@Unmodifiable` are read-only | 2.5 | Copy with `toMutableList()` |

**With `allWarningsAsErrors`,** these also stop the build: `readLine()` (2.4, use `readlnOrNull()`), `-Xcontext-parameters` (2.4, remove it), language version 2.2
(2.5), and **unused return values (2.5)**. The last one can be a long list, such as `"a".trim()` without using the result. Each
entry is worth a look: the code does nothing, or a result was forgotten. To postpone it, use
`-Xreturn-value-checker=disable`.

## Behaves differently

**Annotations on constructor properties now also go to the field or property (2.4).**

```kotlin
class SignUp(@NotBlank val name: String)
```

| | Constructor parameter | Field |
|---|---|---|
| Up to 2.3 | yes | no |
| From 2.4 | yes | **yes** |

Bean Validation usually reads the field, so this rule had no effect before and now rejects requests. The same is true for other
annotations from JSON, JPA and mapping libraries.

1. On 2.2 or 2.3, the compiler already warns: "this annotation is currently applied to the value parameter only". Collect these
   warnings **before** you raise the version.
2. For each one, decide what is meant, and write it down: `@field:NotBlank` or `@param:NotBlank`.
3. Where a rule becomes active, tell the user. It may reject data that clients send today.

`-Xannotation-default-target=first-only` keeps the old rule, but 2.5 already warns that this option will go.

| Other changes | Version | What to check |
|---|---|---|
| `1..2 == (1..2 step 1)` is `true`, and ranges have another `hashCode` | 2.5 | Sets and maps with ranges as keys, stored hash codes |
| `intersect` and `subtract` always compare the result with `equals` | 2.3 | Arguments that compare by identity, such as the keys of an `IdentityHashMap` |
| The command `kotlin` is now `kotlinr` | 2.4.20 | Scripts and CI |
| In Maven with `<extensions>true</extensions>`, the JVM target follows `maven.compiler.release` | 2.4 | Projects that set only the Java version |
