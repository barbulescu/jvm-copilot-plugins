---
name: konsist-upgrade
description: Upgrade Konsist in Gradle and Maven projects from 0.13 up to 0.18 or to 1.0, without losing rules that silently check nothing afterwards. Covers the Java and Kotlin versions each Konsist version needs, renamed and removed functions, changed results of scopes and type checks, the stricter assertArchitecture of 1.0, and errors such as "Extensions storage is not registered". Use when asked to upgrade or raise Konsist, when Konsist fails after a Kotlin or Java upgrade, or when Konsist tests fail or suddenly pass after a change of the version. To write tests without changing the version, use konsist-code.
---

# Konsist upgrade

The compiler finds the renamed functions. What it does not find: scopes with other files in them, and type checks with other
results. Both can make a test green that checked something before.

## Rules

- **Count before and after:** the files in each scope, and the tests that ran.
- 1.0.0-beta.1 is a pre-release. The last stable version is 0.18.1. **Use a beta only if the user agrees.** Check
  [Maven Central](https://central.sonatype.com/artifact/com.lemonappdev/konsist) for newer versions first.
- Change only the version and what it needs. New rules are a separate change.
- Never delete, weaken or suppress a rule to finish the upgrade. New violations are often real ones that the old version did not
  see. Show them to the user.

## 1. Inspect

1. Find the version, the Java version of the test task, the Kotlin version, and everything that sets a version of
   `kotlin-compiler-embeddable`: a Kotlin BOM, Spring's dependency management, another test library.
2. Choose the target:

   | Project | Target |
   |---|---|
   | Kotlin 2.x and Java 17 or newer for the tests | 0.18.1 |
   | Java 11 for the tests, or Android with AGP 8 and Kotlin below 2.3 | 0.17.3, or 1.0.0-beta.1 if a beta is fine |
   | Kotlin 1.8 or 1.9 | 0.17.3 |
   | A compiler 2.4 on the test class path | At least 0.18.1. 0.17.3 fails with "Extensions storage is not registered" |

3. Run the tests on the current version, and **not from the Gradle cache:** `./gradlew :konsist-test:test --rerun`. If they fail
   now, tell the user and stop.
4. Add `strict = true` to the assertions **before** the upgrade, and commit it. Then a scope that gets empty makes the test fail.
5. Write down the size of each scope that the tests use. Put this into a temporary test, and delete it at the end:

   ```kotlin
   println("production: " + Konsist.scopeFromProduction().files.size)
   println("project: " + Konsist.scopeFromProject().files.size)
   ```

## 2. Upgrade

| Step | Guide |
|---|---|
| Up to 0.18.1 | [references/to-0.18.md](references/to-0.18.md) |
| 0.18 → 1.0 | [references/to-1.0.md](references/to-1.0.md) |

Go to 0.18.1 first, then to 1.0. For each step: change the version, compile, run the tests, compare the numbers, read the list
"Behaves differently", commit.

If Java 17 is not possible, go from 0.17.3 to 1.0.0-beta.1 directly, and read both guides.

## 3. Finish

Make one test for each kind of rule (layers, visibility, names) fail with a deliberate violation, then remove the violation. Report:
the old and new version, the size of the scopes and the number of tests before and after, new violations that the new version found,
and what you did not check.

## Sources

- [Release notes](https://github.com/LemonAppDev/konsist/releases), with a migration guide for 0.18.0 and 1.0.0-beta.1
- [Compatibility](https://docs.konsist.lemonappdev.com/help/compatibility)
