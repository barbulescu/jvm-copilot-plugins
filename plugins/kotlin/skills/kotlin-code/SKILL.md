---
name: kotlin-code
description: Write, review or refactor Kotlin code for the JVM using only what the project's Kotlin version (1.4 to 2.5) supports, with strong design rules (single responsibility, high cohesion, low coupling). Detects the language version, API version and JVM target per module, then picks features and library functions from a compiler-verified table. Knows the runtime traps of runCatching (cancelled coroutines that run on, lost interrupts) and of coroutines, tested on kotlinx.coroutines 1.8 and 1.11 - try around await that does not stop the failure, withTimeout that does not stop a blocking call, limitedParallelism that is no limit and no lock, MDC values lost on another thread, GlobalScope, runBlocking that deadlocks, flows that run twice. Knows when context parameters fit and how to leave context receivers. Use when writing or reviewing Kotlin, making Kotlin code more idiomatic without changing its version, or asking whether a Kotlin feature is available. To raise the Kotlin version itself, use kotlin-upgrade.
---

# Kotlin code

Two rules decide everything here:

1. **The project's Kotlin version limits what you may use.** Never use a newer feature, and never raise the version as a
   side effect of another task.
2. **Design comes before syntax.** Short Kotlin in a class with three responsibilities is still a bad class.

## 1. Find the versions

Three settings matter. Read them for the module you are changing:

| Setting | Limits | Gradle | Maven |
|---|---|---|---|
| Language version | Syntax | `languageVersion` in `compilerOptions` or `kotlinOptions` | `kotlin.compiler.languageVersion`, or `<languageVersion>` of the plugin |
| API version | Standard library | `apiVersion`, same place | `kotlin.compiler.apiVersion`, or `<apiVersion>` |
| JVM target and JDK | Java APIs | `jvmTarget`, `jvmToolchain` | `kotlin.compiler.jvmTarget`, or `<jvmTarget>` |

- If the language version is not set, it is the version of the Kotlin plugin. Look in `plugins {}`,
  `gradle/libs.versions.toml`, `buildSrc`, `build-logic` and the property `kotlin.version`. Spring Boot's Maven parent
  sets that property.
- If the API version is not set, it equals the language version.
- **Gradle build scripts have their own Kotlin version.** `build.gradle.kts` and `kotlin-dsl` plugins use language version
  1.8 on Gradle 8 and 2.2 on Gradle 9, whatever the project uses.
- **A JVM target alone does not hide newer Java APIs.** See the `removeFirst` trap in `features.md`.
- Sources conflict or nothing is found: ask.

State the result in one line, for example: "Kotlin 1.9, from `libs.versions.toml`; JVM target 17."

## 2. Pick features

Read [references/features.md](references/features.md). It lists each feature with the first version that supports it and
what to use before that.

- Use a feature when it makes the code clearer, not because it is available.
- Experimental features need a compiler flag or `@OptIn`, and may change in every release. Use them only if the project
  already does or the user asks.
- Match the style of the surrounding code. Do not modernize code outside the task.

## 3. Design

Read [references/design.md](references/design.md) before you add a class, split one, or review a design. In short:

- **Single responsibility:** one reason to change per class or file. Name the reasons; two names means two classes.
- **High cohesion:** behavior lives with its data. Files are named after a concept, not `Utils` or `Extensions`.
- **Low coupling:** constructor injection, small parameters, `internal` or `private` by default across modules. No logic in
  `object` singletons that do I/O.
- **Make wrong states impossible:** sealed types, value classes and non-null types before checks at runtime.

Coroutines: read [references/coroutines.md](references/coroutines.md) before you launch, add a timeout, switch a dispatcher
or put a value into the MDC. Context parameters: read [references/context-parameters.md](references/context-parameters.md)
before you declare one or replace context receivers.

## 4. Verify

1. Compile and run the tests with the project's own wrapper (`./gradlew`, `./mvnw`), for the changed module first.
2. Read the compiler warnings in the files you changed. Most Kotlin deprecations become errors in a later version.
3. Run detekt or ktlint if the project has them.
4. Report what you ran and the result. If you could not run it, say so.

## Reviews

Report problems in this order, each with the file, the line and the consequence:

1. Wrong behavior, including the traps at the end of `features.md`, each `runCatching` in
   [references/run-catching.md](references/run-catching.md), the coroutine traps in
   [references/coroutines.md](references/coroutines.md), and the context parameter traps in
   [references/context-parameters.md](references/context-parameters.md)
2. Code that does not work with the project's Kotlin version or JVM target
3. Responsibility, cohesion and coupling
4. Code that is Java written in Kotlin, where a supported feature would be clearly better

Mark suggestions that need a newer version as "after upgrading to Kotlin N". Do not mix them with the rest.

To convert Java files to Kotlin, use JetBrains' own
[kotlin-tooling-java-to-kotlin](https://github.com/Kotlin/kotlin-agent-skills) skill if it is installed.
