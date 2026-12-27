---
name: ksp-test
description: Test Kotlin Symbol Processing (KSP2) processors on the JVM - compile tests with kctfork that compile and run the generated code and assert the errors with file and line, a ServiceLoader test of the META-INF/services file, tests that call KSP2's entry point and compare the generated source, and Gradle TestKit tests that build twice to catch incremental bugs. Knows the traps, each probed on KSP 2.3.16, kctfork 0.16.0 and Kotlin 2.5 - kctfork without inheritClassPath, compile tests that pass with a missing services file, kctfork that never runs incrementally and so passes a registry that loses entries in Gradle, symbols kept across rounds that fail only without the incremental mode, and an entry point without libraries or jdkHome that generates nothing without a message. Use when writing or reviewing tests for a symbol processor, or when a processor works in tests and fails in a build. For writing the processor, use ksp-processor.
---

# Test a KSP processor

**A compile test runs KSP once, from scratch, with the provider it is given.** It never reads `META-INF/services` and
never runs incrementally, so the two most common failures in real builds pass it. Use the four kinds of tests below.
Read `references/pitfalls.md` first, and `references/patterns.md` for the code.

## Rules

- **Compile and run the generated code** in a compile test: that it compiles is not enough, call it.
- **Assert errors with the file and the line** of the symbol, as the user will see them.
- **One `ServiceLoader` test** for the services file.
- **One Gradle TestKit test** for each aggregating output and each output that more than one file affects: build,
  add or change a file, build again, compare.
- **Run the tests on the KSP version of the builds:** kctfork 0.16.0 brings KSP 2.3.14 and Kotlin 2.5.0; add
  `symbol-processing-aa-embeddable` with the build's KSP version.

## 1. Choose the test

| Question | Test | Speed |
|---|---|---|
| Does the generated code compile and do the right thing? Which error at which line? | kctfork: `KotlinCompilation` with `configureKsp` | About a second each |
| Does KSP find the providers? | `ServiceLoader.load(SymbolProcessorProvider::class.java)` | Instant |
| Is the generated source exactly this text? | `KotlinSymbolProcessing(config, providers, logger).execute()` of KSP2, without compiling | About a second |
| Does it stay right when files are added, changed or deleted? Does it work in Gradle? | Gradle TestKit with `ksp(files(...))` | Seconds per build |

## 2. kctfork

`dev.zacsweers.kctfork:ksp` is the maintained fork of `com.github.tschuchortdev:kotlin-compile-testing`, which has had
no release since 2024 and runs KSP1.

| Need | How |
|---|---|
| The annotations and the standard library | `inheritClassPath = true`; without it the annotation's import does not resolve |
| The processor | `configureKsp { symbolProcessorProviders += BuilderProcessorProvider() }` |
| Options | `kspProcessorOptions = mutableMapOf("key" to "value")`, after `configureKsp` |
| The result | `exitCode`, `messages`, `sourcesGeneratedBySymbolProcessor`, `classLoader` |
| Run the code | `classLoader.loadClass("com.acme.shop.OrderKt").getMethod("order").invoke(null)`; an exception comes as `InvocationTargetException` |
| Several rounds | Another provider that generates files, in the same `configureKsp` |

kctfork compiles the generated sources with the test sources, in one compilation.

## 3. KSP2 without kctfork

`KotlinSymbolProcessing` of `symbol-processing-aa-embeddable` with a `KSPJvmConfig` of
`symbol-processing-common-deps`. Give it `libraries` (the test's class path) and `jdkHome`: without them it
generates nothing and reports nothing. Compare the generated file with the expected text; the test fails at any change
of KotlinPoet's formatting, so keep few of these tests.

## 4. Gradle TestKit

The test writes a project into a temporary folder, with the processor as `ksp(files(...))` from a system property
that the processor's build sets, and runs `GradleRunner` twice. Assert the generated file after the second build.
TestKit downloads the Kotlin and KSP Gradle plugins on the first run.

## 5. Review

| Look for | Why |
|---|---|
| Only compile tests | A missing services file and incremental bugs pass |
| `inheritClassPath` not set | The annotation does not resolve |
| An assertion only on `exitCode` | The generated code may compile and do the wrong thing |
| A golden text for every case | Every KotlinPoet update breaks them |
| `kspIncremental` set before `configureKsp` | `IllegalStateException: KSP not configured` |
| kctfork's KSP version different from the builds' | The test runs another KSP |

## Verify

1. A test fails when you delete the services file.
2. A TestKit test fails when you change `aggregating = true` to `false` in the registry.
3. A test fails when you remove `validate` and the deferral, with a second provider that generates a type the first
   one reads.

## Sources

- [kctfork](https://github.com/ZacSweers/kotlin-compile-testing)
- [Calling KSP2 in programs](https://github.com/google/ksp/blob/main/docs/ksp2entrypoints.md)
- [Gradle TestKit](https://docs.gradle.org/current/userguide/test_kit.html)
- [KSP incremental processing](https://kotlinlang.org/docs/ksp-incremental.html)
