# Kotlin 2.0 to 2.2

2.1 makes null-safety with Java stricter. 2.2 changes how interfaces are compiled.

## Does not compile or build

| Change | Version | What to do |
|---|---|---|
| Null annotations from jspecify are enforced | 2.1 | Handle the `null`. See the table below |
| `toLowerCase()`, `toUpperCase()`, `appendln()` | 2.1 | `lowercase()`, `uppercase()`, `appendLine()` |
| Returning a nullable value from a lambda for a Java function type such as `Supplier<String>` | 2.1 | Make the type nullable or return a value |
| Language versions 1.4 and 1.5 | 2.1 | Remove the setting |
| `kotlin-stdlib-common` as a dependency | 2.1 | Use `kotlin-stdlib` |
| `kotlinOptions` in Gradle | 2.2 | `compilerOptions`, see below |
| `kotlin-compiler-embeddable` used by build logic through the Kotlin plugin | 2.2 | Declare the dependency yourself, or use the Gradle plugin API |
| Language versions 1.6 and 1.7 | 2.2 | Remove the setting |
| A Java class inherits the same method from two Kotlin interfaces | 2.2 | Override the method in the Java class |
| `-Xjvm-default` (warning) | 2.2 | `-jvm-default=enable` or `no-compatibility` |

**Null annotations in Java code.** What happens when Kotlin assigns a `@Nullable` result to a non-null type:

| Annotation | Result |
|---|---|
| JetBrains, JSR-305 (`javax.annotation`), SpotBugs | Error in all versions |
| jspecify | Warning up to 2.0, error from 2.1 |
| `jakarta.annotation` | Nothing in 1.9, warning from 2.0, error from 2.4 |
| `org.springframework.lang` | Warning, also in 2.5. Error with `-Xjsr305=strict` |

**A Java library that moves to jspecify can therefore break its Kotlin users**, even if nothing else changes. Spring Framework 7
did this. If there are too many errors for one step, `-Xnullability-annotations=@org.jspecify.annotations:warn` turns them
into warnings for a while.

**From `kotlinOptions` to `compilerOptions`:**

```kotlin
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
        freeCompilerArgs.add("-Xjsr305=strict")
    }
}
```

The values are types now, not text. Do not replace `freeCompilerArgs` with `=`; that removes arguments set elsewhere. Before
Gradle 8.2, write `jvmTarget.set(...)`.

## Behaves differently

| Change | Version | What to check |
|---|---|---|
| Interface functions with a body become real Java default methods | 2.2 | Reflection on interfaces, and Java classes that implement them. The old `DefaultImpls` classes stay, unless you set `no-compatibility`. `-jvm-default=disable` restores the old way |
| Lambdas with annotations use `invokedynamic` too | 2.2 | Code that reads these annotations by reflection |
| An extension function wins over calling a property with the same name | 2.1 | Rename one of them if the compiler now picks the other |
| Inside `buildMap`, reading an entry after the map was changed throws `ConcurrentModificationException` | 2.1 | Code that keeps entries there. Normal maps did not change |
| kapt uses K2 | 2.1.20 | Compare the generated code |
