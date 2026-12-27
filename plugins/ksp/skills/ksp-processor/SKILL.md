---
name: ksp-processor
description: Write and review Kotlin Symbol Processing (KSP2) processors and their builds on the JVM - a provider registered in META-INF/services, qualified annotation names, validate() and deferred symbols across rounds, KotlinPoet with toTypeName and originating files, aggregating and isolating outputs, errors at the line of the symbol, options, and the Gradle setup or a Maven setup that runs KSP2 without a Maven plugin. Knows the traps, each probed on KSP 2.3.16 with Kotlin 2.5 - a short annotation name that finds nothing, an error type from another processor, a file written in every round, symbols kept until finish(), a registry written as isolating that loses its entries, an output without an originating file that disappears, library classes that are not returned, state in an object shared between modules, and a processor built on a newer KSP API than the build runs. Use when writing or reviewing a symbol processor or the KSP setup of a build. For tests, use ksp-test; for kapt and KSP1, use ksp-upgrade.
---

# Write a KSP processor

**A processor that finds nothing generates nothing, and KSP stays silent.** The build fails later, in the code that
uses the output, or not at all. Read `references/pitfalls.md` before the first line, `references/patterns.md` for the
code, and test every processor with ksp-test, also in an incremental Gradle build.

## Rules

- **KSP2 only:** KSP 2.3.x, no `ksp.useKSP2`. KSP1 is gone, see ksp-upgrade.
- **Find symbols by qualified name:** `getSymbolsWithAnnotation(Builder::class.qualifiedName!!)`, with the annotations
  in their own module that the processor depends on.
- **Validate, then defer:** `validate(apiFeatures = apiFeatures)` and return the symbols that are not valid; a type
  that another processor generates becomes resolvable in the next round.
- **One processor instance keeps the state:** never an `object`, a companion or a static field.
- **Names and files across rounds, not symbols:** a `KSClassDeclaration` of an earlier round may be invalid.
- **Every output names its sources:** `addOriginatingKSFile` with KotlinPoet, `Dependencies(...)` with `createNewFile`.
  `aggregating = true` when any file can change the output, such as a list of all annotated classes.
- **Write types with `toTypeName()`** of `kotlinpoet-ksp`: it keeps type arguments, nullability and type aliases.
- **Report with `logger.error(message, symbol)`:** the message gets the file and line, and the build fails after the
  round. An exception has no line.

## 1. Find the state

| What | Where |
|---|---|
| KSP | `id("com.google.devtools.ksp") version "2.3.16"` in Gradle; Maven has no plugin, see 4 |
| Kotlin | KSP 2.3.16 needs the Kotlin Gradle plugin 2.2.10 or later; it ran with 2.2.10 and 2.5.0 |
| Processors | `ksp(...)` and `kspTest(...)` dependencies; `kspJvm(...)` and the like in Kotlin Multiplatform |
| Options | `ksp { arg("key", "value") }`, read from `environment.options` |
| Output | `build/generated/ksp/main/kotlin`, `.../java` and `.../resources` |
| kapt or KSP1 | `kotlin("kapt")`, `kapt(...)`, `ksp.useKSP2`, a version like `1.9.24-1.0.20`: see ksp-upgrade |

## 2. Write the processor

| Part | How |
|---|---|
| Entry point | A `SymbolProcessorProvider` per processor, listed in `META-INF/services/com.google.devtools.ksp.processing.SymbolProcessorProvider` |
| Features | `override val apiFeatures = buildApiFeatures { }`: KSP 2.3.14 and later. A build on an older KSP fails with `NoSuchMethodError` |
| Symbols | `getSymbolsWithAnnotation` returns the symbols of the module's sources, Kotlin and Java, of new files and of deferred symbols; not those of libraries |
| Library classes | `resolver.getDeclarationsFromPackage(...)` or `getClassDeclarationByName(...)`, with `@OptIn(KspExperimental::class)` for the first |
| Java classes | `origin == Origin.JAVA`, and `primaryConstructor` is `null` |
| Types | `resolve()` for the declaration: a type alias stays a `KSTypeAlias`, `findActualType()` expands it |
| Annotation arguments | `annotation.arguments`: a `KClass` is a `KSType`, an enum entry a `KSClassDeclaration`; `getAnnotationsByType` fails on `KClass` values |
| One file per symbol | Isolating: `writeTo(codeGenerator, aggregating = false)` with the symbol's file as originating file |
| One file for all symbols | Collect names and files in `process`, write once in `finish()`, aggregating |
| Errors | `logger.error(message, symbol)`; `onError()` runs instead of `finish()` |
| Warnings | `logger.warn(message, symbol)`; `ksp { allWarningsAsErrors = true }` makes them fail |

