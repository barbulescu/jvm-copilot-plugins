# Kotlin 1.9 to 2.0: the K2 compiler

The language hardly changes, but the compiler is new. It finds problems that the old one missed. Expect some new errors and
three silent changes.

## Before

- Be on 1.9.25 without deprecation warnings.
- Check that every compiler plugin supports K2. The plugins from JetBrains do. For KSP, use the version for your Kotlin
  version, and read its notes on KSP2.
- kapt works with K2 by default from 2.1.20. Before that it still uses the old compiler for its stubs.

## Does not compile

| Change | What to do |
|---|---|
| An `open` property with a backing field and no initial value | Initialize it where it is declared, or make it `final` |
| Assigning a nullable value to a non-null Java field through a safe call | Check for `null` first |
| Using the setter of a Java class with a projected type, such as `Container<?>` | Use the concrete type |
| Using a type that is not visible in the module | Add the missing dependency |
| Null annotations on Java primitive arrays (`TYPE_USE`) now count | Add the null check |

More smart casts work now. Casts that became unnecessary are reported as warnings; remove them in a separate commit.

## Behaves differently

**Lambdas are not serializable any more.** Kotlin creates them with `invokedynamic`, like Java:

| | 1.9 | 2.0 and newer |
|---|---|---|
| `lambda is java.io.Serializable` | `true` | `false` |
| `lambda.toString()` | `Function1<Integer, Integer>` | `AKt$$Lambda/0x...` |

This affects Spark and Flink jobs, HTTP sessions, caches, and code that inspects lambdas by reflection. Add
`@JvmSerializableLambda` to the lambda, or use a named class. `-Xlambdas=class` restores the old way for the whole module.

**A Kotlin property now wins over a Java field with the same name in a superclass.** Search for Kotlin classes that extend
Java classes with public or protected fields.

**An enum entry now wins over a companion property with the same name.** In this example `Color.RED` was the text in 1.9, with
a warning, and is the entry in 2.0. Rename the property:

```kotlin
enum class Color {
    RED;
    companion object { val RED = "#ff0000" }
}
```

## Also new

From 2.0.20, a data class with a private constructor gets a warning, because `copy()` is still public. Add
`@ConsistentCopyVisibility` and fix the callers. In 2.5 it is still a warning.

In Gradle, `kotlinOptions` is deprecated. Move to `compilerOptions` now; from 2.2 it is an error.

## If it does not work

Set `languageVersion` to 1.9 to use the old compiler with Kotlin 2.0 to 2.3. From 2.4 this is not possible.
