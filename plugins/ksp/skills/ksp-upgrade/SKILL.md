---
name: ksp-upgrade
description: Upgrade code generation in Kotlin JVM builds to KSP 2.3 - from kapt to KSP one processor at a time, from KSP1 and the old Kotlin-bound versions such as 1.9.24-1.0.20 or 2.1.21-2.0.1 to KSP2, and processors from the KSP1 API to the KSP2 results and the ApiFeatures of KSP 2.3.14. Knows what breaks, each step probed on KSP 2.3.16 with Kotlin 2.4 and 2.5 - ksp.useKSP2=false that stops the build, a Kotlin Gradle plugin below 2.2.10, kapt processors such as Moshi and Dagger that fail on Kotlin 2.5 metadata, a processor in both kapt and ksp, Java annotation processors that have no KSP version, the ksp configuration in Kotlin Multiplatform, and the KSP2 results that differ for enums, type aliases, data classes and type parameters. Use when a build still has kapt or KSP1, when Kotlin moves to 2.5, or when a processor must run on KSP2. For writing processors, use ksp-processor; for tests, ksp-test.
---

# Upgrade to KSP 2.3

**KSP1 is gone, and kapt processors start to fail on new Kotlin versions.** Move one processor at a time, and compare
the generated code before and after each step. Read `references/pitfalls.md` first.

## 1. Find what is there

| Found | Step |
|---|---|
| `kotlin("kapt")`, `kapt(...)` dependencies, `<compilerPlugin>kapt</compilerPlugin>` in Maven | 3 |
| A KSP version like `1.9.24-1.0.20` or `2.1.21-2.0.1`, `ksp.useKSP2` in `gradle.properties` | 2 |
| `ksp(...)` in a Kotlin Multiplatform module | 4 |
| Your own processor | 5 |

## 2. From KSP1 to KSP 2.3

Up to 2.2.21-2.0.5 the version started with the Kotlin version; from 2.3.0 KSP has its own numbers and runs only
KSP2. KSP 2.3.16 needs:

| What | Version |
|---|---|
| Kotlin Gradle plugin | 2.2.10 or later; 2.2.0 fails with `The minimum supported Kotlin Gradle Plugin version is 2.2.10 (found 2.2.0).` |
| Gradle | 8.13 or later, since KSP 2.3.15 |
| `ksp.useKSP2` | Remove it: `false` fails the build |
| Memory | KSP2 runs in the Gradle daemon, not in the Kotlin daemon: raise `org.gradle.jvmargs` if it runs out of heap or metaspace |

Then build, and compare `build/generated/ksp` with the output before.

## 3. From kapt to KSP

kapt runs Java annotation processors on Java stubs of the Kotlin code. A processor moves only if it has a KSP version:

| Processor | KSP | Note |
|---|---|---|
| Moshi `moshi-kotlin-codegen` | `ksp(...)`, the same artifact | Its kapt mode fails on Kotlin 2.5 and is deprecated |
| Dagger `dagger-compiler` | `ksp(...)`, the same artifact | Its kapt mode fails on Kotlin 2.5; worked on Kotlin 2.4.21 |
| Hilt, Room, Micronaut, Glide and others | See [the KSP list](https://kotlinlang.org/docs/ksp-overview.html#supported-libraries) | |
| `spring-boot-configuration-processor` | None | Stays in `kapt`; in `ksp(...)` it fails with `No providers found in processor classpath.` |
| MapStruct, AutoValue, other Java processors | None | Stay in `kapt`, or go |

For each processor:

1. Add `id("com.google.devtools.ksp")`, then replace its `kapt(...)` with `ksp(...)`; never both: they generate the
   same classes twice.
2. Build. The generated code moves from `build/generated/source/kapt/main` to `build/generated/ksp/main/java` or
   `.../kotlin`; fix build logic and IDE settings that name the old folder.
3. Move its options from `kapt { arguments { arg(...) } }` to `ksp { arg(...) }`.
4. When no `kapt(...)` is left, remove `kotlin("kapt")`.

In Maven, KSP runs as in ksp-processor, section 4.

## 4. Kotlin Multiplatform

`ksp(...)` fails the build: `The 'ksp' configuration is deprecated in Kotlin Multiplatform projects. Please use
target-specific configurations like 'kspJvm' instead.` Use `kspJvm(...)`, `kspJvmTest(...)`,
`kspCommonMainMetadata(...)`; the JVM output goes to `build/generated/ksp/jvm/jvmMain`.

## 5. Your own processor

KSP2 runs processors built for KSP1, but returns other results. The probed ones are in `references/pitfalls.md`, the
full list in [KSP2 API changes](https://github.com/google/ksp/blob/main/docs/ksp2api.md). Then:

1. `symbol-processing-api` 2.3.x, and run the tests of ksp-test on KSP2.
2. Replace `validate()` with `validate(apiFeatures = apiFeatures)` and `override val apiFeatures = buildApiFeatures { }`;
   the builds that use the processor need KSP 2.3.14 or later then.
3. Turn on `enableBackingFields` and `enableContextParameters` only when the processor handles `KSBackingField` and
   context parameters.

## Verify

1. No `kapt` plugin is left, or only for processors without a KSP version.
2. The generated files are the same as before, apart from the folder.
3. A clean build and an incremental build pass.

## Sources

- [KSP releases](https://github.com/google/ksp/releases), [KSP2](https://github.com/google/ksp/blob/main/docs/ksp2.md)
- [Migrate from kapt to KSP](https://developer.android.com/build/migrate-to-ksp)
- [KSP with Kotlin Multiplatform](https://kotlinlang.org/docs/ksp-multiplatform.html)
- [Dagger and KSP](https://dagger.dev/dev-guide/ksp), [Moshi](https://github.com/square/moshi)
- [kapt](https://kotlinlang.org/docs/kapt.html)