The code for a builder and a registry is in `references/patterns.md`.

## 3. Use it in a Gradle build

```kotlin
plugins {
    kotlin("jvm") version "2.5.0"
    id("com.google.devtools.ksp") version "2.3.16"
}

dependencies {
    implementation(project(":annotations"))
    ksp(project(":processor"))
    kspTest(project(":processor"))  // only when test sources use it
}
```

`ksp` processes only the main sources. Gradle runs KSP incrementally; to find an incremental bug, set
`ksp.incremental.log=true` in `gradle.properties` and read `build/kspCaches/main/logs/`. KSP 2.3.16 shares the
processor's class loader between the modules of a build (`ksp.classloader.cache.processors`, on by default).

## 4. Use it in a Maven build

No Maven plugin for KSP2 exists; `com.dyescape:kotlin-maven-symbol-processing` runs KSP1 and fails with Kotlin 2.5.
Run KSP2's command line with `exec:exec` in `generate-sources`, as in `references/patterns.md`:

1. `maven-clean-plugin` empties the output folders: KSP's command line leaves the files of deleted sources, and they
   compile against the old classes in `target/classes`.
2. `dependency:build-classpath` puts the compile class path into a property for `-libraries`. Without it KSP finds
   no annotated class, without a message.
3. `exec:exec` runs `com.google.devtools.ksp.cmdline.KSPJvmMain` in its own JVM, with
   `symbol-processing-aa-embeddable` and the processor as dependencies of the plugin. It calls `exitProcess`, so not
   `exec:java`.
4. `build-helper-maven-plugin` adds the generated folder as a source folder for `kotlin-maven-plugin`.

Maven runs KSP fully in each build.

## 5. Review

| Look for | Why |
|---|---|
| `getSymbolsWithAnnotation("Builder")` | Finds nothing |
| A type read without `validate` and deferral | `<ERROR TYPE: OrderDto>`, and KotlinPoet throws |
| A fixed file name written in `process` | `FileAlreadyExistsException` in the second round |
| `KSClassDeclaration` fields used in `finish()` | `KaInvalidLifetimeOwnerAccessException` after a round that generated files |
| An aggregated list with `aggregating = false` | Loses the entries of unchanged files in the next incremental build |
| `writeTo(codeGenerator, aggregating = false)` without `addOriginatingKSFile` | The output disappears after any change |
| Type names from `declaration.qualifiedName` | No type arguments, no `?`, no type alias |
| `as KSClassDeclaration` on `resolve().declaration` | Fails for a type alias or a type parameter |
| An `object` or companion that collects symbols | The next module of the build sees them too |
| `throw` instead of `logger.error` | No file and line in the message |
| A processor built on KSP 2.3.14 or later | The builds that use it need KSP 2.3.14 or later |

## Verify

1. The tests of ksp-test pass, including the Gradle TestKit test.
2. A clean build and a build after adding, changing and deleting an annotated file give the same output.
3. `build/generated/ksp/main` holds what you expect, and nothing of deleted classes.

## Sources

- [KSP overview](https://kotlinlang.org/docs/ksp-overview.html), [quickstart](https://kotlinlang.org/docs/ksp-quickstart.html)
- [Multiple round processing](https://kotlinlang.org/docs/ksp-multi-round.html), [incremental processing](https://kotlinlang.org/docs/ksp-incremental.html)
- [KSP2 command line](https://github.com/google/ksp/blob/main/docs/ksp2cmdline.md), [KSP releases](https://github.com/google/ksp/releases)
- [KotlinPoet and KSP](https://square.github.io/kotlinpoet/interop-ksp/)
