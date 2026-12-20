---
name: kotlin-upgrade
description: Upgrade a Maven or Gradle JVM project to a newer Kotlin version (from 1.4 up to 2.5, including the move to the K2 compiler), one language release at a time with a passing build after each step. Lists what stops compiling, what silently behaves differently, and which Gradle, JDK and KSP versions fit. Use when asked to upgrade, migrate or raise the Kotlin version, or when a build fails after a Kotlin, KSP or Spring Boot change. To use newer syntax without changing the version, use kotlin-code.
---

# Kotlin upgrade

Kotlin announces most changes with a warning first and makes them an error one or more releases later. Going through the releases
one by one gives you these warnings. Skipping them gives you errors, and sometimes code that compiles but does something else.

This skill covers Kotlin for the JVM. It does not cover Android, Multiplatform, JS or Native.

## Rules

- **One language release at a time:** 1.5 → 1.6 → 1.7 → 1.8 → 1.9 → 2.0 → 2.1 → 2.2 → 2.3 → 2.4 → 2.5.
- **Use the last patch of each:** 1.5.32, 1.6.21, 1.7.22, 1.8.22, 1.9.25, 2.0.21, 2.1.21, 2.2.21, 2.3.21, 2.4.21, 2.5.0. Check for a
  newer patch of the target version.
- **Fix the deprecation warnings before the next step.** They are the list of errors to come.
- **One kind of change per commit,** and the build passes after each commit. Never mix an upgrade with refactoring.
- Never skip or delete a failing test to finish a step. It may be the only sign of changed behavior.

## 1. Inspect

1. Find the versions per module, as described in step 1 of `../kotlin-code/SKILL.md`. Ask for the target if it was not
   given.
2. List what depends on the Kotlin version: compiler plugins (`plugin.spring`, `plugin.jpa`, `plugin.serialization`), kapt,
   KSP and its processors, detekt, ktlint, coroutines, and build logic in `buildSrc` or convention plugins.
3. Find out who sets the version. Spring Boot manages Kotlin:

   | Spring Boot | 2.7 | 3.0 | 3.1 | 3.2 to 3.5 | 4.0 | 4.1 |
   |---|---|---|---|---|---|---|
   | Kotlin | 1.6 | 1.7 | 1.8 | 1.9 | 2.2 | 2.3 |

   To go beyond that version, set `kotlin.version` for the whole project, so that the plugin, the standard library and
   `kotlin-reflect` stay the same. If Spring Boot itself must move, propose that as its own step.
4. Run the build on the current version. **If it fails now, tell the user and stop:** you could not tell old failures
   from new ones.
5. Look for `allWarningsAsErrors` or `-Werror`. Every new deprecation then breaks the build. Plan for it.

Show the steps you plan and the risks you found, then start.

## 2. Check the tools

| Kotlin | Newest JVM target | Gradle, tested by JetBrains | Oldest language version |
|---|---|---|---|
| 1.9.20 to 1.9.25 | 21 | 6.8.3 to 8.1.1 | 1.4 |
| 2.0.20, 2.0.21 | 22 | 6.8.3 to 8.8 | 1.4 |
| 2.1.20, 2.1.21 | 23 | 7.6.3 to 8.12.1 | 1.6 |
| 2.2.20, 2.2.21 | 24 | 7.6.3 to 8.14 | 1.8 |
| 2.3.20, 2.3.21 | 25 | 7.6.3 to 9.3.0 | 1.9 |
| 2.4.20, 2.4.21 | 26 | 7.6.3 to 9.7.0 | 2.0 |
| 2.5.0 | 28 | 8.14 to 9.8.1 | 2.2 |

- A newer Gradle than tested often works. Treat problems with it as a version problem first.
- **The JDK that runs the compiler matters too.** Kotlin 2.1.0 and older fail on JDK 25 with
  `IllegalArgumentException: 25...`; 2.1.21 works. Kotlin 2.5 needs JDK 17 or newer to run, even for older targets.
- **A compiler reads libraries that are at most one release newer than itself.** Otherwise it reports
  `compiled with an incompatible version of Kotlin`. Find the library with `./gradlew dependencies` or
  `./mvnw dependency:tree`. Then upgrade Kotlin, or use an older version of that library.
- **KSP:** up to Kotlin 2.2, its version starts with the Kotlin version, such as `2.2.21-2.0.4`, and must match it. From
  KSP 2.3.0 it has its own numbers. Check its README for the minimum Kotlin version.
- **detekt** 1.23.8, the last stable version, is built with Kotlin 2.0.21. Newer Kotlin versions need its 2.0 line, which is
  still alpha. Ask the user before you switch.
- Compiler plugins always have the same version as Kotlin.

## 3. Upgrade in two commits

**First the tools.** Raise the Kotlin version, but keep the old language and API version. New compiler, old language rules:

```kotlin
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

kotlin {
    compilerOptions {
        languageVersion = KotlinVersion.KOTLIN_2_3
        apiVersion = KotlinVersion.KOTLIN_2_3
    }
}
```

In Maven, set the properties `kotlin.compiler.languageVersion` and `kotlin.compiler.apiVersion`. Before Kotlin 1.9, Gradle
builds use `kotlinOptions` with text values. Before Gradle 8.2, write `languageVersion.set(...)`. Build, test, commit.

**Then the language.** Remove both settings. Build, fix, test, commit. Now you know which half caused a problem.

This does not hold back everything: changes in the standard library come with the first commit.

Read only the guide for your step:

| Step | Guide |
|---|---|
| 1.4 to 1.9 | [references/to-1.9.md](references/to-1.9.md) |
| 1.9 → 2.0 (K2 compiler) | [references/to-2.0.md](references/to-2.0.md) |
| 2.0 → 2.1 → 2.2 | [references/to-2.2.md](references/to-2.2.md) |
| 2.2 → 2.3 → 2.4 → 2.5 | [references/to-2.5.md](references/to-2.5.md) |

1. Search the project for each entry in the guide before you build. Report which ones apply.
2. Fix errors in the code. A flag that restores old behavior is a short-term help: write down when it must go.
3. Run all tests, then start the application.
4. Compile again and read the warnings. Fix the deprecations now.

## 4. Check the behavior

Tests often miss these. Check each one that applies, and say which you could not check:

- Validation, JSON and JPA annotations on constructor properties
- Serialized lambdas, and code that inspects generated classes by reflection
- Java code that implements Kotlin interfaces, and the other way round
- Generated code from KSP and kapt: compare the output before and after
- **Libraries:** compare the public API with the binary compatibility validator, and compile a user of the library that has
  an older Kotlin version

## 5. Finish the step

Report: the old and new version, tool upgrades, the fixes, flags that you added and when they can go, remaining
deprecation warnings, and what was not checked. Continue with the next step only when the user wants it.

New language features are optional and come last, as their own change. Use `kotlin-code` for that.

## Sources

- Compatibility guides: `https://kotlinlang.org/docs/compatibility-guide-<version>.html`, for example `-24` for 2.4
- [Gradle versions](https://kotlinlang.org/docs/gradle-configure-project.html),
  [releases](https://kotlinlang.org/docs/releases.html), [KSP](https://github.com/google/ksp),
  [detekt](https://detekt.dev/docs/introduction/compatibility/)

Read the compatibility guide of the target version when a problem is not listed here. The guides in this skill list what
affects typical server applications, not every change.
